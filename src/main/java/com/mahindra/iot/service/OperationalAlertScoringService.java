package com.mahindra.iot.service;

import com.mahindra.iot.model.SensorEvent;
import org.springframework.stereotype.Service;

/**
 * Adds "how much should an operator trust this alert" metadata to an event:
 * alertPrecisionScore (18-98), alertActionability (HIGH / MEDIUM / LOW), an accuracy note and
 * a likely failure mode. Pure arithmetic - no model call, no I/O.
 */
@Service
public class OperationalAlertScoringService {

    public void enrichAlertMetadata(SensorEvent event, SensorContextEnricher.SensorContext context) {
        if (event == null) {
            return;
        }

        // 45 = neutral risk when the model gave no score.
        int aiRiskScore = 45;
        if (event.getAiRiskScore() != null) {
            aiRiskScore = event.getAiRiskScore();
        }
        double thresholdSupport = thresholdSupport(event);
        double evidenceCoverage = evidenceCoverage(context);
        double dataPenalty = 0.0;
        if (context.hasBadSensorData()) {
            dataPenalty = 0.14;
        }
        double maintenanceBonus = 0.0;
        if (context.hasMaintHistory()) {
            maintenanceBonus = 0.08;
        }

        // Weighted score: how far past the threshold (28) + how much evidence we have (26)
        // + maintenance history - bad sensor data + a small share of the model risk. Clamped 18..98.

        int precisionScore = clampInt((int) Math.round(
            28
                + (thresholdSupport * 28.0)
                + (evidenceCoverage * 26.0)
                + maintenanceBonus * 100.0
                - dataPenalty * 100.0
                + Math.min(12.0, aiRiskScore * 0.12)
        ), 18, 98);

        String confidence = event.getAiConfidence();
        if (confidence == null) {
            confidence = "LOW";
        }
        if ("HIGH".equalsIgnoreCase(confidence)) {
            precisionScore = clampInt(precisionScore + 6, 18, 98);
        } else if ("MEDIUM".equalsIgnoreCase(confidence)) {
            precisionScore = clampInt(precisionScore + 3, 18, 98);
        }

        String actionability = actionabilityFor(precisionScore, aiRiskScore);

        event.setAlertPrecisionScore(precisionScore);
        event.setAlertActionability(actionability);
        event.setAlertAccuracyNote(buildAccuracyNote(event, context, precisionScore, actionability));
        if (event.getPrimaryFailureMode() == null || event.getPrimaryFailureMode().isBlank()) {
            event.setPrimaryFailureMode(inferFailureMode(event));
        }
    }

    /** HIGH = act now, MEDIUM = check soon, LOW = probably noise. */
    private String actionabilityFor(int precisionScore, int aiRiskScore) {
        if (precisionScore >= 78) {
            return "HIGH";
        }
        if (aiRiskScore >= 80 && precisionScore >= 62) {
            return "HIGH";
        }
        if (precisionScore >= 55) {
            return "MEDIUM";
        }
        return "LOW";
    }

    private double thresholdSupport(SensorEvent event) {
        if (event.getValue() == null) {
            return 0.0;
        }

        Double warning = event.getWarningThreshold();
        Double critical = event.getCriticalThreshold();
        if (warning == null && critical == null) {
            return 0.25;
        }

        double value = event.getValue();
        double support = 0.0;

        if (critical != null && critical != 0.0) {
            support = Math.max(support, Math.abs(value / critical));
        }
        if (warning != null && warning != 0.0) {
            support = Math.max(support, Math.abs(value / warning) * 0.85);
        }

        return Math.max(0.0, Math.min(support, 1.4));
    }

    private double evidenceCoverage(SensorContextEnricher.SensorContext context) {
        return clamp(
            Math.min(1.0, context.dataPointsAvailable() / 72.0) * 0.58
                + (context.hasMaintHistory() ? 0.18 : 0.0)
                + (context.hasWeatherContext() ? 0.12 : 0.0)
                + (context.hasBadSensorData() ? 0.0 : 0.12),
            0.0,
            1.0
        );
    }

    private String buildAccuracyNote(SensorEvent event,
                                     SensorContextEnricher.SensorContext context,
                                     int precisionScore,
                                     String actionability) {
        String supportText;
        if (precisionScore >= 75) {
            supportText = "strong evidence support";
        } else if (precisionScore >= 55) {
            supportText = "moderate evidence support";
        } else {
            supportText = "limited corroboration";
        }

        String dataText;
        if (context.hasBadSensorData()) {
            dataText = "Sensor quality issues reduce trust and require operator confirmation.";
        } else {
            dataText = "Sensor quality is currently acceptable.";
        }

        return "Alert precision is " + precisionScore + "/100 with " + actionability
            + " actionability based on " + supportText + ". " + dataText;
    }

    private String inferFailureMode(SensorEvent event) {
        String sensorType = "";
        if (event.getSensorType() != null) {
            sensorType = event.getSensorType().toUpperCase();
        }
        return switch (sensorType) {
            case "VIBRATION" -> "rotating assembly degradation";
            case "BEARING_TEMPERATURE", "TEMPERATURE" -> "thermal stress or lubrication breakdown";
            case "PRESSURE", "OIL_PRESSURE", "INSTRUMENT_AIR_PRESSURE" -> "pressure containment or supply instability";
            case "GAS_LEAK" -> "containment breach";
            case "MOTOR_CURRENT" -> "electrical overload or mechanical drag";
            case "VOLTAGE" -> "power quality instability";
            default -> "threshold breach";
        };
    }

    private double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    private int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
