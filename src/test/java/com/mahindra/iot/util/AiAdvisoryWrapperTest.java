package com.mahindra.iot.util;

import com.mahindra.iot.model.SensorEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class AiAdvisoryWrapperTest {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private static SensorEvent criticalEvent() {
        return SensorEvent.builder()
                .deviceId("COMP-01").sensorType("VIBRATION").value(12.0).status("CRITICAL")
                .warningThreshold(4.5).criticalThreshold(10.0)
                .build();
    }

    private static Consumer<SensorEvent> validAdvisor() {
        return e -> {
            e.setAiRiskScore(88);
            e.setAiRiskLevel("HIGH");
            e.setAiConfidence("medium");
            e.setAiIncidentSummary("Bearing wear likely");
            e.setAiRecommendedAction("Inspect bearing");
            e.setAnalysisSource("LOCAL_ML");
            e.setAlertPrecisionScore(80);
        };
    }

    @Test
    void validAdviceIsCopiedAndMarkedAvailable() {
        SensorEvent event = criticalEvent();

        String status = AiAdvisoryWrapper.runGuarded(event, validAdvisor(), Duration.ofSeconds(1), executor);

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_AVAILABLE);
        assertThat(event.getAdvisoryStatus()).isEqualTo("AVAILABLE");
        assertThat(event.getAiRiskScore()).isEqualTo(88);
        assertThat(event.getAiConfidence()).isEqualTo("MEDIUM");
        assertThat(event.getAiIncidentSummary()).isEqualTo("Bearing wear likely");
        assertThat(event.getAnalysisSource()).isEqualTo("LOCAL_ML");
    }

    @Test
    void advisorCannotChangeTheRuleVerdict() {
        SensorEvent event = criticalEvent();
        Consumer<SensorEvent> meddling = validAdvisor().andThen(e -> {
            e.setStatus("NORMAL");
            e.setValue(0.0);
            e.setCriticalThreshold(999.0);
        });

        AiAdvisoryWrapper.runGuarded(event, meddling, Duration.ofSeconds(1), executor);

        assertThat(event.getStatus()).isEqualTo("CRITICAL");
        assertThat(event.getValue()).isEqualTo(12.0);
        assertThat(event.getCriticalThreshold()).isEqualTo(10.0);
        assertThat(event.getAdvisoryStatus()).isEqualTo("AVAILABLE");
    }

    @Test
    void modelDownMarksAdvisoryUnavailable() {
        SensorEvent event = criticalEvent();

        String status = AiAdvisoryWrapper.runGuarded(event, e -> {
            throw new IllegalStateException("model endpoint unreachable");
        }, Duration.ofSeconds(1), executor);

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getAdvisoryUnavailableReason()).isEqualTo("ERROR: IllegalStateException");
        assertThat(event.getAiRiskScore()).isNull();
        assertThat(event.getAnalysisSource()).isEqualTo("UNAVAILABLE");
        assertThat(event.getStatus()).isEqualTo("CRITICAL");
    }

    @Test
    void slowModelTimesOutAndLateWritesDoNotLeakIntoTheEvent() throws Exception {
        SensorEvent event = criticalEvent();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        Consumer<SensorEvent> slow = e -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // cancelled by the wrapper; still write to prove it is isolated
            }
            e.setAiRiskScore(99);
            e.setAiIncidentSummary("late answer");
            finished.countDown();
        };

        long start = System.nanoTime();
        String status = AiAdvisoryWrapper.runGuarded(event, slow, Duration.ofMillis(100), executor);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        release.countDown();
        finished.await(2, TimeUnit.SECONDS);

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getAdvisoryUnavailableReason()).isEqualTo("TIMEOUT");
        assertThat(elapsedMs).isLessThan(2000);
        assertThat(event.getAiRiskScore()).isNull();
        assertThat(event.getAiIncidentSummary()).isNull();
    }

    @Test
    void garbageOutputIsRejected() {
        assertInvalid(e -> {
            validAdvisor().accept(e);
            e.setAiRiskScore(150);
        }, "riskScore out of range");
        assertInvalid(e -> {
            validAdvisor().accept(e);
            e.setAiConfidence("VERY SURE");
        }, "unknown confidence");
        assertInvalid(e -> {
            validAdvisor().accept(e);
            e.setAiIncidentSummary("   ");
        }, "empty summary");
        assertInvalid(e -> {
            validAdvisor().accept(e);
            e.setAlertPrecisionScore(-3);
        }, "precisionScore out of range");
        assertInvalid(e -> {
            validAdvisor().accept(e);
            e.setModelRiskScore(Double.NaN);
        }, "modelRiskScore not finite");
        assertInvalid(e -> { }, "riskScore out of range: null");
    }

    private void assertInvalid(Consumer<SensorEvent> advisor, String reasonFragment) {
        SensorEvent event = criticalEvent();
        String status = AiAdvisoryWrapper.runGuarded(event, advisor, Duration.ofSeconds(1), executor);
        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getAdvisoryUnavailableReason()).startsWith("INVALID_OUTPUT").contains(reasonFragment);
        assertThat(event.getAiRiskScore()).isNull();
        assertThat(event.getStatus()).isEqualTo("CRITICAL");
    }

    @Test
    void saturatedExecutorMarksAdvisoryOverloaded() {
        SensorEvent event = criticalEvent();

        String status = AiAdvisoryWrapper.runGuarded(event, validAdvisor(), Duration.ofSeconds(1), task -> {
            throw new RejectedExecutionException("queue full");
        });

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getAdvisoryUnavailableReason()).isEqualTo("OVERLOADED");
    }

    @Test
    void skippedAdvisoryIsLabelledAndEmpty() {
        SensorEvent event = criticalEvent();
        event.setAiRiskScore(10);

        AiAdvisoryWrapper.markSkipped(event);

        assertThat(event.getAdvisoryStatus()).isEqualTo("SKIPPED");
        assertThat(event.getAiRiskScore()).isNull();
    }

    @Test
    void renderedAdvisoryAlwaysCarriesMandatoryLabels() {
        SensorEvent unavailable = criticalEvent();
        AiAdvisoryWrapper.runGuarded(unavailable, e -> {
            throw new RuntimeException("down");
        }, Duration.ofSeconds(1), executor);

        Map<String, Object> view = AiAdvisoryWrapper.fromEvent(unavailable);

        assertThat(view.get("banner")).isEqualTo("[AI ADVISORY | Not a control action | Rule engine has final authority]");
        assertThat(view.get("notice")).isEqualTo("Not a control action");
        assertThat(view.get("authority")).isEqualTo("Rule engine has final authority");
        assertThat(view.get("available")).isEqualTo(false);
        assertThat(view.get("status")).isEqualTo("UNAVAILABLE");
        assertThat(view.get("unavailableReason")).isEqualTo("ERROR: RuntimeException");
        assertThat(view.get("calibrated")).isEqualTo(false);
    }

    @Test
    void legacyEventsWithoutStatusRenderAsAvailable() {
        SensorEvent legacy = criticalEvent();
        legacy.setAiRiskScore(40);

        Map<String, Object> view = AiAdvisoryWrapper.fromEvent(legacy);

        assertThat(view.get("available")).isEqualTo(true);
        assertThat(view.get("riskScore")).isEqualTo(40);
        assertThat(view.get("reviewStatus")).isEqualTo("DRAFT");
    }
}
