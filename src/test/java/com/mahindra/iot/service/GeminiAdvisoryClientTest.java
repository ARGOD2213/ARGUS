package com.mahindra.iot.service;

import com.mahindra.iot.model.SensorEvent;
import com.mahindra.iot.util.AiAdvisoryWrapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.hamcrest.Matchers.containsString;

/**
 * Tests the Gemini client and its guarded use in {@link AiAdvisoryWrapper#runGeminiAdvisory}.
 *
 * <p>No real Gemini API is ever called: the RestClient is bound to {@link MockRestServiceServer},
 * which answers in-process with the responses set up in each test.
 */
class GeminiAdvisoryClientTest {

    private static final String BASE_URL = "http://gemini.test";
    private static final String ENDPOINT = BASE_URL + "/v1beta/models/gemini-test:generateContent";
    private static final String GOOD_RESPONSE = """
            {"candidates":[{"content":{"role":"model","parts":[
              {"text":"Check the compressor bearing temperature first. "},
              {"text":"Vibration is above the critical limit."}]}}]}
            """;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private MockRestServiceServer server;
    private GeminiAdvisoryClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        server = MockRestServiceServer.bindTo(builder).build();
        client = new GeminiAdvisoryClient(builder.build(), "test-key", "gemini-test");
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    private static SensorEvent criticalEvent() {
        return SensorEvent.builder()
                .deviceId("COMP-01").sensorType("VIBRATION").value(12.0).unit("mm/s").status("CRITICAL")
                .warningThreshold(4.5).criticalThreshold(10.0).location("Compressor hall")
                .alertId("alert-1")
                .build();
    }

    private String runThroughWrapper(SensorEvent event, Duration budget) {
        return AiAdvisoryWrapper.runGeminiAdvisory(event, client, budget, executor);
    }

    // ── success ─────────────────────────────────────────────────────────────

