package com.mahindra.iot.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ShiftHandoverService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DynamoDbClient dynamo;
    private final S3Client s3;
    private final AlertAcknowledgementService ackService;
    private final String table;
    private final String bucket;

    public ShiftHandoverService(
            DynamoDbClient dynamo,
            S3Client s3,
            AlertAcknowledgementService ackService,
            @Value("${aws.dynamodb.table:iot-sensor-events}") String table,
            @Value("${aws.s3.bucket:iot-alert-engine-mahindra}") String bucket) {
        this.dynamo = dynamo;
        this.s3 = s3;
        this.ackService = ackService;
        this.table = table;
        this.bucket = bucket;
    }

    /**
     * Generate a shift summary for the last N hours.
     */
    public HandoverSummary generateSummary(int shiftHours) {
        Instant shiftStart = Instant.now().minusSeconds(shiftHours * 3600L);
        String shiftStartStr = shiftStart.toString();

        List<Map<String, AttributeValue>> alerts = scanAlertsSince(shiftStartStr);

        long critical = 0;
        long acknowledged = 0;
        for (Map<String, AttributeValue> alert : alerts) {
            if ("CRITICAL".equals(strVal(alert, "status"))) {
                critical++;
            }
            if (isAcknowledged(alert)) {
                acknowledged++;
            }
        }
        long open = alerts.size() - acknowledged;
        List<String> topMachines = topAffectedMachines(alerts);

        return new HandoverSummary(
            shiftStartStr,
            Instant.now().toString(),
            shiftHours,
            alerts.size(),
            critical,
            acknowledged,
            open,
            topMachines,
            buildHandoverNote(alerts.size(), critical, open, topMachines)
        );
    }

    /** "COMP-01 (3 alerts)" for the three machines with the most alerts; ties keep first-seen order. */
    private List<String> topAffectedMachines(List<Map<String, AttributeValue>> alerts) {
        Map<String, Long> alertsPerMachine = new LinkedHashMap<>();
        for (Map<String, AttributeValue> alert : alerts) {
            alertsPerMachine.merge(strVal(alert, "deviceId"), 1L, Long::sum);
        }

        List<Map.Entry<String, Long>> sorted = new ArrayList<>(alertsPerMachine.entrySet());
        // List.sort is stable, so machines with the same count stay in first-seen order.
        sorted.sort((left, right) -> Long.compare(right.getValue(), left.getValue()));

        List<String> top = new ArrayList<>();
        for (Map.Entry<String, Long> entry : sorted) {
            if (top.size() == 3) {
                break;
            }
            top.add(entry.getKey() + " (" + entry.getValue() + " alerts)");
        }
        return top;
    }

    /**
     * Template text for the handover card (no model call). It carries the advisory labels so the
     * dashboard shows it is not a control action.
     */
    private Map<String, Object> buildHandoverNote(int totalAlerts, long critical, long open, List<String> topMachines) {
        String topAffected = "none";
        if (!topMachines.isEmpty()) {
            topAffected = String.join(", ", topMachines);
        }
        String text = "Shift summary: " + totalAlerts
            + " alerts total, " + critical + " CRITICAL, "
            + open + " unacknowledged. Top affected: "
            + topAffected
            + ". Rule engine operating normally. Verify all open alerts before handover.";

        Map<String, Object> note = new LinkedHashMap<>();
        note.put("banner", "[AI ADVISORY | Not a control action | Rule engine has final authority]");
        note.put("label", "AI ADVISORY");
        note.put("notice", "Not a control action");
        note.put("authority", "Rule engine has final authority");
        note.put("confidence", totalAlerts > 5 ? "HIGH" : "MEDIUM");
        note.put("analysis", text);
        note.put("summary", text);
        note.put("riskScore", critical > 0 ? "ELEVATED" : "NORMAL");
        note.put("validFor", "30 minutes");
        return note;
    }

    /**
     * Alert rows (not acknowledgement audit rows) written since {@code since}. A filtered scan
     * returns at most 1 MB per call before filtering, so we follow LastEvaluatedKey to the end.
     */
    private List<Map<String, AttributeValue>> scanAlertsSince(String since) {
        List<Map<String, AttributeValue>> alerts = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            ScanRequest.Builder request = ScanRequest.builder()
                .tableName(table)
                .filterExpression(
                    "#ts >= :start AND attribute_exists(alertId) AND attribute_not_exists(recordType)")
                .expressionAttributeNames(Map.of("#ts", "timestamp"))
                .expressionAttributeValues(Map.of(":start", AttributeValue.fromS(since)));
            if (startKey != null) {
                request.exclusiveStartKey(startKey);
            }
            ScanResponse page = dynamo.scan(request.build());
            alerts.addAll(page.items());
            startKey = page.lastEvaluatedKey();
        } while (startKey != null && !startKey.isEmpty());
        return alerts;
    }

    /**
     * The alert row carries ackStatus once acknowledged, so most checks need no extra read.
     * Older acknowledgements exist only as audit rows, which the ack service still looks up.
     */
    private boolean isAcknowledged(Map<String, AttributeValue> alert) {
        if (!strVal(alert, "ackStatus").isBlank()) {
            return true;
        }
        String alertId = strVal(alert, "alertId");
        return !alertId.isBlank() && ackService.isAcknowledged(alertId);
    }

    /**
     * Save an operator handover note to S3.
     */
    public void saveNote(String operatorId, String note) {
        String date = LocalDate.now(ZoneOffset.UTC).toString();
        String epoch = String.valueOf(Instant.now().getEpochSecond());
        // The random suffix keeps two notes saved in the same second from overwriting each other.
        String key = "handover/" + date + "/note_" + epoch + "_" + UUID.randomUUID().toString().substring(0, 8) + ".json";

        // Built with Jackson so quotes, backslashes and line breaks in the note are escaped
        // correctly and the stored file is always valid JSON.
        Map<String, String> body = new LinkedHashMap<>();
        body.put("operatorId", operatorId);
        body.put("note", note);
        body.put("timestamp", Instant.now().toString());
        body.put("type", "HANDOVER_NOTE");
        String payload;
        try {
            payload = JSON.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialise handover note", e);
        }

        s3.putObject(
            PutObjectRequest.builder()
                .bucket(bucket)
                .key(key)
                .contentType("application/json")
                .build(),
            RequestBody.fromString(payload));
    }

    /**
     * List handover notes for a given date from S3.
     */
    public List<String> getNotes(String date) {
        List<String> notes = new ArrayList<>();
        try {
            var listing = s3.listObjectsV2(ListObjectsV2Request.builder()
                .bucket(bucket)
                .prefix("handover/" + date + "/")
                .build());

            for (var obj : listing.contents()) {
                try {
                    String content = new String(s3.getObject(
                        GetObjectRequest.builder()
                            .bucket(bucket).key(obj.key()).build(),
                        ResponseTransformer.toBytes()
                    ).asByteArray());
                    notes.add(content);
                } catch (Exception ignored) {
                    // Skip unreadable note objects.
                }
            }
        } catch (Exception e) {
            notes.add("{\"error\":\"Could not load notes for " + date + "\"}");
        }
        return notes;
    }

    private String strVal(Map<String, AttributeValue> item, String key) {
        AttributeValue value = item.get(key);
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

    public record HandoverSummary(
        String shiftStart,
        String shiftEnd,
        int shiftHours,
        long totalAlerts,
        long criticalAlerts,
        long acknowledgedAlerts,
        long openAlerts,
        List<String> topMachineIssues,
        Map<String, Object> aiHandoverNote
    ) {}
}
