package com.mahindra.iot.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishRequest;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

/**
 * Operator workflow on alerts: acknowledge, check status, list unacknowledged CRITICAL alerts,
 * escalate by SNS. Uses the low-level DynamoDB client on table {@code iot-sensor-events}.
 *
 * <p>Two things are written on acknowledge:
 * <ol>
 *   <li>the alert row itself gets {@code ackStatus/acknowledgedBy/acknowledgedAt} through a
 *   <b>conditional update</b> ({@code attribute_not_exists(ackStatus)}). DynamoDB checks the
 *   condition and writes in one atomic step, so if two operators press "acknowledge" at the same
 *   time exactly one wins; the other gets the winner's details back (no duplicate).</li>
 *   <li>a separate audit row ({@code recordType = ALERT_ACKNOWLEDGEMENT}, 90-day TTL).</li>
 * </ol>
 *
 * <p>Scans: DynamoDB applies {@code Limit} BEFORE the filter expression and returns at most 1 MB
 * per call, so every scan here follows {@code LastEvaluatedKey} page by page. (A scan with
 * {@code limit(1)} plus a filter only looks at ONE item of the table and misses almost always.)
 */
@Service
public class AlertAcknowledgementService {

    static final String ACK_RECORD_TYPE = "ALERT_ACKNOWLEDGEMENT";
    static final String ACKNOWLEDGED = "ACKNOWLEDGED";
    private static final long ACK_RECORD_TTL_SECONDS = 90L * 24 * 3600;

    private final DynamoDbClient dynamo;
    private final SnsClient sns;
    private final String table;
    private final String snsTopicArn;

    public AlertAcknowledgementService(
            DynamoDbClient dynamo,
            SnsClient sns,
            @Value("${aws.dynamodb.table:iot-sensor-events}") String table,
            @Value("${aws.sns.topic.arn}") String snsTopicArn) {
        this.dynamo = dynamo;
        this.sns = sns;
        this.table = table;
        this.snsTopicArn = snsTopicArn;
    }

    // ── ACKNOWLEDGE ─────────────────────────────────────────────────────────

    /**
     * Acknowledges an alert. Idempotent: acknowledging an already acknowledged alert returns the
     * first acknowledgement and writes nothing new.
     *
     * @throws NoSuchElementException if no alert with this id exists (controller -> 404)
     */
    public AckResult acknowledge(String alertId, String operatorId, String note) {
        Map<String, AttributeValue> alertRow = findAlertEvent(alertId)
            .orElseThrow(() -> new NoSuchElementException("Alert not found: " + alertId));

        // Duplicate request (double click, client retry): return what is already stored.
        if (alertRow.containsKey("ackStatus")) {
            return ackResultFromRow(alertId, alertRow);
        }

        String safeOperatorId = operatorId;
        if (safeOperatorId == null || safeOperatorId.isBlank()) {
            safeOperatorId = "UNKNOWN";
        }
        String safeNote = note;
        if (safeNote == null) {
            safeNote = "";
        }
        String ackedAt = Instant.now().toString();
        Map<String, AttributeValue> alertKey = keyOf(alertRow);

        try {
            markAlertRowAcknowledged(alertKey, safeOperatorId, ackedAt, safeNote);
        } catch (ConditionalCheckFailedException lostRace) {
            // Another operator acknowledged between our read and our write. Their ack stands.
            Map<String, AttributeValue> current = dynamo.getItem(GetItemRequest.builder()
                    .tableName(table)
                    .key(alertKey)
                    .consistentRead(true)
                    .build()).item();
            return ackResultFromRow(alertId, current);
        }

        writeAuditRecord(alertId, alertRow, safeOperatorId, ackedAt, safeNote);
        return new AckResult(alertId, ACKNOWLEDGED, safeOperatorId, ackedAt, safeNote);
    }

