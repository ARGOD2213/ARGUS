package com.mahindra.iot.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class ThresholdConfigTest {

    private final ThresholdConfig config = new ThresholdConfig();

    @ParameterizedTest(name = "{0}={1} -> {2}")
    @CsvSource({
            // high-is-bad: warning and critical boundaries are inclusive
            "TEMPERATURE, 34.99, NORMAL",
            "TEMPERATURE, 35.0, WARNING",
            "TEMPERATURE, 49.99, WARNING",
            "TEMPERATURE, 50.0, CRITICAL",
            "VIBRATION, 4.4, NORMAL",
            "VIBRATION, 4.5, WARNING",
            "VIBRATION, 10.0, CRITICAL",
            "GAS_LEAK, 499, NORMAL",
            "GAS_LEAK, 1000, CRITICAL",
            // low-is-bad
            "OIL_PRESSURE, 2.0, NORMAL",
            "OIL_PRESSURE, 1.5, WARNING",
            "OIL_PRESSURE, 0.5, CRITICAL",
            "OIL_PRESSURE, 0.0, CRITICAL",
            "POWER_FACTOR, 0.86, NORMAL",
            "POWER_FACTOR, 0.85, WARNING",
            "POWER_FACTOR, 0.70, CRITICAL",
            "BATTERY_LEVEL, 31, NORMAL",
            "BATTERY_LEVEL, 10, CRITICAL",
            // binary sensors: any trigger is critical
            "WATER_LEAK, 0, NORMAL",
            "WATER_LEAK, 1, CRITICAL",
            "DOOR_SENSOR, 1, CRITICAL",
            "MOTION, 0.5, NORMAL"
    })
    void evaluatesSeverityAtBoundaries(String sensorType, double value, String expected) {
        assertThat(config.evaluate(sensorType, value)).isEqualTo(expected);
    }

    @Test
    void sensorTypeIsCaseInsensitive() {
        assertThat(config.evaluate("temperature", 60)).isEqualTo("CRITICAL");
        assertThat(config.evaluate("Oil_Pressure", 1.0)).isEqualTo("WARNING");
    }

    @Test
    void unknownSensorNeverAlertsOnOrdinaryValues() {
        assertThat(config.evaluate("UNKNOWN_SENSOR", 5000)).isEqualTo("NORMAL");
        assertThat(config.getWarningThreshold("UNKNOWN_SENSOR")).isZero();
        assertThat(config.getCriticalThreshold("UNKNOWN_SENSOR")).isZero();
    }

    @Test
    void exposesThresholdsForBothDirections() {
        assertThat(config.getWarningThreshold("TEMPERATURE")).isEqualTo(35.0);
        assertThat(config.getCriticalThreshold("TEMPERATURE")).isEqualTo(50.0);
        assertThat(config.getWarningThreshold("OIL_PRESSURE")).isEqualTo(1.5);
        assertThat(config.getCriticalThreshold("OIL_PRESSURE")).isEqualTo(0.5);
    }

    @Test
    void everyConfiguredHighSensorHasCriticalAboveWarning() {
        for (String type : new String[]{"TEMPERATURE", "HUMIDITY", "CO2", "AIR_QUALITY", "BAROMETRIC_PRESSURE",
                "VIBRATION", "ACOUSTIC_EMISSION", "MOTOR_CURRENT", "RPM", "BEARING_TEMPERATURE", "GAS_LEAK",
                "SMOKE_DENSITY", "CHEMICAL_CONCENTRATION", "VOLTAGE", "POWER_CONSUMPTION", "LOAD_CELL"}) {
            assertThat(config.getCriticalThreshold(type))
                    .as(type)
                    .isGreaterThan(config.getWarningThreshold(type));
        }
    }
}
