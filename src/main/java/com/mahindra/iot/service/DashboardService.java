package com.mahindra.iot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mahindra.iot.model.SensorEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the numbers for GET /api/v1/dashboard/overview from the live list (last 50 readings),
 * the latest-alert map and the advisory review counts.
 */
@Service
@RequiredArgsConstructor
public class DashboardService {

    private static final int TOP_SENSOR_LIMIT = 5;
    private static final int LATEST_EVENT_LIMIT = 10;

    private final SensorEventService sensorEventService;
    private final AdvisoryWorkflowService advisoryWorkflowService;
    private final ObjectMapper objectMapper;

    public Map<String, Object> getOverview() {
        List<SensorEvent> events = loadLiveEvents();

        // One pass over the live readings: status counts, risk average and readings per sensor type.
        long warningCount = 0;
        long criticalCount = 0;
        long normalCount = 0;
        int riskTotal = 0;
        int riskCount = 0;
        Map<String, Long> readingsPerSensorType = new LinkedHashMap<>();

        for (SensorEvent event : events) {
            String status = event.getStatus();
            if ("WARNING".equalsIgnoreCase(status)) {
                warningCount++;
            } else if ("CRITICAL".equalsIgnoreCase(status)) {
                criticalCount++;
            } else if ("NORMAL".equalsIgnoreCase(status)) {
                normalCount++;
            }

            if (event.getAiRiskScore() != null) {
                riskTotal += event.getAiRiskScore();
                riskCount++;
            }

            if (event.getSensorType() != null) {
                readingsPerSensorType.merge(event.getSensorType(), 1L, Long::sum);
            }
        }

        double averageRisk = 0.0;
        if (riskCount > 0) {
            averageRisk = (double) riskTotal / riskCount;
        }

        Map<Object, Object> alertHistory = sensorEventService.getAlertHistory();
        Map<String, Long> approvalSummary = advisoryWorkflowService.getApprovalSummary();
        long pendingReviews = approvalSummary.getOrDefault("DRAFT", 0L)
                + approvalSummary.getOrDefault("REVIEWED", 0L);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("lastUpdated", Instant.now().toString());
        payload.put("liveEventCount", events.size());
        payload.put("warningCount", warningCount);
        payload.put("criticalCount", criticalCount);
        payload.put("normalCount", normalCount);
        payload.put("averageAiRiskScore", Math.round(averageRisk * 100.0) / 100.0);
        payload.put("activeDevicesWithAlerts", alertHistory.size());
        payload.put("advisoryApprovalSummary", approvalSummary);
        payload.put("pendingHumanReviewCount", pendingReviews);
        payload.put("topSensors", topSensorTypes(readingsPerSensorType));
        payload.put("latestEvents", List.copyOf(events.subList(0, Math.min(LATEST_EVENT_LIMIT, events.size()))));
        return payload;
    }

    /** Live readings as SensorEvent objects, newest first; entries that cannot be converted are skipped. */
    private List<SensorEvent> loadLiveEvents() {
        List<SensorEvent> events = new ArrayList<>();
        for (Object raw : sensorEventService.getLiveDashboard()) {
            SensorEvent event = toSensorEvent(raw);
            if (event != null) {
                events.add(event);
            }
        }
        return events;
    }

    /** The sensor types with the most readings, highest count first (ties keep first-seen order). */
    private List<Map<String, Object>> topSensorTypes(Map<String, Long> readingsPerSensorType) {
        List<Map.Entry<String, Long>> sorted = new ArrayList<>(readingsPerSensorType.entrySet());
        sorted.sort((left, right) -> Long.compare(right.getValue(), left.getValue()));

        List<Map<String, Object>> top = new ArrayList<>();
        for (Map.Entry<String, Long> entry : sorted) {
            if (top.size() == TOP_SENSOR_LIMIT) {
                break;
            }
            top.add(Map.of("sensorType", entry.getKey(), "count", entry.getValue()));
        }
        return top;
    }

    /** Redis returns stored readings as maps; convert them back, or return null if that fails. */
    private SensorEvent toSensorEvent(Object raw) {
        if (raw instanceof SensorEvent sensorEvent) {
            return sensorEvent;
        }
        try {
            return objectMapper.convertValue(raw, SensorEvent.class);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