    private void markAlertRowAcknowledged(Map<String, AttributeValue> alertKey, String operatorId,
                                          String ackedAt, String note) {
        dynamo.updateItem(UpdateItemRequest.builder()
                .tableName(table)
                .key(alertKey)
                .updateExpression("SET ackStatus = :ack, acknowledgedBy = :by, acknowledgedAt = :at, operatorNote = :note")
                // The condition is what makes this safe under concurrency: only the first writer passes.
                .conditionExpression("attribute_not_exists(ackStatus)")
                .expressionAttributeValues(Map.of(
                        ":ack", AttributeValue.fromS(ACKNOWLEDGED),
                        ":by", AttributeValue.fromS(operatorId),
                        ":at", AttributeValue.fromS(ackedAt),
                        ":note", AttributeValue.fromS(note)))
                .build());
    }

    /** Separate audit row in the same table (same deviceId/timestamp key shape), kept 90 days. */
    private void writeAuditRecord(String alertId, Map<String, AttributeValue> alertRow,
                                  String operatorId, String ackedAt, String note) {
        long ttlEpoch = Instant.now().plusSeconds(ACK_RECORD_TTL_SECONDS).getEpochSecond();

        Map<String, AttributeValue> item = new HashMap<>();
        item.put("deviceId", AttributeValue.fromS(strVal(alertRow, "deviceId")));
        item.put("timestamp", AttributeValue.fromS(ackedAt));
        item.put("recordType", AttributeValue.fromS(ACK_RECORD_TYPE));
        item.put("alertId", AttributeValue.fromS("ack#" + alertId));
        item.put("originalAlertId", AttributeValue.fromS(alertId));
        item.put("ackStatus", AttributeValue.fromS(ACKNOWLEDGED));
        item.put("acknowledgedBy", AttributeValue.fromS(operatorId));
        item.put("acknowledgedAt", AttributeValue.fromS(ackedAt));
        item.put("operatorNote", AttributeValue.fromS(note));
        item.put("sensorType", AttributeValue.fromS(strVal(alertRow, "sensorType")));
        item.put("ttl", AttributeValue.fromN(String.valueOf(ttlEpoch)));

        dynamo.putItem(PutItemRequest.builder()
            .tableName(table)
            .item(item)
            .build());
    }

    private AckResult ackResultFromRow(String alertId, Map<String, AttributeValue> row) {
        return new AckResult(
                alertId,
                ACKNOWLEDGED,
                strVal(row, "acknowledgedBy"),
                strVal(row, "acknowledgedAt"),
                strVal(row, "operatorNote"));
    }

    // ── ESCALATE ────────────────────────────────────────────────────────────

    /**
     * Escalate an unacknowledged CRITICAL alert via SNS.
     * Meant to be called when an alert has not been acknowledged within 5 minutes.
     * Rule engine retains final authority; this is operator notification only.
     */
    public void escalate(String alertId, String machineId,
                         String sensorType, String value) {
        String subject = "ESCALATION - Unacknowledged CRITICAL Alert: "
                         + machineId + "/" + sensorType;
        String message = String.format(
            """
            ARGUS ESCALATION NOTICE
            -----------------------------
            Alert ID   : %s
            Machine    : %s
            Sensor     : %s
            Value      : %s
            Status     : CRITICAL - not acknowledged within 5 minutes
            Action     : Operator acknowledgement required immediately
            -----------------------------
            AI ADVISORY | Not a control action | Rule engine has final authority
            """,
            alertId, machineId, sensorType, value);

        sns.publish(PublishRequest.builder()
            .topicArn(snsTopicArn)
            .subject(subject)
            .message(message)
            .build());
    }

    // ── QUERIES ─────────────────────────────────────────────────────────────

    /** True if the alert row is marked acknowledged or an acknowledgement audit row exists. */
    public boolean isAcknowledged(String alertId) {
        if (alertId == null || alertId.isBlank()) {
            return false;
        }
        Optional<Map<String, AttributeValue>> ackRecord = scanForFirst(ScanRequest.builder()
            .tableName(table)
            .filterExpression("recordType = :type AND originalAlertId = :alertId")
            .expressionAttributeValues(Map.of(
                ":type", AttributeValue.fromS(ACK_RECORD_TYPE),
                ":alertId", AttributeValue.fromS(alertId)))
            .build());
        return ackRecord.isPresent();
    }

