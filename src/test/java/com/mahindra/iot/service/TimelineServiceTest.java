package com.mahindra.iot.service;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TimelineServiceTest {

    @Test
    void readsEveryQueryPageAndSortsAlertsAndAcknowledgements() {
        DynamoDbClient dynamo = mock(DynamoDbClient.class);
        String alertTime = Instant.now().minusSeconds(600).toString();
        String ackTime = Instant.now().minusSeconds(300).toString();

        Map<String, AttributeValue> normalReading = Map.of(
                "deviceId", AttributeValue.fromS("COMP-01"),
                "timestamp", AttributeValue.fromS(alertTime),
                "status", AttributeValue.fromS("NORMAL"));
        Map<String, AttributeValue> alertRow = Map.of(
                "deviceId", AttributeValue.fromS("COMP-01"),
                "timestamp", AttributeValue.fromS(alertTime),
                "alertId", AttributeValue.fromS("alert-1"),
                "status", AttributeValue.fromS("CRITICAL"),
                "sensorType", AttributeValue.fromS("VIBRATION"),
                "value", AttributeValue.fromN("12.5"));
        Map<String, AttributeValue> ackRow = Map.of(
                "deviceId", AttributeValue.fromS("COMP-01"),
                "timestamp", AttributeValue.fromS(ackTime),
                "recordType", AttributeValue.fromS("ALERT_ACKNOWLEDGEMENT"),
                "alertId", AttributeValue.fromS("ack#alert-1"),
                "originalAlertId", AttributeValue.fromS("alert-1"),
                "acknowledgedBy", AttributeValue.fromS("op-7"),
                "acknowledgedAt", AttributeValue.fromS(ackTime));

        Map<String, AttributeValue> page1End = Map.of("deviceId", AttributeValue.fromS("COMP-01"),
                "timestamp", AttributeValue.fromS(alertTime));
        when(dynamo.query(any(QueryRequest.class))).thenAnswer(call -> {
            QueryRequest request = call.getArgument(0);
            assertThat(request.keyConditionExpression()).isEqualTo("deviceId = :mid AND #ts >= :from");
            if (!request.hasExclusiveStartKey()) {
                return QueryResponse.builder().items(List.of(normalReading, alertRow)).lastEvaluatedKey(page1End).build();
            }
            return QueryResponse.builder().items(List.of(ackRow)).build();
        });

        TimelineService.MachineTimeline timeline = new TimelineService(dynamo, "iot-sensor-events")
                .buildTimeline("COMP-01", 24);

        assertThat(timeline.events()).extracting(TimelineService.TimelineEvent::type)
                .containsExactly("SENSOR_CRITICAL", "ALERT_ACKNOWLEDGED");
        assertThat(timeline.events().get(1).detail()).contains("op-7");
    }

    @Test
    void buildsReadableDetailsAndKeepsAdvisoryRightAfterItsAlert() {
        DynamoDbClient dynamo = mock(DynamoDbClient.class);
        String sameSecond = Instant.now().minusSeconds(120).toString();

        Map<String, AttributeValue> warningRow = Map.of(
                "deviceId", AttributeValue.fromS("COMP-01"),
                "timestamp", AttributeValue.fromS(sameSecond),
                "alertId", AttributeValue.fromS("alert-2"),
                "status", AttributeValue.fromS("WARNING"),
                "sensorType", AttributeValue.fromS("TEMPERATURE"),
                "value", AttributeValue.fromN("71"),
                "unit", AttributeValue.fromS("C"),
                "aiIncidentSummary", AttributeValue.fromS("Bearing heat rising"),
                "aiRecommendedAction", AttributeValue.fromS("Check lubrication"));
        // Acknowledged in the same second as the alert, and listed first by the query.
        Map<String, AttributeValue> ackRow = Map.of(
                "deviceId", AttributeValue.fromS("COMP-01"),
                "timestamp", AttributeValue.fromS(sameSecond),
                "recordType", AttributeValue.fromS("ALERT_ACKNOWLEDGEMENT"),
                "originalAlertId", AttributeValue.fromS("alert-2"),
                "acknowledgedBy", AttributeValue.fromS("op-9"),
                "acknowledgedAt", AttributeValue.fromS(sameSecond),
                "operatorNote", AttributeValue.fromS("on site"));
        when(dynamo.query(any(QueryRequest.class)))
                .thenReturn(QueryResponse.builder().items(List.of(ackRow, warningRow)).build());

        List<TimelineService.TimelineEvent> events = new TimelineService(dynamo, "iot-sensor-events")
                .buildTimeline("COMP-01", 1).events();

        assertThat(events).extracting(TimelineService.TimelineEvent::type)
                .containsExactly("SENSOR_WARNING", "ALERT_ACKNOWLEDGED", "AI_ADVISORY");
        assertThat(events.get(0).detail()).isEqualTo("TEMPERATURE 71 C - WARNING");
        assertThat(events.get(0).color()).isEqualTo("amber");
        assertThat(events.get(1).detail()).isEqualTo("Acknowledged by op-9: on site");
        assertThat(events.get(1).relatedAlertId()).isEqualTo("alert-2");
        assertThat(events.get(2).detail()).isEqualTo(
                "AI: Bearing heat rising | Action: Check lubrication - AI ADVISORY | Not a control action");
    }
}
