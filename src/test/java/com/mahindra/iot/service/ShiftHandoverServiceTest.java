package com.mahindra.iot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.ScanResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ShiftHandoverServiceTest {

    private final DynamoDbClient dynamo = mock(DynamoDbClient.class);
    private final S3Client s3 = mock(S3Client.class);
    private final AlertAcknowledgementService ackService = mock(AlertAcknowledgementService.class);
    private final ShiftHandoverService service =
            new ShiftHandoverService(dynamo, s3, ackService, "iot-sensor-events", "test-bucket");

    private static Map<String, AttributeValue> alert(String id, String status, String ackStatus) {
        if (ackStatus == null) {
            return Map.of("alertId", AttributeValue.fromS(id), "status", AttributeValue.fromS(status),
                    "deviceId", AttributeValue.fromS("COMP-01"));
        }
        return Map.of("alertId", AttributeValue.fromS(id), "status", AttributeValue.fromS(status),
                "deviceId", AttributeValue.fromS("COMP-01"), "ackStatus", AttributeValue.fromS(ackStatus));
    }

    @Test
    void summaryCountsAlertsFromEveryScanPage() {
        Map<String, AttributeValue> lastKey = Map.of("deviceId", AttributeValue.fromS("COMP-01"),
                "timestamp", AttributeValue.fromS("2026-12-01T10:00:00Z"));
        when(dynamo.scan(any(ScanRequest.class))).thenAnswer(call -> {
            ScanRequest request = call.getArgument(0);
            if (!request.hasExclusiveStartKey()) {
                return ScanResponse.builder().items(List.of(alert("a1", "CRITICAL", "ACKNOWLEDGED")))
                        .lastEvaluatedKey(lastKey).build();
            }
            return ScanResponse.builder().items(List.of(alert("a2", "WARNING", null))).build();
        });
        when(ackService.isAcknowledged("a2")).thenReturn(false);

        ShiftHandoverService.HandoverSummary summary = service.generateSummary(8);

        assertThat(summary.totalAlerts()).isEqualTo(2);
        assertThat(summary.criticalAlerts()).isEqualTo(1);
        assertThat(summary.acknowledgedAlerts()).isEqualTo(1);
        assertThat(summary.openAlerts()).isEqualTo(1);
        verify(dynamo, times(2)).scan(any(ScanRequest.class));
        // a1 already carries ackStatus, so no extra lookup is needed for it.
        verify(ackService, never()).isAcknowledged("a1");
    }

    @Test
    void notesAreValidJsonAndTwoNotesNeverShareAKey() throws Exception {
        service.saveNote("OP-01", "line one\nsaid \"stop\" at C:\\valve");
        service.saveNote("OP-01", "second note");

        ArgumentCaptor<PutObjectRequest> requests = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<RequestBody> bodies = ArgumentCaptor.forClass(RequestBody.class);
        verify(s3, times(2)).putObject(requests.capture(), bodies.capture());

        assertThat(requests.getAllValues().get(0).key())
                .isNotEqualTo(requests.getAllValues().get(1).key())
                .startsWith("handover/");
        try (InputStream in = bodies.getAllValues().get(0).contentStreamProvider().newStream()) {
            JsonNode note = new ObjectMapper().readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            assertThat(note.get("note").asText()).isEqualTo("line one\nsaid \"stop\" at C:\\valve");
            assertThat(note.get("type").asText()).isEqualTo("HANDOVER_NOTE");
        }
    }
}