    /**
     * All CRITICAL alerts that nobody acknowledged yet, oldest first.
     * Full table scan with a filter: fine at demo volume, a GSI on status would be the next step.
     */
    public List<UnacknowledgedAlert> getUnacknowledged() {
        List<Map<String, AttributeValue>> criticalAlerts = scanAll(ScanRequest.builder()
            .tableName(table)
            .filterExpression(
                "attribute_exists(alertId) AND attribute_not_exists(recordType) "
                    + "AND attribute_not_exists(ackStatus) AND #status = :sev")
            .expressionAttributeNames(Map.of("#status", "status"))
            .expressionAttributeValues(Map.of(
                ":sev", AttributeValue.fromS("CRITICAL")))
            .build());

        long nowEpoch = Instant.now().getEpochSecond();
        List<UnacknowledgedAlert> result = new ArrayList<>();
        for (Map<String, AttributeValue> item : criticalAlerts) {
            String alertId = strVal(item, "alertId");
            // Older acknowledgements only exist as audit rows, so still check those.
            if (alertId.isEmpty() || isAcknowledged(alertId)) {
                continue;
            }

            String timestamp = strVal(item, "timestamp");
            long ageMinutes = 0;
            if (!timestamp.isEmpty()) {
                ageMinutes = (nowEpoch - Instant.parse(timestamp).getEpochSecond()) / 60;
            }

            result.add(new UnacknowledgedAlert(
                alertId,
                strVal(item, "deviceId"),
                strVal(item, "sensorType"),
                attrAsString(item.get("value")),
                ageMinutes
            ));
        }

        result.sort(Comparator.comparingLong(UnacknowledgedAlert::ageMinutes).reversed());
        return result;
    }

    private Optional<Map<String, AttributeValue>> findAlertEvent(String alertId) {
        if (alertId == null || alertId.isBlank()) {
            return Optional.empty();
        }
        return scanForFirst(ScanRequest.builder()
            .tableName(table)
            .filterExpression(
                "attribute_exists(alertId) AND attribute_not_exists(recordType) AND alertId = :alertId")
            .expressionAttributeValues(Map.of(
                ":alertId", AttributeValue.fromS(alertId)))
            .build());
    }

    // ── SCAN HELPERS ────────────────────────────────────────────────────────

    /** Reads page after page until the first matching item is found or the table ends. */
    private Optional<Map<String, AttributeValue>> scanForFirst(ScanRequest firstPageRequest) {
        ScanRequest request = firstPageRequest;
        while (true) {
            ScanResponse page = dynamo.scan(request);
            if (!page.items().isEmpty()) {
                return Optional.of(page.items().get(0));
            }
            if (!page.hasLastEvaluatedKey() || page.lastEvaluatedKey().isEmpty()) {
                return Optional.empty();
            }
            request = request.toBuilder().exclusiveStartKey(page.lastEvaluatedKey()).build();
        }
    }

    /** Reads every page of a scan and returns all matching items. */
    private List<Map<String, AttributeValue>> scanAll(ScanRequest firstPageRequest) {
        List<Map<String, AttributeValue>> items = new ArrayList<>();
        ScanRequest request = firstPageRequest;
        while (true) {
            ScanResponse page = dynamo.scan(request);
            items.addAll(page.items());
            if (!page.hasLastEvaluatedKey() || page.lastEvaluatedKey().isEmpty()) {
                return items;
            }
            request = request.toBuilder().exclusiveStartKey(page.lastEvaluatedKey()).build();
        }
    }

    private static Map<String, AttributeValue> keyOf(Map<String, AttributeValue> row) {
        return Map.of(
                "deviceId", row.get("deviceId"),
                "timestamp", row.get("timestamp"));
    }

    private static String strVal(Map<String, AttributeValue> item, String key) {
        if (item == null) {
            return "";
        }
        return attrAsString(item.get(key));
    }

    private static String attrAsString(AttributeValue value) {
        if (value == null) {
            return "";
        }
        if (value.s() != null) {
            return value.s();
        }
        if (value.n() != null) {
            return value.n();
        }
        return "";
    }

    public record AckResult(
        String alertId,
        String status,
        String acknowledgedBy,
        String acknowledgedAt,
        String note
    ) {}

    public record UnacknowledgedAlert(
        String alertId,
        String machineId,
        String sensorType,
        String value,
        long ageMinutes
    ) {}
}
