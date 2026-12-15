package com.mahindra.iot.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Builds a chronological event timeline for a machine by combining alert
 * records and acknowledgement records from DynamoDB.
 */
@Service
public class TimelineService {

    private static final String ACK_RECORD_TYPE = "ALERT_ACKNOWLEDGEMENT";

    private final DynamoDbClient dynamo;
    private final String table;

    private static final DateTimeFormatter TIME_FMT =
        DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);

    public TimelineService(
            DynamoDbClient dynamo,
            @Value("${aws.dynamodb.table:iot-sensor-events}") String table) {
        this.dynamo = dynamo;
        this.table = table;
    }

    public MachineTimeline buildTimeline(String machineId, int hours) {
        Instant from = Instant.now().minusSeconds(hours * 3600L);
        String fromStr = from.toString();

        // One Query on the partition key (deviceId) with a sort-key range (timestamp >= from)
        // reads only this machine's rows in the window. Acknowledgement audit rows use the
        // acknowledgement time as their timestamp, so they fall in the same range.
        List<Map<String, AttributeValue>> alerts = new ArrayList<>();
        List<Map<String, AttributeValue>> acks = new ArrayList<>();
        for (Map<String, AttributeValue> item : queryMachineWindow(machineId, fromStr)) {
            boolean isAckRecord = ACK_RECORD_TYPE.equals(strVal(item, "recordType"));
            boolean isAlertRow = item.containsKey("alertId") && !item.containsKey("recordType");
            if (isAckRecord) {
                acks.add(item);
            } else if (isAlertRow) {
                alerts.add(item);
            }
        }

        List<TimelineEvent> events = new ArrayList<>();

        for (Map<String, AttributeValue> item : alerts) {
            String severity = strVal(item, "status");
            String ts = strVal(item, "timestamp");
            String alertId = strVal(item, "alertId");
            String sensor = strVal(item, "sensorType");
            String value = attrAsString(item.get("value"));
            String unit = strVal(item, "unit");

            String type;
            String color;
            if ("CRITICAL".equals(severity)) {
                type = "SENSOR_CRITICAL";
                color = "red";
            } else if ("WARNING".equals(severity)) {
                type = "SENSOR_WARNING";
                color = "amber";
            } else {
                type = "SENSOR_NORMAL";
                color = "green";
            }

            String detail = sensor + " " + value
                + (unit.isEmpty() ? "" : " " + unit)
                + " - " + severity;

            events.add(new TimelineEvent(
                formatTime(ts), epochOf(ts), ts,
                type, detail, color, alertId
            ));

            String aiNote = strVal(item, "aiIncidentSummary");
            if (!aiNote.isEmpty()) {
                String aiAction = strVal(item, "aiRecommendedAction");
                events.add(new TimelineEvent(
                    formatTime(ts), epochOf(ts) + 1, ts,
                    "AI_ADVISORY",
                    "AI: " + truncate(aiNote, 120)
                        + (aiAction.isEmpty() ? "" : " | Action: " + truncate(aiAction, 60))
                        + " - AI ADVISORY | Not a control action",
                    "purple", alertId
                ));
            }
        }

        for (Map<String, AttributeValue> item : acks) {
            String ts = strVal(item, "acknowledgedAt");
            String operator = strVal(item, "acknowledgedBy");
            String note = strVal(item, "operatorNote");
            String origAlert = strVal(item, "originalAlertId");

            String detail = "Acknowledged by " + operator
                + (note.isEmpty() ? "" : ": " + truncate(note, 80));

            events.add(new TimelineEvent(
                formatTime(ts), epochOf(ts), ts,
                "ALERT_ACKNOWLEDGED",
                detail, "blue", origAlert
            ));
        }

        events.sort(Comparator.comparingLong(TimelineEvent::epoch));

        return new MachineTimeline(
            machineId, from.toString(),
            Instant.now().toString(),
            hours, events
        );
    }

    /**
     * All rows of one machine with timestamp >= from. A Query returns at most 1 MB per call,
     * so we keep asking with ExclusiveStartKey until LastEvaluatedKey is empty.
     */
    private List<Map<String, AttributeValue>> queryMachineWindow(String machineId, String fromStr) {
        List<Map<String, AttributeValue>> rows = new ArrayList<>();
        Map<String, AttributeValue> startKey = null;
        do {
            QueryRequest.Builder request = QueryRequest.builder()
                .tableName(table)
                .keyConditionExpression("deviceId = :mid AND #ts >= :from")
                .expressionAttributeNames(Map.of("#ts", "timestamp"))
                .expressionAttributeValues(Map.of(
                    ":mid", AttributeValue.fromS(machineId),
                    ":from", AttributeValue.fromS(fromStr)));
            if (startKey != null) {
                request.exclusiveStartKey(startKey);
            }
            QueryResponse page = dynamo.query(request.build());
            rows.addAll(page.items());
            startKey = page.lastEvaluatedKey();
        } while (startKey != null && !startKey.isEmpty());
        return rows;
    }

    private String strVal(Map<String, AttributeValue> item, String key) {
        return attrAsString(item.get(key));
    }

    private String attrAsString(AttributeValue value) {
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

    private String formatTime(String isoTs) {
        try {
            return TIME_FMT.format(Instant.parse(isoTs));
        } catch (Exception e) {
            return isoTs.length() > 15 ? isoTs.substring(11, 16) : isoTs;
        }
    }

    private long epochOf(String isoTs) {
        try {
            return Instant.parse(isoTs).getEpochSecond();
        } catch (Exception e) {
            return 0L;
        }
    }

    private String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    public record TimelineEvent(
        String displayTime,
        long epoch,
        String isoTimestamp,
        String type,
        String detail,
        String color,
        String relatedAlertId
    ) {}

    public record MachineTimeline(
        String machineId,
        String from,
        String to,
        int hours,
        List<TimelineEvent> events
    ) {}
}
