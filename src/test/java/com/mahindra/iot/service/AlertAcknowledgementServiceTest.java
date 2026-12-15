package com.mahindra.iot.service;

import com.mahindra.iot.service.AlertAcknowledgementService.AckResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AlertAcknowledgementServiceTest {

    @Mock DynamoDbClient dynamo;
    @Mock SnsClient sns;

    private AlertAcknowledgementService service;

    @BeforeEach
    void setUp() {
        service = new AlertAcknowledgementService(dynamo, sns, "iot-sensor-events", "arn:aws:sns:ap-south-1:000000000000:alerts");
    }

    private static Map<String, AttributeValue> alertRow() {
        Map<String, AttributeValue> row = new HashMap<>();
        row.put("deviceId", AttributeValue.fromS("COMP-01"));
        row.put("timestamp", AttributeValue.fromS("2026-12-01T10:00:00Z"));
        row.put("alertId", AttributeValue.fromS("alert-1"));
        row.put("sensorType", AttributeValue.fromS("VIBRATION"));
        row.put("status", AttributeValue.fromS("CRITICAL"));
        return row;
    }

    private static ScanResponse emptyPageWithMore() {
        return ScanResponse.builder()
                .items(List.of())
                .lastEvaluatedKey(Map.of("deviceId", AttributeValue.fromS("X"), "timestamp", AttributeValue.fromS("T")))
                .build();
    }

    @Test
    void findsTheAlertOnALaterScanPage() {
        // DynamoDB applies Limit/1 MB before the filter, so the first pages can be empty.
        when(dynamo.scan(any(ScanRequest.class)))
                .thenReturn(emptyPageWithMore())
                .thenReturn(ScanResponse.builder().items(List.of(alertRow())).build());

        AckResult result = service.acknowledge("alert-1", "op-7", "checked");

        assertThat(result.status()).isEqualTo("ACKNOWLEDGED");
        assertThat(result.acknowledgedBy()).isEqualTo("op-7");
        ArgumentCaptor<ScanRequest> scans = ArgumentCaptor.forClass(ScanRequest.class);
        verify(dynamo, org.mockito.Mockito.times(2)).scan(scans.capture());
        assertThat(scans.getAllValues().get(0).limit()).isNull();
        assertThat(scans.getAllValues().get(1).exclusiveStartKey()).containsKey("deviceId");
    }

    @Test
    void acknowledgeIsAConditionalUpdateOnTheAlertRowPlusAnAuditRecord() {
        when(dynamo.scan(any(ScanRequest.class))).thenReturn(ScanResponse.builder().items(List.of(alertRow())).build());

        service.acknowledge("alert-1", "op-7", "checked");

        ArgumentCaptor<UpdateItemRequest> update = ArgumentCaptor.forClass(UpdateItemRequest.class);
        verify(dynamo).updateItem(update.capture());
        assertThat(update.getValue().conditionExpression()).isEqualTo("attribute_not_exists(ackStatus)");
        assertThat(update.getValue().key()).containsOnlyKeys("deviceId", "timestamp");
        ArgumentCaptor<PutItemRequest> put = ArgumentCaptor.forClass(PutItemRequest.class);
        verify(dynamo).putItem(put.capture());
        assertThat(put.getValue().item().get("recordType").s()).isEqualTo("ALERT_ACKNOWLEDGEMENT");
        assertThat(put.getValue().item().get("originalAlertId").s()).isEqualTo("alert-1");
    }

    @Test
    void secondAcknowledgeReturnsTheFirstOneAndWritesNothing() {
        Map<String, AttributeValue> acked = alertRow();
        acked.put("ackStatus", AttributeValue.fromS("ACKNOWLEDGED"));
        acked.put("acknowledgedBy", AttributeValue.fromS("op-1"));
        acked.put("acknowledgedAt", AttributeValue.fromS("2026-12-01T10:01:00Z"));
        when(dynamo.scan(any(ScanRequest.class))).thenReturn(ScanResponse.builder().items(List.of(acked)).build());

        AckResult result = service.acknowledge("alert-1", "op-2", "me too");

        assertThat(result.acknowledgedBy()).isEqualTo("op-1");
        assertThat(result.acknowledgedAt()).isEqualTo("2026-12-01T10:01:00Z");
        verify(dynamo, never()).updateItem(any(UpdateItemRequest.class));
        verify(dynamo, never()).putItem(any(PutItemRequest.class));
    }

    @Test
    void losingTheRaceReturnsTheWinnersAcknowledgement() {
        when(dynamo.scan(any(ScanRequest.class))).thenReturn(ScanResponse.builder().items(List.of(alertRow())).build());
        when(dynamo.updateItem(any(UpdateItemRequest.class)))
                .thenThrow(ConditionalCheckFailedException.builder().message("already acked").build());
        Map<String, AttributeValue> winner = alertRow();
        winner.put("ackStatus", AttributeValue.fromS("ACKNOWLEDGED"));
        winner.put("acknowledgedBy", AttributeValue.fromS("op-fast"));
        when(dynamo.getItem(any(GetItemRequest.class))).thenReturn(GetItemResponse.builder().item(winner).build());

        AckResult result = service.acknowledge("alert-1", "op-slow", "");

        assertThat(result.acknowledgedBy()).isEqualTo("op-fast");
        verify(dynamo, never()).putItem(any(PutItemRequest.class));
    }

    @Test
    void unknownAlertIsNotFound() {
        when(dynamo.scan(any(ScanRequest.class))).thenReturn(ScanResponse.builder().items(List.of()).build());

        assertThatThrownBy(() -> service.acknowledge("missing", "op", ""))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void isAcknowledgedSearchesAllPages() {
        when(dynamo.scan(any(ScanRequest.class)))
                .thenReturn(emptyPageWithMore())
                .thenReturn(emptyPageWithMore())
                .thenReturn(ScanResponse.builder().items(List.of(Map.of("originalAlertId", AttributeValue.fromS("alert-1")))).build());

        assertThat(service.isAcknowledged("alert-1")).isTrue();
    }
}
