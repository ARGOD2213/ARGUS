package com.mahindra.iot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mahindra.iot.dto.SensorIngestRequest;
import com.mahindra.iot.model.Alert;
import com.mahindra.iot.model.SensorEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * SQS FIFO producer and consumer for the Spring Boot API.
 *
 * <ul>
 *   <li>{@link #enqueueEvent} / {@link #enqueueAlert} - send messages (never throw).</li>
 *   <li>{@link #pollQueue} - every 10 s, read up to 10 telemetry messages and ingest them through
 *   {@link SensorEventService#ingestEvent}.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SqsService {

    private static final String ATTR_MESSAGE_GROUP_ID = "MessageGroupId";
    private static final int PROCESSED_ID_CAPACITY = 10_000;

    private final SqsClient sqsClient;
    private final ObjectMapper objectMapper;
    // ObjectProvider breaks the circular dependency SensorEventService -> SqsService -> SensorEventService.
    private final ObjectProvider<SensorEventService> sensorEventServiceProvider;

    /** Message ids this instance already ingested, to skip SQS redeliveries (at-least-once). */
    private final RecentMessageIds processedMessageIds = new RecentMessageIds(PROCESSED_ID_CAPACITY);

    @Value("${aws.sqs.queue.url:}")
    private String queueUrl;

    /** What happened to one message; decides whether it is deleted from the queue. */
    enum Outcome { PROCESSED, DUPLICATE, IGNORED, POISON, RETRY }

    // ── CONSUMER ────────────────────────────────────────────────────────────

    /**
     * Polls the telemetry queue and ingests each message.
     *
     * <p>Delivery semantics (SQS is at-least-once, FIFO included):
     * <ul>
     *   <li>Processed OK: message is deleted.</li>
     *   <li>Malformed body (poison): logged and deleted, because a retry can never succeed.</li>
     *   <li>Ingest failure (e.g. DynamoDB down): message is NOT deleted, so it becomes visible
     *   again after the visibility timeout and is retried, then moved to the DLQ by the
     *   queue's redrive policy.</li>
     *   <li>FIFO: once a message of a group fails, later messages of the same group in this
     *   batch are left undeleted and unprocessed, so the group is retried in order.</li>
     *   <li>Redelivery of a message already ingested by this instance (e.g. the delete call
     *   failed) is detected by message id and only deleted, not ingested twice.</li>
     * </ul>
     */
    @Scheduled(fixedDelay = 10000)
    public void pollQueue() {
        if (queueUrl == null || queueUrl.isBlank()) {
            log.debug("SQS queue URL not configured - skipping poll");
            return;
        }
        List<Message> messages;
        try {
            ReceiveMessageRequest request = ReceiveMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .maxNumberOfMessages(10)
                    .waitTimeSeconds(5)       // long polling: fewer empty (billed) receives
                    .visibilityTimeout(30)    // hidden from other consumers for 30 s while we work
                    .attributeNamesWithStrings(ATTR_MESSAGE_GROUP_ID)
                    .build();
            messages = sqsClient.receiveMessage(request).messages();
        } catch (Exception e) {
            // Keep the scheduler alive; the next poll tries again.
            log.warn("SQS poll error: {}", e.getMessage());
            return;
        }
        if (!messages.isEmpty()) {
            log.info("SQS poll: {} messages received", messages.size());
        }
        processBatch(messages);
    }

    void processBatch(List<Message> messages) {
        // Groups that already had a failure in this batch. Skipping their later messages keeps
        // FIFO order: message 2 of a group must never be processed before message 1.
        Set<String> blockedGroups = new HashSet<>();

        for (Message message : messages) {
            String group = message.attributesAsStrings().get(ATTR_MESSAGE_GROUP_ID);
            if (group != null && blockedGroups.contains(group)) {
                log.warn("Skipping SQS message {}: earlier message in group {} failed (FIFO order kept)",
                        message.messageId(), group);
                continue;
            }

            Outcome outcome = processMessage(message);
            if (outcome == Outcome.RETRY) {
                if (group != null) {
                    blockedGroups.add(group);
                }
                continue; // not deleted -> SQS redelivers it after the visibility timeout
            }
            delete(message);
        }
    }

    Outcome processMessage(Message message) {
        if (processedMessageIds.contains(message.messageId())) {
            log.info("SQS message {} already ingested by this instance - deleting duplicate", message.messageId());
            return Outcome.DUPLICATE;
        }

        JsonNode body;
        try {
            body = readJsonObject(message.body());
        } catch (Exception e) {
            logPoison(message, e.getMessage());
            return Outcome.POISON;
        }

        if (body.hasNonNull("alertId")) {
            // Alerts published by enqueueAlert are not telemetry; re-ingesting one would
            // raise a new alert for the same reading and loop forever.
            log.debug("SQS message {} is an alert record, not telemetry - not ingested", message.messageId());
            return Outcome.IGNORED;
        }

        SensorIngestRequest request;
        try {
            request = objectMapper.treeToValue(body, SensorIngestRequest.class);
            requireTelemetryFields(request);
        } catch (Exception e) {
            logPoison(message, e.getMessage());
            return Outcome.POISON;
        }

        try {
            log.info("SQS message received: device={}, type={}, value={}",
                    request.getDeviceId(), request.getSensorType(), request.getValue());
            sensorEventServiceProvider.getObject().ingestEvent(request);
            processedMessageIds.add(message.messageId());
            return Outcome.PROCESSED;
        } catch (Exception e) {
            log.error("SQS message {} ingest failed, leaving on queue for retry: {}", message.messageId(), e.getMessage());
            return Outcome.RETRY;
        }
    }

    private JsonNode readJsonObject(String text) throws Exception {
        JsonNode body = objectMapper.readTree(text);
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("body is not a JSON object");
        }
        return body;
    }

    private static void requireTelemetryFields(SensorIngestRequest request) {
        boolean missingDevice = request.getDeviceId() == null || request.getDeviceId().isBlank();
        boolean missingType = request.getSensorType() == null || request.getSensorType().isBlank();
        boolean badValue = request.getValue() == null || !Double.isFinite(request.getValue());
        if (missingDevice || missingType || badValue) {
            throw new IllegalArgumentException("deviceId, sensorType and a finite value are required");
        }
    }

    private void logPoison(Message message, String reason) {
        String raw = message.body();
        if (raw == null) {
            raw = "";
        }
        String preview = raw;
        if (raw.length() > 100) {
            preview = raw.substring(0, 100);
        }
        log.error("SQS message {} is malformed, dropping: {} | body={}", message.messageId(), reason, preview);
    }

    private void delete(Message message) {
        try {
            sqsClient.deleteMessage(DeleteMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .receiptHandle(message.receiptHandle())
                    .build());
        } catch (Exception e) {
            log.warn("SQS delete failed for {} (will be redelivered and de-duplicated): {}",
                    message.messageId(), e.getMessage());
        }
    }

    // ── PRODUCER ────────────────────────────────────────────────────────────

    /**
     * Sends one reading. Group = deviceId (per-device order). Deduplication id =
     * deviceId#timestamp, so SQS drops an identical resend within its 5-minute window.
     *
     * @return the SQS message id, or "SQS_SKIPPED" / "SQS_FAILED" (never throws)
     */
    public String enqueueEvent(SensorEvent event) {
        if (queueUrl == null || queueUrl.isBlank()) {
            return "SQS_SKIPPED";
        }
        try {
            String body = objectMapper.writeValueAsString(event);
            String deduplicationId = event.getDeviceId() + "#" + event.getTimestamp();
            SendMessageResponse response = sqsClient.sendMessage(SendMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .messageBody(body)
                    .messageGroupId(event.getDeviceId())
                    .messageDeduplicationId(deduplicationId)
                    .build());
            return response.messageId();
        } catch (Exception e) {
            log.error("SQS enqueue failed: {}", e.getMessage());
            return "SQS_FAILED";
        }
    }

    /**
     * Sends one alert. All alerts share group "ALERTS" (one ordered alert stream) and use the
     * alert id as deduplication id.
     *
     * @return the SQS message id, or "SQS_SKIPPED" / "SQS_FAILED" (never throws)
     */
    public String enqueueAlert(Alert alert) {
        if (queueUrl == null || queueUrl.isBlank()) {
            return "SQS_SKIPPED";
        }
        try {
            String body = objectMapper.writeValueAsString(alert);
            SendMessageResponse response = sqsClient.sendMessage(SendMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .messageBody(body)
                    .messageGroupId("ALERTS")
                    .messageDeduplicationId(alert.getAlertId())
                    .build());
            return response.messageId();
        } catch (Exception e) {
            log.error("SQS alert enqueue failed: {}", e.getMessage());
            return "SQS_FAILED";
        }
    }

    // ── HELPER ──────────────────────────────────────────────────────────────

    /**
     * Remembers the last {@code capacity} message ids, oldest dropped first.
     * Methods are synchronized because the scheduler thread and tests may call them.
     */
    static final class RecentMessageIds {
        private final int capacity;
        private final LinkedHashSet<String> ids = new LinkedHashSet<>();

        RecentMessageIds(int capacity) {
            this.capacity = capacity;
        }

        synchronized boolean contains(String messageId) {
            return ids.contains(messageId);
        }

        synchronized void add(String messageId) {
            ids.add(messageId);
            if (ids.size() > capacity) {
                String oldest = ids.iterator().next();
                ids.remove(oldest);
            }
        }
    }
}
