package com.mahindra.iot.service;

import com.mahindra.iot.config.ThresholdConfig;
import com.mahindra.iot.dto.SensorIngestRequest;
import com.mahindra.iot.enums.SensorType;
import com.mahindra.iot.model.Alert;
import com.mahindra.iot.model.SensorEvent;
import com.mahindra.iot.repository.SensorEventRepository;
import com.mahindra.iot.util.AiAdvisoryWrapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main ingest pipeline of the Spring Boot API.
 *
 * <pre>
 * ingestEvent()
 *   1. buildEvent()        - rule verdict from ThresholdConfig (NORMAL / WARNING / CRITICAL)
 *   2. weather enrichment  - optional
 *   3. runAdvisory()       - local predictive model, guarded by AiAdvisoryWrapper (time budget)
 *   4. repository.save()   - DynamoDB, required (failure -> HTTP 500, client retries)
 *   5. cacheLiveEvent()    - Redis list + in-memory copy
 *   6. fireAlert()         - only for WARNING / CRITICAL: SNS + SQS, then the Gemini operator
 *                            note (guarded, after the alert is out), then second save + alert cache
 * </pre>
 *
 * <p>The rule verdict from step 1 is final. The advisory (step 3) and the Gemini note (step 6)
 * only add text and scores; they can never suppress, delay or change an alert.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SensorEventService {

    private static final String DEFAULT_FACILITY_ID = "FACTORY-HYD-001";

    /** Redis list with the newest readings (newest first). */
    private static final String LIVE_KEY = "live:events";
    /** Redis hash: deviceId -> latest alert. */
    private static final String ALERTS_KEY = "alerts:latest";
    private static final int MAX_LIVE = 50;

    private final SensorEventRepository repository;
    private final ThresholdConfig thresholdConfig;
    private final SnsAlertService snsAlertService;
    private final SqsService sqsService;
    private final WeatherCorrelationService weatherCorrelationService;
    private final PredictiveAnalysisService predictiveAnalysisService;
    private final AdvisoryWorkflowService advisoryWorkflowService;
    private final GeminiAdvisoryClient geminiAdvisoryClient;
    private final RedisTemplate<Object, Object> redisTemplate;

    // In-memory copies so the dashboard still shows data when Redis is down (per instance only).
    private final Deque<SensorEvent> liveFallback = new ConcurrentLinkedDeque<>();
    private final Map<String, Alert> alertsFallback = new ConcurrentHashMap<>();

    /**
     * Bounded pool for the advisory step: 2-4 threads and a queue of 64. When it is full the
     * advisory is skipped (OVERLOADED) instead of queueing requests behind a slow model;
     * alerting is unaffected.
     */
    private final ExecutorService advisoryExecutor = newAdvisoryExecutor();

    @Value("${ai.advisory.timeout-ms:2000}")
    private long advisoryTimeoutMs = 2000;

    @Value("${ai.gemini.timeout-ms:3000}")
    private long geminiTimeoutMs = 3000;

    // ── INGEST ──────────────────────────────────────────────────────────────

    /**
     * Stores one reading and alerts if it breaches a threshold.
     *
     * <p>All read caches that depend on recent readings are cleared, so dashboards never serve
     * data older than the newest ingest.
     */
    @CacheEvict(value = {
            "live-dashboard",
            "device-stats",
            "alert-history",
            "machines-list",
            "machine-alerts",
            "machine-trends",
            "kpi-oee",
            "platform-status",
            "dlq-status"
    }, allEntries = true)
    public SensorEvent ingestEvent(SensorIngestRequest request) {
        String status = thresholdConfig.evaluate(request.getSensorType(), request.getValue());
        SensorEvent event = buildEvent(request, status);

        // Step 2 - weather context (can be switched off per request).
        if (!Boolean.TRUE.equals(request.getSkipWeatherCorrelation())) {
            weatherCorrelationService.enrich(event);
        }

        // Step 3 - advisory analysis, isolated from the rule verdict.
        runAdvisory(request, event, status);

        // Step 4 - persist. If DynamoDB throws, the exception goes back to the caller (500)
        // before any alert is sent, so a retry cannot produce an alert for a reading we lost.
        repository.save(event);

        // Step 5 - live dashboard cache.
        cacheLiveEvent(event);

        // Step 6 - alert (and, after it is published, the Gemini operator note).
        if (isAlertStatus(status)) {
            boolean wantsAdvisory = !Boolean.TRUE.equals(request.getSkipAiAnalysis());
            fireAlert(event, wantsAdvisory);
        }

        log.info("Ingested: device={}, type={}, value={}, status={}",
                request.getDeviceId(), request.getSensorType(), request.getValue(), status);
        return event;
    }

    private SensorEvent buildEvent(SensorIngestRequest request, String status) {
        String timestamp = Instant.now().toString();
        String sensorTypeName = request.getSensorType();
        SensorType type = SensorType.fromString(sensorTypeName);

        String unit = request.getUnit();
        if (unit == null) {
            unit = type.getUnit();
        }
        String location = request.getLocation();
        if (location == null) {
            location = "unknown";
        }
        String facilityId = request.getFacilityId();
        if (facilityId == null) {
            facilityId = DEFAULT_FACILITY_ID;
        }

        return SensorEvent.builder()
                .deviceId(request.getDeviceId())
                .timestamp(timestamp)
                .sensorType(sensorTypeName.toUpperCase())
                .sensorCategory(type.getCategory())
                .unit(unit)
                .value(request.getValue())
                .status(status)
                .location(location)
                .facilityId(facilityId)
                .latitude(request.getLatitude())
                .longitude(request.getLongitude())
                .warningThreshold(thresholdConfig.getWarningThreshold(sensorTypeName))
                .criticalThreshold(thresholdConfig.getCriticalThreshold(sensorTypeName))
                .minValue(request.getMinValue())
                .maxValue(request.getMaxValue())
                .avgValue(request.getAvgValue())
                .deltaFromPrevious(request.getDeltaFromPrevious())
                .processedAt(timestamp)
                .build();
    }

    /**
     * Runs the predictive model through {@link AiAdvisoryWrapper#runGuarded}: the model works on
     * a copy of the event, with a time budget. If it is down, slow or returns invalid output the
     * advisory is marked UNAVAILABLE and the alert still goes out unchanged.
     */
    private void runAdvisory(SensorIngestRequest request, SensorEvent event, String ruleStatus) {
        if (Boolean.TRUE.equals(request.getSkipAiAnalysis())) {
            AiAdvisoryWrapper.markSkipped(event);
            return;
        }
        Duration timeBudget = Duration.ofMillis(advisoryTimeoutMs);
        String advisoryStatus = AiAdvisoryWrapper.runGuarded(
                event, predictiveAnalysisService::analyze, timeBudget, advisoryExecutor);

        if (!AiAdvisoryWrapper.STATUS_AVAILABLE.equals(advisoryStatus)) {
            log.warn("Advisory unavailable for device={} ({}); rule verdict {} stands",
                    request.getDeviceId(), event.getAdvisoryUnavailableReason(), ruleStatus);
        }
    }

    private static boolean isAlertStatus(String status) {
        return ThresholdConfig.WARNING.equals(status) || ThresholdConfig.CRITICAL.equals(status);
    }

    // ── ALERT ───────────────────────────────────────────────────────────────

    private void fireAlert(SensorEvent event, boolean wantsAdvisory) {
        Alert alert = buildAlert(event);

        // Both services catch their own errors and return a marker (SNS_FAILED / SQS_FAILED)
        // instead of throwing, so a notification outage never fails the ingest.
        String snsId = snsAlertService.publishAlert(alert);
        String sqsId = sqsService.enqueueAlert(alert);
        alert.setSnsMessageId(snsId);
        alert.setSqsMessageId(sqsId);

        event.setAlertId(alert.getAlertId());
        event.setSnsMessageId(snsId);
        event.setSqsMessageId(sqsId);
        advisoryWorkflowService.initializeDraftEvidence(event);

        // The alert is already published above. Only now ask Gemini for an operator note, so a
        // slow or failing model can never hold back the alert. The note is saved with the save below.
        addGeminiAdvisory(event, wantsAdvisory);

        // Same deviceId + timestamp key as step 4, so this overwrites that row with the alert ids.
        // Best-effort: the reading is already stored and the alert already sent. Throwing here
        // would return 500 and make the client resend -> a second alert for the same reading.
        try {
            repository.save(event);
        } catch (RuntimeException e) {
            log.error("Alert {} sent but alert ids not saved on the event row: {}", alert.getAlertId(), e.getMessage());
        }

        cacheAlert(event.getDeviceId(), alert);
        log.warn("ALERT: alertId={}, device={}, severity={}, riskScore={}",
                alert.getAlertId(), event.getDeviceId(), event.getStatus(), event.getAiRiskScore());
    }

    /**
     * Adds the Gemini operator note through {@link AiAdvisoryWrapper#runGeminiAdvisory}: same
     * thread pool, its own time budget, validation of the text. Any failure (no key, HTTP 429/500,
     * timeout, bad JSON, pool full) only marks the note UNAVAILABLE.
     */
    private void addGeminiAdvisory(SensorEvent event, boolean wantsAdvisory) {
        if (!wantsAdvisory) {
            AiAdvisoryWrapper.markGeminiSkipped(event);
            return;
        }
        Duration timeBudget = Duration.ofMillis(geminiTimeoutMs);
        String geminiStatus = AiAdvisoryWrapper.runGeminiAdvisory(
                event, geminiAdvisoryClient, timeBudget, advisoryExecutor);

        if (!AiAdvisoryWrapper.STATUS_AVAILABLE.equals(geminiStatus)) {
            log.info("Gemini advisory unavailable for alert {} ({})",
                    event.getAlertId(), event.getGeminiAdvisoryReason());
        }
    }

    private Alert buildAlert(SensorEvent event) {
        double crossedThreshold = crossedThreshold(event);
        String message = String.format("[%s] %s on %s = %.2f (threshold %.2f)",
                event.getStatus(), event.getSensorType(), event.getDeviceId(),
                event.getValue(), crossedThreshold);

        return Alert.builder()
                .alertId(UUID.randomUUID().toString())
                .deviceId(event.getDeviceId())
                .sensorType(event.getSensorType())
                .value(event.getValue())
                .threshold(crossedThreshold)
                .severity(event.getStatus())
                .message(message)
                .timestamp(event.getTimestamp())
                .weatherNote(event.getWeatherCorrelationNote())
                .aiSummary(event.getAiIncidentSummary())
                .aiRiskScore(event.getAiRiskScore())
                .build();
    }

    /** The limit that was actually crossed: the critical one for CRITICAL alerts. */
    private static double crossedThreshold(SensorEvent event) {
        Double threshold = event.getWarningThreshold();
        if (ThresholdConfig.CRITICAL.equals(event.getStatus()) && event.getCriticalThreshold() != null) {
            threshold = event.getCriticalThreshold();
        }
        if (threshold == null) {
            return 0.0;
        }
        return threshold;
    }

    // ── CACHES ──────────────────────────────────────────────────────────────

    private void cacheLiveEvent(SensorEvent event) {
        // In-memory copy first, so it is there even if Redis fails below.
        liveFallback.addFirst(event);
        while (liveFallback.size() > MAX_LIVE) {
            liveFallback.pollLast();
        }

        try {
            // LPUSH + LTRIM keeps only the newest MAX_LIVE readings in Redis.
            redisTemplate.opsForList().leftPush(LIVE_KEY, event);
            redisTemplate.opsForList().trim(LIVE_KEY, 0, MAX_LIVE - 1);
        } catch (Exception e) {
            log.debug("Redis live cache write failed, using in-memory fallback only: {}", e.getMessage());
        }
    }

    private void cacheAlert(String deviceId, Alert alert) {
        alertsFallback.put(deviceId, alert);
        try {
            redisTemplate.opsForHash().put(ALERTS_KEY, deviceId, alert);
        } catch (Exception e) {
            log.debug("Redis alert cache write failed, using in-memory fallback only: {}", e.getMessage());
        }
    }

    // ── READS ───────────────────────────────────────────────────────────────

    @Cacheable("live-dashboard")
    public List<Object> getLiveDashboard() {
        try {
            List<Object> events = redisTemplate.opsForList().range(LIVE_KEY, 0, MAX_LIVE - 1);
            if (events != null && !events.isEmpty()) {
                return events;
            }
        } catch (Exception e) {
            log.debug("Redis live dashboard unavailable, serving in-memory fallback: {}", e.getMessage());
        }
        return new ArrayList<>(liveFallback);
    }

    @Cacheable(value = "device-stats", key = "#deviceId")
    public Map<String, Object> getDeviceStats(String deviceId) {
        List<SensorEvent> events = repository.findByDeviceId(deviceId);

        int readings = 0;
        long warnings = 0;
        long criticals = 0;
        double sum = 0;
        String latestEvent = null;
        for (SensorEvent event : events) {
            // The same table also holds acknowledgement audit rows (recordType set, no value).
            // They are not readings, and a null value would crash the sum below.
            if (event.getRecordType() != null || event.getValue() == null) {
                continue;
            }
            readings++;
            if (ThresholdConfig.WARNING.equals(event.getStatus())) {
                warnings++;
            }
            if (ThresholdConfig.CRITICAL.equals(event.getStatus())) {
                criticals++;
            }
            sum += event.getValue();
            // ISO-8601 strings compare in time order. The query returns oldest first, so we
            // cannot just take element 0.
            if (latestEvent == null || event.getTimestamp().compareTo(latestEvent) > 0) {
                latestEvent = event.getTimestamp();
            }
        }

        double averageValue = 0.0;
        if (readings > 0) {
            averageValue = sum / readings;
        }
        if (latestEvent == null) {
            latestEvent = "N/A";
        }

        return Map.of(
                "deviceId", deviceId,
                "totalEvents", readings,
                "warnings", warnings,
                "criticals", criticals,
                "averageValue", averageValue,
                "latestEvent", latestEvent
        );
    }

    @Cacheable("alert-history")
    public Map<Object, Object> getAlertHistory() {
        try {
            Map<Object, Object> alerts = redisTemplate.opsForHash().entries(ALERTS_KEY);
            if (alerts != null && !alerts.isEmpty()) {
                return alerts;
            }
        } catch (Exception e) {
            log.debug("Redis alert history unavailable, serving in-memory fallback: {}", e.getMessage());
        }
        return new HashMap<>(alertsFallback);
    }

    public List<SensorEvent> getDeviceHistory(String deviceId) {
        return repository.findByDeviceId(deviceId);
    }

    // ── ADVISORY THREAD POOL ────────────────────────────────────────────────

    @PreDestroy
    void shutdownAdvisoryExecutor() {
        advisoryExecutor.shutdownNow();
    }

    private static ExecutorService newAdvisoryExecutor() {
        int corePoolSize = 2;
        int maxPoolSize = 4;
        int queueCapacity = 64;
        AtomicInteger threadNumber = new AtomicInteger();

        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "advisory-" + threadNumber.incrementAndGet());
            // Daemon: a stuck model call must never keep the JVM from shutting down.
            thread.setDaemon(true);
            return thread;
        };

        // AbortPolicy throws RejectedExecutionException when full; AiAdvisoryWrapper turns that
        // into advisory status OVERLOADED.
        return new ThreadPoolExecutor(corePoolSize, maxPoolSize, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity), threadFactory, new ThreadPoolExecutor.AbortPolicy());
    }
}
