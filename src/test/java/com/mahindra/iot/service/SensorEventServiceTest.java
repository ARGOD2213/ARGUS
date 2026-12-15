package com.mahindra.iot.service;

import com.mahindra.iot.config.ThresholdConfig;
import com.mahindra.iot.dto.SensorIngestRequest;
import com.mahindra.iot.model.Alert;
import com.mahindra.iot.model.SensorEvent;
import com.mahindra.iot.repository.SensorEventRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SensorEventServiceTest {

    @Mock SensorEventRepository repository;
    @Mock SnsAlertService snsAlertService;
    @Mock SqsService sqsService;
    @Mock WeatherCorrelationService weatherCorrelationService;
    @Mock PredictiveAnalysisService predictiveAnalysisService;
    @Mock AdvisoryWorkflowService advisoryWorkflowService;
    @Mock GeminiAdvisoryClient geminiAdvisoryClient;
    @Mock RedisTemplate<Object, Object> redisTemplate;

    private SensorEventService service;

    @BeforeEach
    void setUp() {
        service = new SensorEventService(repository, new ThresholdConfig(), snsAlertService, sqsService,
                weatherCorrelationService, predictiveAnalysisService, advisoryWorkflowService, geminiAdvisoryClient,
                redisTemplate);
        ReflectionTestUtils.setField(service, "advisoryTimeoutMs", 200L);
        ReflectionTestUtils.setField(service, "geminiTimeoutMs", 200L);
        // Redis is unreachable in every test: the in-memory fallback must keep ingest working.
        lenient().when(redisTemplate.opsForList()).thenThrow(new RedisConnectionFailureException("redis down"));
        lenient().when(redisTemplate.opsForHash()).thenThrow(new RedisConnectionFailureException("redis down"));
        lenient().when(snsAlertService.publishAlert(any())).thenReturn("sns-1");
        lenient().when(sqsService.enqueueAlert(any())).thenReturn("sqs-1");
    }

    @AfterEach
    void tearDown() {
        service.shutdownAdvisoryExecutor();
    }

    private static SensorIngestRequest reading(String type, double value) {
        return SensorIngestRequest.builder()
                .deviceId("COMP-01").sensorType(type).value(value)
                .skipWeatherCorrelation(true)
                .build();
    }

    @Test
    void criticalReadingRaisesAlertWithHealthyAdvisory() {
        doAnswer(inv -> {
            SensorEvent e = inv.getArgument(0);
            e.setAiRiskScore(90);
            e.setAiConfidence("HIGH");
            e.setAiIncidentSummary("Bearing degradation");
            return null;
        }).when(predictiveAnalysisService).analyze(any());

        SensorEvent event = service.ingestEvent(reading("vibration", 12.0));

        assertThat(event.getStatus()).isEqualTo("CRITICAL");
        assertThat(event.getSensorType()).isEqualTo("VIBRATION");
        assertThat(event.getAlertId()).isNotBlank();
        assertThat(event.getAdvisoryStatus()).isEqualTo("AVAILABLE");
        ArgumentCaptor<Alert> alert = ArgumentCaptor.forClass(Alert.class);
        verify(snsAlertService).publishAlert(alert.capture());
        assertThat(alert.getValue().getSeverity()).isEqualTo("CRITICAL");
        assertThat(alert.getValue().getAiRiskScore()).isEqualTo(90);
        verify(sqsService).enqueueAlert(any());
        verify(repository, times(2)).save(event);
    }

    @Test
    void advisoryFailureStillRaisesTheAlert() {
        doThrow(new IllegalStateException("model down")).when(predictiveAnalysisService).analyze(any());

        SensorEvent event = service.ingestEvent(reading("GAS_LEAK", 1500));

        assertThat(event.getStatus()).isEqualTo("CRITICAL");
        assertThat(event.getAlertId()).isNotBlank();
        assertThat(event.getAdvisoryStatus()).isEqualTo("UNAVAILABLE");
        assertThat(event.getAdvisoryUnavailableReason()).contains("IllegalStateException");
        ArgumentCaptor<Alert> alert = ArgumentCaptor.forClass(Alert.class);
        verify(snsAlertService).publishAlert(alert.capture());
        assertThat(alert.getValue().getAiSummary()).isNull();
        verify(sqsService).enqueueAlert(any());
    }

    @Test
    void slowAdvisoryDoesNotDelayTheAlertBeyondTheBudget() {
        doAnswer(inv -> {
            TimeUnit.SECONDS.sleep(5);
            return null;
        }).when(predictiveAnalysisService).analyze(any());

        long start = System.nanoTime();
        SensorEvent event = service.ingestEvent(reading("TEMPERATURE", 55));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(elapsedMs).isLessThan(2000);
        assertThat(event.getAdvisoryUnavailableReason()).isEqualTo("TIMEOUT");
        assertThat(event.getAlertId()).isNotBlank();
        verify(snsAlertService).publishAlert(any());
    }

    @Test
    void garbageAdvisoryIsDiscardedAndAlertStillRaised() {
        doAnswer(inv -> {
            SensorEvent e = inv.getArgument(0);
            e.setAiRiskScore(-40);
            e.setAiConfidence("???");
            e.setStatus("NORMAL");
            return null;
        }).when(predictiveAnalysisService).analyze(any());

        SensorEvent event = service.ingestEvent(reading("TEMPERATURE", 40));

        assertThat(event.getStatus()).isEqualTo("WARNING");
        assertThat(event.getAiRiskScore()).isNull();
        assertThat(event.getAdvisoryUnavailableReason()).startsWith("INVALID_OUTPUT");
        verify(snsAlertService).publishAlert(any());
    }

    @Test
    void normalReadingDoesNotAlert() {
        SensorEvent event = service.ingestEvent(reading("TEMPERATURE", 20));

        assertThat(event.getStatus()).isEqualTo("NORMAL");
        assertThat(event.getAlertId()).isNull();
        verify(snsAlertService, never()).publishAlert(any());
        verify(sqsService, never()).enqueueAlert(any());
        verify(repository, times(1)).save(event);
    }

    @Test
    void skipFlagsBypassAdvisoryAndWeather() {
        SensorIngestRequest req = reading("TEMPERATURE", 60);
        req.setSkipAiAnalysis(true);

        SensorEvent event = service.ingestEvent(req);

        verifyNoInteractions(predictiveAnalysisService, weatherCorrelationService, geminiAdvisoryClient);
        assertThat(event.getAdvisoryStatus()).isEqualTo("SKIPPED");
        assertThat(event.getGeminiAdvisoryStatus()).isEqualTo("SKIPPED");
        assertThat(event.getAlertId()).isNotBlank();
    }

    @Test
    void defaultsAreAppliedAndThresholdsRecorded() {
        SensorEvent event = service.ingestEvent(reading("OIL_PRESSURE", 1.0));

        assertThat(event.getStatus()).isEqualTo("WARNING");
        assertThat(event.getUnit()).isEqualTo("bar");
        assertThat(event.getLocation()).isEqualTo("unknown");
        assertThat(event.getFacilityId()).isEqualTo("FACTORY-HYD-001");
        assertThat(event.getWarningThreshold()).isEqualTo(1.5);
        assertThat(event.getCriticalThreshold()).isEqualTo(0.5);
    }

    @Test
    void redisOutageFallsBackToInMemoryLiveFeedAndAlertHistory() {
        service.ingestEvent(reading("TEMPERATURE", 20));
        service.ingestEvent(reading("TEMPERATURE", 60));

        assertThat(service.getLiveDashboard()).hasSize(2);
        assertThat(service.getAlertHistory()).containsKey("COMP-01");
    }

    @Test
    void liveFallbackIsBoundedTo50Events() {
        for (int i = 0; i < 60; i++) {
            service.ingestEvent(reading("TEMPERATURE", 20));
        }
        assertThat(service.getLiveDashboard()).hasSize(50);
    }

    @Test
    void deviceStatsCountSeverities() {
        when(repository.findByDeviceId("COMP-01")).thenReturn(java.util.List.of(
                SensorEvent.builder().status("WARNING").value(40.0).timestamp("t3").build(),
                SensorEvent.builder().status("CRITICAL").value(60.0).timestamp("t2").build(),
                SensorEvent.builder().status("NORMAL").value(20.0).timestamp("t1").build()));

        var stats = service.getDeviceStats("COMP-01");

        assertThat(stats).containsEntry("totalEvents", 3).containsEntry("warnings", 1L)
                .containsEntry("criticals", 1L).containsEntry("averageValue", 40.0)
                .containsEntry("latestEvent", "t3");
    }

    @Test
    void deviceStatsIgnoreAcknowledgementRowsAndUseTheNewestTimestamp() {
        // Repository returns oldest first; acknowledgement audit rows have no value.
        when(repository.findByDeviceId("COMP-01")).thenReturn(java.util.List.of(
                SensorEvent.builder().status("NORMAL").value(20.0).timestamp("2026-12-01T10:00:00Z").build(),
                SensorEvent.builder().recordType("ALERT_ACKNOWLEDGEMENT").timestamp("2026-12-01T10:05:00Z").build(),
                SensorEvent.builder().status("CRITICAL").value(60.0).timestamp("2026-12-01T10:03:00Z").build()));

        var stats = service.getDeviceStats("COMP-01");

        assertThat(stats).containsEntry("totalEvents", 2).containsEntry("criticals", 1L)
                .containsEntry("averageValue", 40.0)
                .containsEntry("latestEvent", "2026-12-01T10:03:00Z");
    }

    @Test
    void criticalAlertReportsTheCriticalThreshold() {
        service.ingestEvent(reading("TEMPERATURE", 55));

        ArgumentCaptor<Alert> alert = ArgumentCaptor.forClass(Alert.class);
        verify(snsAlertService).publishAlert(alert.capture());
        assertThat(alert.getValue().getThreshold()).isEqualTo(50.0);
        assertThat(alert.getValue().getMessage()).contains("threshold 50.00");
    }

    @Test
    void failureToSaveAlertIdsAfterTheAlertWasSentDoesNotFailTheIngest() {
        // First save (the reading) works, second save (alert ids) fails.
        doAnswer(inv -> null).doThrow(new RuntimeException("dynamo throttled")).when(repository).save(any());

        SensorEvent event = service.ingestEvent(reading("TEMPERATURE", 55));

        assertThat(event.getAlertId()).isNotBlank();
        verify(snsAlertService, times(1)).publishAlert(any());
    }
    // ── Gemini operator note ────────────────────────────────────────────────

    @Test
    void geminiNoteIsRequestedOnlyAfterTheAlertIsPublishedAndIsSaved() {
        when(geminiAdvisoryClient.isEnabled()).thenReturn(true);
        when(geminiAdvisoryClient.generateAdvisory(any())).thenReturn("Check the cooling fan first.");

        SensorEvent event = service.ingestEvent(reading("TEMPERATURE", 55));

        InOrder order = inOrder(snsAlertService, sqsService, geminiAdvisoryClient);
        order.verify(snsAlertService).publishAlert(any());
        order.verify(sqsService).enqueueAlert(any());
        order.verify(geminiAdvisoryClient).generateAdvisory(any());
        assertThat(event.getGeminiAdvisory()).isEqualTo("Check the cooling fan first.");
        assertThat(event.getGeminiAdvisoryStatus()).isEqualTo("AVAILABLE");
        // Saved by the second save of the alert row; no extra write.
        verify(repository, times(2)).save(event);
    }

    @Test
    void geminiFailureLeavesTheAlertAndRuleVerdictUnchanged() {
        when(geminiAdvisoryClient.isEnabled()).thenReturn(true);
        when(geminiAdvisoryClient.generateAdvisory(any()))
                .thenThrow(new org.springframework.web.client.HttpServerErrorException(
                        org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));

        SensorEvent event = service.ingestEvent(reading("TEMPERATURE", 55));

        assertThat(event.getStatus()).isEqualTo("CRITICAL");
        assertThat(event.getAlertId()).isNotBlank();
        assertThat(event.getGeminiAdvisoryStatus()).isEqualTo("UNAVAILABLE");
        assertThat(event.getGeminiAdvisoryReason()).startsWith("ERROR: ");
        verify(snsAlertService).publishAlert(any());
    }

    @Test
    void missingGeminiKeyMarksNoteDisabledWithoutCallingIt() {
        when(geminiAdvisoryClient.isEnabled()).thenReturn(false);

        SensorEvent event = service.ingestEvent(reading("TEMPERATURE", 55));

        assertThat(event.getGeminiAdvisoryStatus()).isEqualTo("UNAVAILABLE");
        assertThat(event.getGeminiAdvisoryReason()).isEqualTo("DISABLED");
        verify(geminiAdvisoryClient, never()).generateAdvisory(any());
        verify(snsAlertService).publishAlert(any());
    }

    @Test
    void normalReadingNeverCallsGemini() {
        SensorEvent event = service.ingestEvent(reading("TEMPERATURE", 20));

        verifyNoInteractions(geminiAdvisoryClient);
        assertThat(event.getGeminiAdvisoryStatus()).isNull();
    }
}
