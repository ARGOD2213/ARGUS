package com.mahindra.iot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.mahindra.iot.model.SensorEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

/**
 * Calls the Gemini {@code generateContent} REST API to write a short advisory note for the
 * operator of an alert.
 *
 * <p>This class only does the HTTP call. It does not catch errors: HTTP 429/500, timeouts and
 * unreadable JSON are thrown to the caller, and {@code AiAdvisoryWrapper.runGeminiAdvisory}
 * turns them into advisory status UNAVAILABLE. The rule verdict and the alert never depend on it.
 *
 * <p>The API key comes from the {@code GEMINI_API_KEY} environment variable
 * ({@code ai.gemini.api-key}). With no key the client reports itself disabled and no request is
 * ever sent.
 */
@Component
@Slf4j
public class GeminiAdvisoryClient {

    private static final String API_KEY_HEADER = "x-goog-api-key";
    private static final int MAX_OUTPUT_TOKENS = 200;

    private final RestClient restClient;
    private final String apiKey;
    private final String model;

    /** Used by Spring: builds a RestClient with short connect/read timeouts. */
    @Autowired
    public GeminiAdvisoryClient(@Value("${ai.gemini.api-key:}") String apiKey,
                                @Value("${ai.gemini.model:gemini-2.5-flash}") String model,
                                @Value("${ai.gemini.base-url:https://generativelanguage.googleapis.com}") String baseUrl,
                                @Value("${ai.gemini.timeout-ms:3000}") int timeoutMs) {
        this(buildRestClient(baseUrl, timeoutMs), apiKey, model);
        if (isEnabled()) {
            log.info("Gemini advisory enabled (model={})", model);
        } else {
            log.info("Gemini advisory disabled: no GEMINI_API_KEY configured");
        }
    }

    /** Used by tests: takes a ready RestClient (for example one bound to MockRestServiceServer). */
    GeminiAdvisoryClient(RestClient restClient, String apiKey, String model) {
        this.restClient = restClient;
        this.apiKey = apiKey;
        this.model = model;
    }

    private static RestClient buildRestClient(String baseUrl, int timeoutMs) {
        // The read timeout matters for the thread pool: the wrapper stops WAITING after its own
        // time budget, but only this timeout actually frees the pool thread doing the call.
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(timeoutMs);
        requestFactory.setReadTimeout(timeoutMs);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(requestFactory)
                .build();
    }

    /** True only when an API key is configured. */
    public boolean isEnabled() {
        return apiKey != null && !apiKey.isBlank();
    }

    /** "ENABLED" or "DISABLED", for logs and the platform status page. */
    public String status() {
        if (isEnabled()) {
            return "ENABLED";
        }
        return "DISABLED";
    }

    public String getModel() {
        return model;
    }

    /**
     * Sends the alert facts to Gemini and returns the advisory text (trimmed). Returns an empty
     * string if the response has no text; the wrapper rejects that as invalid output.
     *
     * @throws IllegalStateException if called while disabled
     * @throws org.springframework.web.client.RestClientException on HTTP errors, timeouts or bad JSON
     */
    public String generateAdvisory(SensorEvent event) {
        if (!isEnabled()) {
            throw new IllegalStateException("Gemini advisory is disabled (no API key)");
        }

        Map<String, Object> requestBody = buildRequestBody(buildPrompt(event));

        JsonNode response = restClient.post()
                .uri("/v1beta/models/{model}:generateContent", model)
                .header(API_KEY_HEADER, apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody)
                .retrieve()
                .body(JsonNode.class);

        return extractText(response);
    }

    /** Builds the prompt from the alert facts only; the model is told the alert is already final. */
    static String buildPrompt(SensorEvent event) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("You assist a plant operator. The rule engine has ALREADY raised this alert; ")
              .append("do not question or cancel it. In at most 3 short sentences, say what the ")
              .append("operator should check first and why. Plain text, no markdown.\n\n");
        prompt.append("Alert facts:\n");
        appendFact(prompt, "Device", event.getDeviceId());
        appendFact(prompt, "Location", event.getLocation());
        appendFact(prompt, "Sensor", event.getSensorType());
        if (event.getValue() != null) {
            appendFact(prompt, "Reading", event.getValue() + " " + nullToEmpty(event.getUnit()));
        }
        appendFact(prompt, "Severity", event.getStatus());
        appendFact(prompt, "Warning threshold", event.getWarningThreshold());
        appendFact(prompt, "Critical threshold", event.getCriticalThreshold());
        appendFact(prompt, "Local model risk score (0-100)", event.getAiRiskScore());
        appendFact(prompt, "Local model summary", event.getAiIncidentSummary());
        appendFact(prompt, "Weather note", event.getWeatherCorrelationNote());
        return prompt.toString();
    }

    private static void appendFact(StringBuilder prompt, String name, Object value) {
        // Missing facts are left out instead of sending "null" to the model.
        if (value == null || value.toString().isBlank()) {
            return;
        }
        prompt.append("- ").append(name).append(": ").append(value.toString().trim()).append('\n');
    }

    private static String nullToEmpty(String value) {
        if (value == null) {
            return "";
        }
        return value;
    }

    /** Request body in the shape generateContent expects: contents[].parts[].text. */
    private static Map<String, Object> buildRequestBody(String prompt) {
        Map<String, Object> part = Map.of("text", prompt);
        Map<String, Object> content = Map.of("role", "user", "parts", List.of(part));
        Map<String, Object> generationConfig = Map.of(
                "temperature", 0.2,
                "maxOutputTokens", MAX_OUTPUT_TOKENS);
        return Map.of(
                "contents", List.of(content),
                "generationConfig", generationConfig);
    }

    /** Reads candidates[0].content.parts[*].text. Missing pieces give an empty string. */
    private static String extractText(JsonNode response) {
        if (response == null) {
            return "";
        }
        JsonNode parts = response.path("candidates").path(0).path("content").path("parts");
        StringBuilder text = new StringBuilder();
        for (JsonNode part : parts) {
            text.append(part.path("text").asText(""));
        }
        return text.toString().trim();
    }
}
