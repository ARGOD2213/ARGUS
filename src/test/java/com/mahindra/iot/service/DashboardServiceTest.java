package com.mahindra.iot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mahindra.iot.model.SensorEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DashboardServiceTest {

    private final SensorEventService sensorEventService = mock(SensorEventService.class);
    private final AdvisoryWorkflowService advisoryWorkflowService = mock(AdvisoryWorkflowService.class);
    private final DashboardService dashboardService =
            new DashboardService(sensorEventService, advisoryWorkflowService, new ObjectMapper());

    @Test
    void countsStatusesAveragesRiskAndRanksSensorTypes() {
        List<Object> live = new ArrayList<>();
        live.add(event("VIBRATION", "CRITICAL", 90));
        live.add(event("VIBRATION", "warning", 70));
        live.add(event("TEMPERATURE", "NORMAL", null));
        // Raw Redis entries arrive as maps; they are converted to SensorEvent.
        live.add(Map.of("sensorType", "VIBRATION", "status", "NORMAL", "aiRiskScore", 20));
        live.add("not an event");
        when(sensorEventService.getLiveDashboard()).thenReturn(live);
        when(sensorEventService.getAlertHistory()).thenReturn(Map.of("COMP-01", "alert"));
        when(advisoryWorkflowService.getApprovalSummary()).thenReturn(
                Map.of("DRAFT", 2L, "REVIEWED", 1L, "APPROVED", 4L, "REJECTED", 0L));

        Map<String, Object> overview = dashboardService.getOverview();

        assertThat(overview.get("liveEventCount")).isEqualTo(4);
        assertThat(overview.get("criticalCount")).isEqualTo(1L);
        assertThat(overview.get("warningCount")).isEqualTo(1L);
        assertThat(overview.get("normalCount")).isEqualTo(2L);
        assertThat(overview.get("averageAiRiskScore")).isEqualTo(60.0);
        assertThat(overview.get("activeDevicesWithAlerts")).isEqualTo(1);
        assertThat(overview.get("pendingHumanReviewCount")).isEqualTo(3L);
        assertThat(overview.get("topSensors")).isEqualTo(List.of(
                Map.of("sensorType", "VIBRATION", "count", 3L),
                Map.of("sensorType", "TEMPERATURE", "count", 1L)));
    }

    @Test
    void keepsOnlyTenLatestEventsAndFiveTopSensors() {
        List<Object> live = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            live.add(event("TYPE-" + (i % 7), "NORMAL", null));
        }
        when(sensorEventService.getLiveDashboard()).thenReturn(live);
        when(sensorEventService.getAlertHistory()).thenReturn(Map.of());
        when(advisoryWorkflowService.getApprovalSummary()).thenReturn(Map.of());

        Map<String, Object> overview = dashboardService.getOverview();

        assertThat(overview.get("latestEvents")).isEqualTo(live.subList(0, 10));
        assertThat((List<?>) overview.get("topSensors")).hasSize(5);
        assertThat(overview.get("averageAiRiskScore")).isEqualTo(0.0);
        assertThat(overview.get("pendingHumanReviewCount")).isEqualTo(0L);
    }

    private static SensorEvent event(String sensorType, String status, Integer risk) {
        SensorEvent event = new SensorEvent();
        event.setDeviceId("COMP-01");
        event.setSensorType(sensorType);
        event.setStatus(status);
        event.setAiRiskScore(risk);
        return event;
    }
}
