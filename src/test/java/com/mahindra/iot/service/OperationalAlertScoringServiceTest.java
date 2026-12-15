package com.mahindra.iot.service;

import com.mahindra.iot.model.SensorEvent;
import org.junit.jupiter.api.Test;

import static com.mahindra.iot.service.TestContexts.context;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class OperationalAlertScoringServiceTest {

    private final OperationalAlertScoringService service = new OperationalAlertScoringService();

    private static SensorEvent event(String type, double value, double warn, double crit, Integer risk, String confidence) {
        return SensorEvent.builder()
                .deviceId("M-1").sensorType(type).value(value)
                .warningThreshold(warn).criticalThreshold(crit)
                .aiRiskScore(risk).aiConfidence(confidence)
                .build();
    }

    @Test
    void strongEvidenceIsClampedToMaximumAndHighlyActionable() {
        SensorEvent e = event("VIBRATION", 12, 4.5, 10, 90, "HIGH");

        service.enrichAlertMetadata(e, context(72, true, true, false));

        assertThat(e.getAlertPrecisionScore()).isEqualTo(98);
        assertThat(e.getAlertActionability()).isEqualTo("HIGH");
        assertThat(e.getPrimaryFailureMode()).isEqualTo("rotating assembly degradation");
        assertThat(e.getAlertAccuracyNote()).contains("98/100").contains("strong evidence support");
    }

    @Test
    void weakEvidenceAndBadSensorDataGiveLowActionability() {
        SensorEvent e = event("TEMPERATURE", 1, 35, 50, null, "LOW");

        service.enrichAlertMetadata(e, context(0, false, false, true));

        assertThat(e.getAlertPrecisionScore()).isEqualTo(20);
        assertThat(e.getAlertActionability()).isEqualTo("LOW");
        assertThat(e.getAlertAccuracyNote())
                .contains("limited corroboration")
                .contains("Sensor quality issues");
    }

    @Test
    void highRiskPromotesModeratePrecisionToHighActionability() {
        SensorEvent highRisk = event("TEMPERATURE", 40, 35, 50, 85, "LOW");
        SensorEvent lowerRisk = event("TEMPERATURE", 40, 35, 50, 50, "LOW");

        service.enrichAlertMetadata(highRisk, context(36, false, false, false));
        service.enrichAlertMetadata(lowerRisk, context(36, false, false, false));

        assertThat(highRisk.getAlertPrecisionScore()).isEqualTo(76);
        assertThat(highRisk.getAlertActionability()).isEqualTo("HIGH");
        assertThat(lowerRisk.getAlertPrecisionScore()).isEqualTo(72);
        assertThat(lowerRisk.getAlertActionability()).isEqualTo("MEDIUM");
    }

    @Test
    void scoreAlwaysStaysWithinBounds() {
        for (double value : new double[]{-1e9, -1, 0, 0.001, 50, 1e9}) {
            SensorEvent e = event("VOLTAGE", value, 240, 260, 100, "HIGH");
            service.enrichAlertMetadata(e, context(1000, true, true, false));
            assertThat(e.getAlertPrecisionScore()).isBetween(18, 98);
        }
    }

    @Test
    void keepsExistingFailureModeAndInfersByType() {
        SensorEvent existing = event("VIBRATION", 12, 4.5, 10, 50, "LOW");
        existing.setPrimaryFailureMode("misalignment");
        SensorEvent gas = event("GAS_LEAK", 1200, 500, 1000, 50, "LOW");
        SensorEvent unknown = event("LOAD_CELL", 950, 900, 1000, 50, "LOW");

        service.enrichAlertMetadata(existing, context(10, false, false, false));
        service.enrichAlertMetadata(gas, context(10, false, false, false));
        service.enrichAlertMetadata(unknown, context(10, false, false, false));

        assertThat(existing.getPrimaryFailureMode()).isEqualTo("misalignment");
        assertThat(gas.getPrimaryFailureMode()).isEqualTo("containment breach");
        assertThat(unknown.getPrimaryFailureMode()).isEqualTo("threshold breach");
    }

    @Test
    void nullEventIsIgnored() {
        assertThatCode(() -> service.enrichAlertMetadata(null, context(0, false, false, false)))
                .doesNotThrowAnyException();
    }
}
