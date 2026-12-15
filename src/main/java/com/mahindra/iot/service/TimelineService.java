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

        // One Query on the partition key (deviceId) with a sort-key range (timestamp >= from)
        // reads only this machine's rows in the window. Acknowledgement audit rows use the
        // acknowledgement time as their timestamp, so they fall in the same range.
        List<TimelineEvent> events = new ArrayList<>();
        List<TimelineEvent> acknowledgementEvents = new ArrayList<>();
        for (Map<String, AttributeValue> item : queryMachineWindow(machineId, from.toString())) {
            boolean isAckRecord = ACK_RECORD_TYPE.equals(strVal(item, "recordType"));
            boolean isAlertRow = item.containsKey("alertId") && !item.containsKey("recordType");
            if (isAckRecord) {
                acknowledgementEvents.add(toAcknowledgementEvent(item));
            } else if (isAlertRow) {
                events.addAll(toAlertEvents(item));
            }
            // Plain readings without an alert are not shown on the timeline.
        }

        // Alerts first, then acknowledgements, then a stable sort by time: when an alert and its
        // acknowledgement fall in the same second, the alert stays first.
        events.addAll(acknowledgementEvents);
        events.sort(Comparator.comparingLong(TimelineEvent::epoch));

        return new MachineTimeline(machineId, from.toString(), Instant.now().toString(), hours, events);
    }

    /** One alert row becomes a sensor event, plus an advisory event when the row has an advisory note. */
    private List<TimelineEvent> toAlertEvents(Map<String, AttributeValue> item) {
        String severity = strVal(item, "status");
        String timestamp = strVal(item, "timestamp");
        String alertId = strVal(item, "alertId");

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

        String detail = strVal(item, "sensorType") + " " + attrAsString(item.get("value"));
        String unit = strVal(item, "unit");
        if (!unit.isEmpty()) {
            detail = detail + " " + unit;
        }
        detail = detail + " - " + severity;

        List<TimelineEvent> result = new ArrayList<>();
        result.add(new TimelineEvent(formatTime(timestamp), epochOf(timestamp), timestamp,
            type, detail, color, alertId));

        String advisoryNote = strVal(item, "aiIncidentSummary");
        if (!advisoryNote.isEmpty()) {
            String advisoryDetail = "AI: " + truncate(advisoryNote, 120);
            String recommendedAction = strVal(item, "aiRecommendedAction");
            if (!recommendedAction.isEmpty()) {
                advisoryDetail = advisoryDetail + " | Action: " + truncate(recommendedAction, 60);
            }
            advisoryDetail = advisoryDetail + " - AI ADVISORY | Not a control action";
            // epoch + 1 so the advisory always sorts right after the alert it explains.
            result.add(new TimelineEvent(formatTime(timestamp), epochOf(timestamp) + 1, timestamp,
                "AI_ADVISORY", advisoryDetail, "purple", alertId));
        }
        return result;
    }

    /** One acknowledgement audit row becomes an "acknowledged by" event linked to the original alert. */
    private TimelineEvent toAcknowledgementEvent(Map<String, AttributeValue> item) {
        String acknowledgedAt = strVal(item, "acknowledgedAt");
        String detail = "Acknowledged by " + strVal(item, "acknowledgedBy");
        String note = strVal(item, "operatorNote");
        if (!note.isEmpty()) {
            detail = detail + ": " + truncate(note, 80);
        }
        return new TimelineEvent(formatTime(acknowledgedAt), epochOf(acknowledgedAt), acknowledgedAt,
            "ALERT_ACKNOWLEDGED", detail, "blue", strVal(item, "originalAlertId"));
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
