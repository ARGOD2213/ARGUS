package com.mahindra.iot.util;

import com.mahindra.iot.model.SensorEvent;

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

/**
 * Boundary between the deterministic rule engine and the advisory (model) layer.
 *
 * <p>Two jobs:
 * <ol>
 *   <li>{@link #runGuarded} runs the advisory step on a <em>copy</em> of the event, with a time
 *   budget, and only copies advisory fields back when the result is valid. The rule verdict
 *   ({@code status}, {@code value}, thresholds) is never taken from the advisory copy, so a model
 *   that is down, slow or returns garbage cannot suppress or change an alert.</li>
 *   <li>{@link #fromEvent} renders the advisory block shown to operators with the mandatory
 *   "not a control action" labels (ADR-003).</li>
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

    private static final String LABEL = "AI ADVISORY";
    private static final String NOTICE = "Not a control action";
    private static final String AUTHORITY = "Rule engine has final authority";
    private static final String BANNER = "[AI ADVISORY | Not a control action | Rule engine has final authority]";
    private static final String VALID_FOR = "30 minutes";
    private static final Set<String> CONFIDENCE_LEVELS = Set.of("LOW", "MEDIUM", "HIGH");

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
        CompletableFuture<Void> future;
        try {
            future = CompletableFuture.runAsync(() -> advisor.accept(draft), executor);
        } catch (RejectedExecutionException e) {
            // Thread pool and its queue are full: skip the advisory rather than wait.
            return markUnavailable(event, REASON_OVERLOADED);
        }

        try {
            future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // Over budget: stop waiting. cancel(true) interrupts the worker thread if it can.
            future.cancel(true);
            return markUnavailable(event, REASON_TIMEOUT);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause == null) {
                cause = e;
            }
            return markUnavailable(event, REASON_ERROR + ": " + cause.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return markUnavailable(event, REASON_INTERRUPTED);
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
