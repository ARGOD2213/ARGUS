package com.mahindra.iot.config;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;

/**
 * Fixed WARNING / CRITICAL thresholds used by the Spring Boot ingest path
 * ({@code SensorEventService}).
 *
 * <p>Three kinds of sensors:
 * <ul>
 *   <li><b>Binary</b> (MOTION, DOOR_SENSOR, WATER_LEAK): value 1 = CRITICAL, 0 = NORMAL.</li>
 *   <li><b>Low is bad</b> (OIL_PRESSURE, POWER_FACTOR, BATTERY_LEVEL): the alarm fires when the
 *   value drops to or below the limit.</li>
 *   <li><b>High is bad</b> (everything else): the alarm fires when the value reaches the limit.</li>
 * </ul>
 *
 * <p>Note: the AWS Lambda rule engine does NOT use this class. It reads its own rules from
 * {@code lambda/rule_engine/config/rules.json} (stored in S3), and some limits differ - see the
 * README section "Two rule sets".
 */
@Component
public class ThresholdConfig {

    public static final String NORMAL = "NORMAL";
    public static final String WARNING = "WARNING";
    public static final String CRITICAL = "CRITICAL";

    /** Warning and critical limit of one sensor type. */
    record Levels(double warning, double critical) {
    }

    private static final Set<String> BINARY_SENSORS = Set.of("MOTION", "DOOR_SENSOR", "WATER_LEAK");

    /** High-is-bad sensors: value >= limit raises the level. */
    private static final Map<String, Levels> HIGH_IS_BAD = Map.ofEntries(
        Map.entry("TEMPERATURE",            new Levels(35.0, 50.0)),
        Map.entry("HUMIDITY",               new Levels(70.0, 90.0)),
        Map.entry("CO2",                    new Levels(1000.0, 2000.0)),
        Map.entry("AIR_QUALITY",            new Levels(100.0, 200.0)),
        Map.entry("BAROMETRIC_PRESSURE",    new Levels(1020.0, 1040.0)),
        Map.entry("VIBRATION",              new Levels(4.5, 10.0)),
        Map.entry("ACOUSTIC_EMISSION",      new Levels(85.0, 100.0)),
        Map.entry("MOTOR_CURRENT",          new Levels(80.0, 100.0)),
        Map.entry("RPM",                    new Levels(3200.0, 3600.0)),
        Map.entry("BEARING_TEMPERATURE",    new Levels(70.0, 90.0)),
        Map.entry("GAS_LEAK",               new Levels(500.0, 1000.0)),
        Map.entry("SMOKE_DENSITY",          new Levels(10.0, 25.0)),
        Map.entry("CHEMICAL_CONCENTRATION", new Levels(50.0, 150.0)),
        Map.entry("VOLTAGE",                new Levels(240.0, 260.0)),
        Map.entry("POWER_CONSUMPTION",      new Levels(80.0, 95.0)),
        Map.entry("LOAD_CELL",              new Levels(900.0, 1000.0))
    );

    /** Low-is-bad sensors: value <= limit raises the level (critical limit is the lower one). */
    private static final Map<String, Levels> LOW_IS_BAD = Map.of(
        "OIL_PRESSURE",  new Levels(1.5, 0.5),    // bar
        "POWER_FACTOR",  new Levels(0.85, 0.70),
        "BATTERY_LEVEL", new Levels(30.0, 10.0)   // %
    );

    /**
     * Limits used for a sensor type we do not know. They are so high that real readings stay
     * NORMAL, while the old behaviour (an extreme value still alerts) is kept.
     */
    private static final Levels UNKNOWN_SENSOR_LEVELS = new Levels(9999.0, 99999.0);

    /** @return NORMAL, WARNING or CRITICAL. */
    public String evaluate(String sensorType, double value) {
        String type = sensorType.toUpperCase();

        if (BINARY_SENSORS.contains(type)) {
            if (value >= 1.0) {
                return CRITICAL;
            }
            return NORMAL;
        }

        Levels lowLevels = LOW_IS_BAD.get(type);
        if (lowLevels != null) {
            if (value <= lowLevels.critical()) {
                return CRITICAL;
            }
            if (value <= lowLevels.warning()) {
                return WARNING;
            }
            return NORMAL;
        }

        Levels highLevels = HIGH_IS_BAD.getOrDefault(type, UNKNOWN_SENSOR_LEVELS);
        if (value >= highLevels.critical()) {
            return CRITICAL;
        }
        if (value >= highLevels.warning()) {
            return WARNING;
        }
        return NORMAL;
    }

    /** @return the warning limit, or 0 for binary/unknown sensors. */
    public double getWarningThreshold(String sensorType) {
        Levels levels = findConfiguredLevels(sensorType);
        if (levels == null) {
            return 0.0;
        }
        return levels.warning();
    }

    /** @return the critical limit, or 0 for binary/unknown sensors. */
    public double getCriticalThreshold(String sensorType) {
        Levels levels = findConfiguredLevels(sensorType);
        if (levels == null) {
            return 0.0;
        }
        return levels.critical();
    }

    private static Levels findConfiguredLevels(String sensorType) {
        String type = sensorType.toUpperCase();
        Levels lowLevels = LOW_IS_BAD.get(type);
        if (lowLevels != null) {
            return lowLevels;
        }
        return HIGH_IS_BAD.get(type);
    }
}
