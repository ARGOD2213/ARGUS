package com.mahindra.iot.service;

import com.mahindra.iot.model.SensorEvent;
import com.mahindra.iot.service.PredictiveAnalysisCacheService.CachedAnalysis;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static com.mahindra.iot.service.TestContexts.context;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PredictiveAnalysisServiceTest {

    @Mock SensorContextEnricher enricher;
    @Mock PredictiveAnalysisCacheService cache;
    @Mock LocalPredictiveIntelligenceService localModel;
    @Mock OperationalAlertScoringService scoring;

    private PredictiveAnalysisService service;

    @BeforeEach
    void setUp() {
        service = new PredictiveAnalysisService(enricher, cache, localModel, scoring);
        ReflectionTestUtils.setField(service, "analysisEnabled", true);
    }

    private static SensorEvent event(String type, String status, double value) {
        return SensorEvent.builder().deviceId("COMP-01").sensorType(type).status(status).value(value).build();
    }

    private void givenContext(int points, boolean maint, boolean weather, boolean bad) {
        when(enricher.enrich(anyString(), anyString())).thenReturn(context(points, maint, weather, bad));
    }

    @Test
    void confidenceReflectsEvidenceAndIsDowngradedByBadSensorData() {
        givenContext(144, true, true, false);
        SensorEvent high = event("TEMPERATURE", "NORMAL", 20);
        service.analyze(high);
        assertThat(high.getAiConfidence()).isEqualTo("HIGH");

        givenContext(144, true, true, true);
        SensorEvent downgraded = event("TEMPERATURE", "NORMAL", 20);
        service.analyze(downgraded);
        assertThat(downgraded.getAiConfidence()).isEqualTo("MEDIUM");

        givenContext(12, true, false, false);
        SensorEvent medium = event("TEMPERATURE", "NORMAL", 20);
        service.analyze(medium);
        assertThat(medium.getAiConfidence()).isEqualTo("MEDIUM");

        givenContext(0, false, true, true);
        SensorEvent low = event("TEMPERATURE", "NORMAL", 20);
        service.analyze(low);
        assertThat(low.getAiConfidence()).isEqualTo("LOW");
    }

    @Test
    void normalReadingsUseRuleBasedSummaryWithoutCallingTheModel() {
        givenContext(10, false, false, false);
        SensorEvent e = event("TEMPERATURE", "NORMAL", 20);

        service.analyze(e);

        verifyNoInteractions(localModel, scoring);
        assertThat(e.getAiRiskScore()).isEqualTo(20);
        assertThat(e.getAiRiskLevel()).isEqualTo("LOW");
        assertThat(e.getAnalysisSource()).isEqualTo("RULE_BASED");
    }

    @Test
    void disabledAnalysisFallsBackToRules() {
        ReflectionTestUtils.setField(service, "analysisEnabled", false);
        givenContext(10, false, false, false);
        SensorEvent e = event("GAS_LEAK", "CRITICAL", 1500);

        service.analyze(e);

        verifyNoInteractions(localModel);
        assertThat(e.getAiRiskScore()).isEqualTo(85);
        assertThat(e.getAiRecommendedAction()).startsWith("EVACUATE");
        assertThat(e.getAiPredictedFailureEta()).isEqualTo("Within 2-4 hours");
    }

    @Test
    void successfulModelRunIsCachedAndScored() {
        givenContext(50, true, false, false);
        SensorEvent e = event("VIBRATION", "WARNING", 6);

        service.analyze(e);

        verify(localModel).enrichEvent(eq(e), any());
        assertThat(e.getAnalysisSource()).isEqualTo("LOCAL_ML_PUBLIC_SAMPLE_BLEND");
        verify(cache).write(eq("COMP-01"), any());
        verify(scoring).enrichAlertMetadata(eq(e), any());
    }

    @Test
    void modelFailureUsesFreshCachedAnalysis() {
        givenContext(50, true, false, false);
        doThrow(new IllegalStateException("model error")).when(localModel).enrichEvent(any(), any());
        when(cache.readFresh("COMP-01")).thenReturn(Optional.of(new CachedAnalysis(
                "LOCAL_CACHE", 70, "HIGH", "cached summary", "cached action", "6h", "MEDIUM", null)));
        SensorEvent e = event("VIBRATION", "WARNING", 6);

        service.analyze(e);

        assertThat(e.getAiIncidentSummary()).isEqualTo("cached summary");
        assertThat(e.getAiRiskScore()).isEqualTo(70);
        assertThat(e.getAnalysisSource()).isEqualTo("LOCAL_CACHE");
        verify(cache, never()).write(anyString(), any());
        verify(scoring).enrichAlertMetadata(eq(e), any());
    }

    @Test
    void modelFailureWithoutCacheUsesRuleBasedAnalysis() {
        givenContext(50, true, false, false);
        doThrow(new IllegalStateException("model error")).when(localModel).enrichEvent(any(), any());
        when(cache.readFresh("COMP-01")).thenReturn(Optional.empty());
        SensorEvent e = event("VIBRATION", "WARNING", 6);

        service.analyze(e);

        assertThat(e.getAiRiskScore()).isEqualTo(55);
        assertThat(e.getAnalysisSource()).isEqualTo("RULE_BASED");
        assertThat(e.getAiRecommendedAction()).contains("mechanical imbalance");
    }
}
