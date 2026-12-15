package com.mahindra.iot.util;

import com.mahindra.iot.model.SensorEvent;
import com.mahindra.iot.service.GeminiAdvisoryClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Boundary between the deterministic rule engine and the advisory (model) layer.
 *
 * <p>Three jobs:
 * <ol>
 *   <li>{@link #runGuarded} runs the advisory step on a <em>copy</em> of the event, with a time
 *   budget, and only copies advisory fields back when the result is valid. The rule verdict
 *   ({@code status}, {@code value}, thresholds) is never taken from the advisory copy, so a model
 *   that is down, slow or returns garbage cannot suppress or change an alert.</li>
 *   <li>{@link #fromEvent} renders the advisory block shown to operators with the mandatory
 *   "not a control action" labels (ADR-003).</li>
 *   <li>{@link #runGeminiAdvisory} asks Gemini for a short operator note with the same guards
 *   (copy, time budget, bounded pool, validation). It runs after the alert is published.</li>
 * </ol>
 */
public final class AiAdvisoryWrapper {

    public static final String STATUS_AVAILABLE = "AVAILABLE";
    public static final String STATUS_UNAVAILABLE = "UNAVAILABLE";
    public static final String STATUS_SKIPPED = "SKIPPED";

    public static final String REASON_TIMEOUT = "TIMEOUT";
    public static final String REASON_ERROR = "ERROR";
    public static final String REASON_INVALID_OUTPUT = "INVALID_OUTPUT";
    public static final String REASON_OVERLOADED = "OVERLOADED";
    public static final String REASON_INTERRUPTED = "INTERRUPTED";
    public static final String REASON_DISABLED = "DISABLED";

    private static final String LABEL = "AI ADVISORY";
    private static final String NOTICE = "Not a control action";
    private static final String AUTHORITY = "Rule engine has final authority";
    private static final String BANNER = "[AI ADVISORY | Not a control action | Rule engine has final authority]";
    private static final String VALID_FOR = "30 minutes";
    private static final Set<String> CONFIDENCE_LEVELS = Set.of("LOW", "MEDIUM", "HIGH");
    private static final int MAX_GEMINI_ADVISORY_CHARS = 1000;
    /** Shown for readings where no Gemini note was asked for (NORMAL readings, older rows). */
    private static final String STATUS_NOT_REQUESTED = "NOT_REQUESTED";

    private AiAdvisoryWrapper() {
    }

    /**
     * Runs {@code advisor} against a copy of {@code event} on {@code executor}, waiting at most
     * {@code timeout}. On success the advisory fields are copied onto {@code event} and the
     * advisory is marked {@link #STATUS_AVAILABLE}; on any failure the advisory fields are left
     * empty and the advisory is marked {@link #STATUS_UNAVAILABLE} with a reason. Never throws.
     *
     * @return the resulting advisory status
     */
    public static String runGuarded(SensorEvent event,
                                    Consumer<SensorEvent> advisor,
                                    Duration timeout,
                                    Executor executor) {
        // The model works on a COPY. Even if it sets status=NORMAL or keeps writing after the
        // timeout, the real event (and so the alert decision) is untouched.
        SensorEvent draft = event.toBuilder().build();
        Supplier<SensorEvent> task = () -> {
            advisor.accept(draft);
            return draft;
        };

        GuardedResult<SensorEvent> result = callWithTimeBudget(task, timeout, executor);
        if (result.failureReason() != null) {
            return markUnavailable(event, result.failureReason());
        }

        // Only a result that passes validation is copied back - and only advisory fields.
        Optional<String> problem = validate(draft);
        if (problem.isPresent()) {
            return markUnavailable(event, REASON_INVALID_OUTPUT + ": " + problem.get());
        }

        copyAdvisoryFields(draft, event);
        event.setAdvisoryStatus(STATUS_AVAILABLE);
        event.setAdvisoryUnavailableReason(null);
        return STATUS_AVAILABLE;
    }

    /**
     * Asks Gemini (through {@code client}) for a short operator note, with the same guards as
     * {@link #runGuarded}: a copy of the event, a time budget, the bounded pool, and validation
     * of the text. The result goes only into the {@code geminiAdvisory*} fields; nothing else on
     * the event changes. Never throws.
     *
     * <p>Called after the alert has already been published, so even a slow model cannot delay it.
     *
     * @return the resulting Gemini advisory status
     */
    public static String runGeminiAdvisory(SensorEvent event,
                                           GeminiAdvisoryClient client,
                                           Duration timeout,
                                           Executor executor) {
        // No API key: do not even try. The rest of the pipeline works exactly as before.
        if (!client.isEnabled()) {
            return markGeminiUnavailable(event, REASON_DISABLED);
        }

        SensorEvent copy = event.toBuilder().build();
        Supplier<String> task = () -> client.generateAdvisory(copy);

        GuardedResult<String> result = callWithTimeBudget(task, timeout, executor);
        if (result.failureReason() != null) {
            return markGeminiUnavailable(event, result.failureReason());
        }

        Optional<String> problem = validateGeminiText(result.value());
        if (problem.isPresent()) {
            return markGeminiUnavailable(event, REASON_INVALID_OUTPUT + ": " + problem.get());
        }

        event.setGeminiAdvisory(result.value().trim());
        event.setGeminiAdvisoryStatus(STATUS_AVAILABLE);
        event.setGeminiAdvisoryReason(null);
        return STATUS_AVAILABLE;
    }

    /** Marks the Gemini note as deliberately not requested (e.g. {@code skipAiAnalysis=true}). */
    public static void markGeminiSkipped(SensorEvent event) {
        event.setGeminiAdvisory(null);
        event.setGeminiAdvisoryStatus(STATUS_SKIPPED);
        event.setGeminiAdvisoryReason(null);
    }

    /** The Gemini text must be non-blank and short; anything else is treated as garbage. */
    public static Optional<String> validateGeminiText(String text) {
        if (text == null || text.isBlank()) {
            return Optional.of("empty advisory");
        }
        if (text.length() > MAX_GEMINI_ADVISORY_CHARS) {
            return Optional.of("advisory too long: " + text.length() + " chars");
        }
        return Optional.empty();
    }

    /**
     * Runs {@code task} on {@code executor} and waits at most {@code timeout}. Returns either the
     * value or a failure reason (OVERLOADED, TIMEOUT, ERROR: ..., INTERRUPTED). Never throws.
     */
    private static <T> GuardedResult<T> callWithTimeBudget(Supplier<T> task, Duration timeout, Executor executor) {
        CompletableFuture<T> future;
        try {
            future = CompletableFuture.supplyAsync(task, executor);
        } catch (RejectedExecutionException e) {
            // Thread pool and its queue are full: skip the advisory rather than wait.
            return GuardedResult.failed(REASON_OVERLOADED);
        }

        try {
            T value = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            return GuardedResult.success(value);
        } catch (TimeoutException e) {
            // Over budget: stop waiting. Note: cancelling a CompletableFuture does not interrupt
            // the worker thread; the worker works on a copy, so its late writes are harmless.
            future.cancel(true);
            return GuardedResult.failed(REASON_TIMEOUT);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause == null) {
                cause = e;
            }
            return GuardedResult.failed(REASON_ERROR + ": " + cause.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return GuardedResult.failed(REASON_INTERRUPTED);
        }
    }

    /** Either a value (failureReason == null) or a failure reason. */
    private record GuardedResult<T>(T value, String failureReason) {
        static <T> GuardedResult<T> success(T value) {
            return new GuardedResult<>(value, null);
        }

        static <T> GuardedResult<T> failed(String reason) {
            return new GuardedResult<>(null, reason);
        }
    }

    /** Marks the advisory as deliberately not requested (e.g. {@code skipAiAnalysis=true}). */
    public static void markSkipped(SensorEvent event) {
        clearAdvisoryFields(event);
        event.setAdvisoryStatus(STATUS_SKIPPED);
        event.setAdvisoryUnavailableReason(null);
    }

    /**
     * Checks that an advisory result is usable. Returns a short description of the first
     * problem found, or empty if the result is valid.
     */
    public static Optional<String> validate(SensorEvent result) {
        Integer risk = result.getAiRiskScore();
        if (risk == null || risk < 0 || risk > 100) {
            return Optional.of("riskScore out of range: " + risk);
        }
        String confidence = result.getAiConfidence();
        if (confidence == null || !CONFIDENCE_LEVELS.contains(confidence.toUpperCase())) {
            return Optional.of("unknown confidence: " + confidence);
        }
        if (result.getAiIncidentSummary() == null || result.getAiIncidentSummary().isBlank()) {
            return Optional.of("empty summary");
        }
        Integer precision = result.getAlertPrecisionScore();
        if (precision != null && (precision < 0 || precision > 100)) {
            return Optional.of("precisionScore out of range: " + precision);
        }
        Double modelRisk = result.getModelRiskScore();
        if (modelRisk != null && (modelRisk.isNaN() || modelRisk.isInfinite())) {
            return Optional.of("modelRiskScore not finite");
        }
        return Optional.empty();
    }

    public static Map<String, Object> fromEvent(SensorEvent event) {
        // Old rows saved before advisoryStatus existed have no status; treat them as AVAILABLE.
        String status = event.getAdvisoryStatus();
        if (status == null) {
            status = STATUS_AVAILABLE;
        }
        boolean available = STATUS_AVAILABLE.equals(status);
        Map<String, Object> advisory = new LinkedHashMap<>();
        advisory.put("banner", BANNER);
        advisory.put("label", LABEL);
        advisory.put("notice", NOTICE);
        advisory.put("authority", AUTHORITY);
        advisory.put("available", available);
        advisory.put("status", status);
        advisory.put("unavailableReason", event.getAdvisoryUnavailableReason());
        advisory.put("confidence", orDefault(event.getAiConfidence(), "LOW"));
        advisory.put("riskScore", event.getAiRiskScore());
        advisory.put("analysis", event.getAiIncidentSummary());
        advisory.put("summary", event.getAiIncidentSummary());
        advisory.put("recommendedAction", event.getAiRecommendedAction());
        advisory.put("alertPrecisionScore", event.getAlertPrecisionScore());
        advisory.put("alertActionability", event.getAlertActionability());
        advisory.put("alertAccuracyNote", event.getAlertAccuracyNote());
        advisory.put("primaryFailureMode", event.getPrimaryFailureMode());
        advisory.put("dataSource", event.getAnalysisSource());
        advisory.put("validFor", VALID_FOR);
        advisory.put("calibrated", false);
        advisory.put("reviewStatus", orDefault(event.getAiReviewStatus(), "DRAFT"));
        advisory.put("reviewedBy", orDefault(event.getAiReviewedBy(), "UNASSIGNED"));
        advisory.put("reviewedAt", event.getAiReviewedAt());
        advisory.put("reviewNote", event.getAiReviewNote());
        advisory.put("evidenceId", event.getAiEvidenceId());
        advisory.put("consensus", orDefault(event.getAnalysisSource(), event.getLlmConsensus()));
        advisory.put("geminiAdvisory", event.getGeminiAdvisory());
        advisory.put("geminiAdvisoryStatus", orDefault(event.getGeminiAdvisoryStatus(), STATUS_NOT_REQUESTED));
        advisory.put("geminiAdvisoryReason", event.getGeminiAdvisoryReason());
        return advisory;
    }

    private static String orDefault(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        return value;
    }

    private static String markUnavailable(SensorEvent event, String reason) {
        clearAdvisoryFields(event);
        event.setAnalysisSource(STATUS_UNAVAILABLE);
        event.setAdvisoryStatus(STATUS_UNAVAILABLE);
        event.setAdvisoryUnavailableReason(reason);
        return STATUS_UNAVAILABLE;
    }

    private static String markGeminiUnavailable(SensorEvent event, String reason) {
        event.setGeminiAdvisory(null);
        event.setGeminiAdvisoryStatus(STATUS_UNAVAILABLE);
        event.setGeminiAdvisoryReason(reason);
        return STATUS_UNAVAILABLE;
    }

    private static void copyAdvisoryFields(SensorEvent from, SensorEvent to) {
        to.setAiRiskScore(from.getAiRiskScore());
        to.setAiRiskLevel(from.getAiRiskLevel());
        to.setAiConfidence(from.getAiConfidence().toUpperCase());
        to.setAiIncidentSummary(from.getAiIncidentSummary());
        to.setAiRecommendedAction(from.getAiRecommendedAction());
        to.setAiPredictedFailureEta(from.getAiPredictedFailureEta());
        to.setModelRiskScore(from.getModelRiskScore());
        to.setAnalysisSource(from.getAnalysisSource());
        to.setAlertPrecisionScore(from.getAlertPrecisionScore());
        to.setAlertActionability(from.getAlertActionability());
        to.setAlertAccuracyNote(from.getAlertAccuracyNote());
        to.setPrimaryFailureMode(from.getPrimaryFailureMode());
        to.setGeminiRiskScore(from.getGeminiRiskScore());
        to.setClaudeRiskScore(from.getClaudeRiskScore());
        to.setGpt4RiskScore(from.getGpt4RiskScore());
        to.setLlmConsensus(from.getLlmConsensus());
    }

    private static void clearAdvisoryFields(SensorEvent event) {
        event.setAiRiskScore(null);
        event.setAiRiskLevel(null);
        event.setAiConfidence(null);
        event.setAiIncidentSummary(null);
        event.setAiRecommendedAction(null);
        event.setAiPredictedFailureEta(null);
        event.setModelRiskScore(null);
        event.setAlertPrecisionScore(null);
        event.setAlertActionability(null);
        event.setAlertAccuracyNote(null);
        event.setPrimaryFailureMode(null);
        event.setGeminiRiskScore(null);
        event.setClaudeRiskScore(null);
        event.setGpt4RiskScore(null);
        event.setLlmConsensus(null);
    }
}
