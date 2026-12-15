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

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
@Slf4j
public class SqsService {

    private final SqsClient sqsClient;
    private final ObjectMapper objectMapper;
    private final ObjectProvider<SensorEventService> sensorEventServiceProvider;

    private static final String ATTR_MESSAGE_GROUP_ID = "MessageGroupId";
    private static final int PROCESSED_ID_CAPACITY = 10_000;

    /** Bounded, insertion-ordered set of recently ingested SQS message ids. */
    private final Set<String> processedMessageIds = Collections.synchronizedSet(Collections.newSetFromMap(
            new LinkedHashMap<>(256, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > PROCESSED_ID_CAPACITY;
                }
            }));

    @Value("${aws.sqs.queue.url:}")
    private String queueUrl;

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
                    .waitTimeSeconds(5)
                    .visibilityTimeout(30)
                    .attributeNamesWithStrings(ATTR_MESSAGE_GROUP_ID)
                    .build();
            messages = sqsClient.receiveMessage(request).messages();
        } catch (Exception e) {
            log.warn("SQS poll error: {}", e.getMessage());
            return;
        }
        if (!messages.isEmpty()) {
            log.info("SQS poll: {} messages received", messages.size());
        }
        processBatch(messages);
    }

    void processBatch(List<Message> messages) {
        Set<String> blockedGroups = new HashSet<>();
        for (Message msg : messages) {
            String group = msg.attributesAsStrings().get(ATTR_MESSAGE_GROUP_ID);
            if (group != null && blockedGroups.contains(group)) {
                log.warn("Skipping SQS message {}: earlier message in group {} failed (FIFO order kept)",
                        msg.messageId(), group);
                continue;
            }
            Outcome outcome = processMessage(msg);
            if (outcome == Outcome.RETRY) {
                if (group != null) {
                    blockedGroups.add(group);
                }
                continue;
            }
            delete(msg);
        }
    }

    Outcome processMessage(Message message) {
        if (processedMessageIds.contains(message.messageId())) {
            log.info("SQS message {} already ingested by this instance - deleting duplicate", message.messageId());
            return Outcome.DUPLICATE;
        }

        JsonNode body;
        SensorIngestRequest request;
        try {
            body = objectMapper.readTree(message.body());
            if (body == null || !body.isObject()) {
                throw new IllegalArgumentException("body is not a JSON object");
            }
            if (body.hasNonNull("alertId")) {
                // Alerts published by enqueueAlert are not telemetry; re-ingesting one would
                // raise a new alert for the same reading and loop forever.
                log.debug("SQS message {} is an alert record, not telemetry - not ingested", message.messageId());
                return Outcome.IGNORED;
            }
            request = objectMapper.treeToValue(body, SensorIngestRequest.class);
            if (request.getDeviceId() == null || request.getDeviceId().isBlank()
                    || request.getSensorType() == null || request.getSensorType().isBlank()
                    || request.getValue() == null || !Double.isFinite(request.getValue())) {
                throw new IllegalArgumentException("deviceId, sensorType and a finite value are required");
            }
        } catch (Exception e) {
            String raw = message.body() == null ? "" : message.body();
            log.error("SQS message {} is malformed, dropping: {} | body={}", message.messageId(), e.getMessage(),
                    raw.substring(0, Math.min(100, raw.length())));
            return Outcome.POISON;
        }

        try {
            log.info("SQS message received: device={}, type={}, value={}",
                    request.getDeviceId(), request.getSensorType(), request.getValue());
            sensorEventServiceProvider.getObject().ingestEvent(request);
            rememberProcessed(message.messageId());
            return Outcome.PROCESSED;
        } catch (Exception e) {
            log.error("SQS message {} ingest failed, leaving on queue for retry: {}", message.messageId(), e.getMessage());
            return Outcome.RETRY;
        }
    }

    private void delete(Message msg) {
        try {
            sqsClient.deleteMessage(DeleteMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .receiptHandle(msg.receiptHandle())
                    .build());
        } catch (Exception e) {
            log.warn("SQS delete failed for {} (will be redelivered and de-duplicated): {}", msg.messageId(), e.getMessage());
        }
    }

    private void rememberProcessed(String messageId) {
        processedMessageIds.add(messageId);
    }

    enum Outcome { PROCESSED, DUPLICATE, IGNORED, POISON, RETRY }

    public String enqueueEvent(SensorEvent event) {
        if (queueUrl == null || queueUrl.isBlank()) return "SQS_SKIPPED";
        try {
            String body = objectMapper.writeValueAsString(event);
            SendMessageResponse response = sqsClient.sendMessage(SendMessageRequest.builder()
                    .queueUrl(queueUrl)
                    .messageBody(body)
                    .messageGroupId(event.getDeviceId())
                    .messageDeduplicationId(event.getDeviceId() + "#" + event.getTimestamp())
                    .build());
            return response.messageId();
        } catch (Exception e) {
            log.error("SQS enqueue failed: {}", e.getMessage());
            return "SQS_FAILED";
        }
    }

    public String enqueueAlert(Alert alert) {
        if (queueUrl == null || queueUrl.isBlank()) return "SQS_SKIPPED";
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
}