    @Test
    void successSendsTheAlertFactsAndStoresTheNote() {
        server.expect(requestTo(ENDPOINT))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-key"))
                .andExpect(jsonPath("$.contents[0].parts[0].text", containsString("Device: COMP-01")))
                .andExpect(jsonPath("$.contents[0].parts[0].text", containsString("Severity: CRITICAL")))
                .andExpect(jsonPath("$.contents[0].parts[0].text", containsString("Critical threshold: 10.0")))
                .andRespond(withSuccess(GOOD_RESPONSE, MediaType.APPLICATION_JSON));
        SensorEvent event = criticalEvent();

        String status = runThroughWrapper(event, Duration.ofSeconds(2));

        server.verify();
        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_AVAILABLE);
        assertThat(event.getGeminiAdvisoryStatus()).isEqualTo("AVAILABLE");
        assertThat(event.getGeminiAdvisory())
                .isEqualTo("Check the compressor bearing temperature first. Vibration is above the critical limit.");
        assertThat(event.getGeminiAdvisoryReason()).isNull();
        // The rule verdict is never touched by the model step.
        assertThat(event.getStatus()).isEqualTo("CRITICAL");
        assertThat(event.getValue()).isEqualTo(12.0);
    }

    @Test
    void promptLeavesOutMissingFacts() {
        SensorEvent event = SensorEvent.builder().deviceId("PUMP-02").status("WARNING").build();

        String prompt = GeminiAdvisoryClient.buildPrompt(event);

        assertThat(prompt).contains("Device: PUMP-02").contains("Severity: WARNING");
        assertThat(prompt).doesNotContain("Location").doesNotContain("null");
    }

    // ── HTTP errors ─────────────────────────────────────────────────────────

    @Test
    void http429MarksTheNoteUnavailable() {
        server.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        SensorEvent event = criticalEvent();

        String status = runThroughWrapper(event, Duration.ofSeconds(2));

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getGeminiAdvisoryReason()).isEqualTo("ERROR: TooManyRequests");
        assertThat(event.getGeminiAdvisory()).isNull();
        assertThat(event.getStatus()).isEqualTo("CRITICAL");
    }

    @Test
    void http500MarksTheNoteUnavailable() {
        server.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        SensorEvent event = criticalEvent();

        String status = runThroughWrapper(event, Duration.ofSeconds(2));

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getGeminiAdvisoryReason()).isEqualTo("ERROR: InternalServerError");
    }

    @Test
    void clientThrowsErrorsInsteadOfHidingThem() {
        server.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        server.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        server.expect(requestTo(ENDPOINT)).andRespond(withException(new SocketTimeoutException("Read timed out")));

        assertThatThrownBy(() -> client.generateAdvisory(criticalEvent()))
                .isInstanceOf(HttpClientErrorException.TooManyRequests.class);
        assertThatThrownBy(() -> client.generateAdvisory(criticalEvent()))
                .isInstanceOf(HttpServerErrorException.InternalServerError.class);
        assertThatThrownBy(() -> client.generateAdvisory(criticalEvent()))
                .isInstanceOf(ResourceAccessException.class);
    }

    // ── timeouts ────────────────────────────────────────────────────────────

    @Test
    void httpReadTimeoutMarksTheNoteUnavailable() {
        server.expect(requestTo(ENDPOINT)).andRespond(withException(new SocketTimeoutException("Read timed out")));
        SensorEvent event = criticalEvent();

        String status = runThroughWrapper(event, Duration.ofSeconds(2));

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getGeminiAdvisoryReason()).isEqualTo("ERROR: ResourceAccessException");
    }

    @Test
    void slowAnswerPastTheTimeBudgetMarksTheNoteTimedOut() {
        server.expect(requestTo(ENDPOINT)).andRespond(slowly(withSuccess(GOOD_RESPONSE, MediaType.APPLICATION_JSON)));
        SensorEvent event = criticalEvent();

        long start = System.nanoTime();
        String status = runThroughWrapper(event, Duration.ofMillis(100));
        long elapsedMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getGeminiAdvisoryReason()).isEqualTo("TIMEOUT");
        assertThat(elapsedMs).isLessThan(1000);
        assertThat(event.getGeminiAdvisory()).isNull();
    }

    /** Answers like {@code delegate}, but only after 800 ms. */
    private static ResponseCreator slowly(ResponseCreator delegate) {
        return request -> {
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return delegate.createResponse(request);
        };
    }

    // ── bad output ──────────────────────────────────────────────────────────

    @Test
    void malformedJsonMarksTheNoteUnavailable() {
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("{\"candidates\": [ not json", MediaType.APPLICATION_JSON));
        SensorEvent event = criticalEvent();

        String status = runThroughWrapper(event, Duration.ofSeconds(2));

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getGeminiAdvisoryReason()).startsWith("ERROR: ");
        assertThat(event.getGeminiAdvisory()).isNull();
    }

    @Test
    void malformedJsonIsThrownByTheClient() {
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("not json at all", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.generateAdvisory(criticalEvent()))
                .isInstanceOf(RestClientException.class);
    }

    @Test
    void responseWithoutTextIsRejectedAsInvalidOutput() {
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("{\"candidates\": []}", MediaType.APPLICATION_JSON));
        SensorEvent event = criticalEvent();

        String status = runThroughWrapper(event, Duration.ofSeconds(2));

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getGeminiAdvisoryReason()).isEqualTo("INVALID_OUTPUT: empty advisory");
    }

    @Test
    void overlongTextIsRejectedAsInvalidOutput() {
        String longText = "x".repeat(1500);
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess(
                "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"" + longText + "\"}]}}]}",
                MediaType.APPLICATION_JSON));
        SensorEvent event = criticalEvent();

        runThroughWrapper(event, Duration.ofSeconds(2));

        assertThat(event.getGeminiAdvisoryReason()).startsWith("INVALID_OUTPUT: advisory too long");
    }

    // ── missing key / pool full ─────────────────────────────────────────────

    @Test
    void missingKeyDisablesTheClientAndSendsNoRequest() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer noCallsExpected = MockRestServiceServer.bindTo(builder).build();
        GeminiAdvisoryClient keyless = new GeminiAdvisoryClient(builder.build(), "", "gemini-test");
        SensorEvent event = criticalEvent();

        String status = AiAdvisoryWrapper.runGeminiAdvisory(event, keyless, Duration.ofSeconds(1), executor);

        assertThat(keyless.isEnabled()).isFalse();
        assertThat(keyless.status()).isEqualTo("DISABLED");
        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getGeminiAdvisoryReason()).isEqualTo("DISABLED");
        assertThatThrownBy(() -> keyless.generateAdvisory(event)).isInstanceOf(IllegalStateException.class);
        noCallsExpected.verify();
    }

    @Test
    void springConstructorWithoutKeyIsDisabled() {
        GeminiAdvisoryClient fromProperties = new GeminiAdvisoryClient("", "gemini-2.5-flash", BASE_URL, 500);

        assertThat(fromProperties.isEnabled()).isFalse();
        assertThat(fromProperties.status()).isEqualTo("DISABLED");
    }

    @Test
    void fullThreadPoolMarksTheNoteOverloaded() {
        SensorEvent event = criticalEvent();

        String status = AiAdvisoryWrapper.runGeminiAdvisory(event, client, Duration.ofSeconds(1), task -> {
            throw new RejectedExecutionException("queue full");
        });

        assertThat(status).isEqualTo(AiAdvisoryWrapper.STATUS_UNAVAILABLE);
        assertThat(event.getGeminiAdvisoryReason()).isEqualTo("OVERLOADED");
    }

    @Test
    void renderedAdvisoryShowsTheGeminiNoteAndItsStatus() {
        server.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        SensorEvent event = criticalEvent();
        runThroughWrapper(event, Duration.ofSeconds(2));

        var view = AiAdvisoryWrapper.fromEvent(event);
        var normalView = AiAdvisoryWrapper.fromEvent(SensorEvent.builder().status("NORMAL").build());

        assertThat(view.get("geminiAdvisoryStatus")).isEqualTo("UNAVAILABLE");
        assertThat(view.get("geminiAdvisoryReason")).isEqualTo("ERROR: TooManyRequests");
        assertThat(view.get("banner")).isEqualTo("[AI ADVISORY | Not a control action | Rule engine has final authority]");
        assertThat(normalView.get("geminiAdvisoryStatus")).isEqualTo("NOT_REQUESTED");
    }
}
