package com.mahindra.iot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mahindra.iot.dto.SensorIngestRequest;
import com.mahindra.iot.model.Alert;
import com.mahindra.iot.model.SensorEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SqsServiceTest {

    private static final String QUEUE = "https://sqs.local/000000000000/iot-events.fifo";

    @Mock SqsClient sqsClient;
    @Mock ObjectProvider<SensorEventService> provider;
    @Mock SensorEventService sensorEventService;

    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();
    private SqsService service;

    @BeforeEach
    void setUp() {
        service = new SqsService(sqsClient, objectMapper, provider);
        ReflectionTestUtils.setField(service, "queueUrl", QUEUE);
        lenient().when(provider.getObject()).thenReturn(sensorEventService);
    }

    private static Message msg(String id, String group, String body) {
        return Message.builder()
                .messageId(id)
                .receiptHandle("rh-" + id)
                .body(body)
                .attributesWithStrings(group == null ? Map.of() : Map.of("MessageGroupId", group))
                .build();
    }

    private static String reading(String device, double value) {
        return "{\"deviceId\":\"" + device + "\",\"sensorType\":\"TEMPERATURE\",\"value\":" + value + ",\"extra\":1}";
    }

    private void verifyDeleted(String id) {
        verify(sqsClient).deleteMessage(argThat((DeleteMessageRequest r) -> r.receiptHandle().equals("rh-" + id)));
    }

    private void verifyNotDeleted(String id) {
        verify(sqsClient, never()).deleteMessage(argThat((DeleteMessageRequest r) -> r.receiptHandle().equals("rh-" + id)));
    }

    @Test
    void pollIngestsAndDeletesMessagesRequestingGroupIdAttribute() {
        when(sqsClient.receiveMessage(any(ReceiveMessageRequest.class))).thenReturn(ReceiveMessageResponse.builder()
                .messages(msg("m1", "COMP-01", reading("COMP-01", 40))).build());

        service.pollQueue();

        ArgumentCaptor<ReceiveMessageRequest> req = ArgumentCaptor.forClass(ReceiveMessageRequest.class);
        verify(sqsClient).receiveMessage(req.capture());
        assertThat(req.getValue().attributeNamesAsStrings()).contains("MessageGroupId");
        ArgumentCaptor<SensorIngestRequest> ingested = ArgumentCaptor.forClass(SensorIngestRequest.class);
        verify(sensorEventService).ingestEvent(ingested.capture());
        assertThat(ingested.getValue().getDeviceId()).isEqualTo("COMP-01");
        assertThat(ingested.getValue().getValue()).isEqualTo(40.0);
        verifyDeleted("m1");
    }

    @Test
    void malformedMessagesAreDroppedNotRetried() {
        service.processBatch(List.of(
                msg("bad-json", null, "{not json"),
                msg("not-object", null, "[1,2]"),
                msg("missing-value", null, "{\"deviceId\":\"D\",\"sensorType\":\"TEMPERATURE\"}"),
                msg("blank-device", null, "{\"deviceId\":\" \",\"sensorType\":\"TEMPERATURE\",\"value\":1}")));

        verifyNoInteractions(sensorEventService);
        verify(sqsClient, times(4)).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void ingestFailureLeavesMessageForRedelivery() {
        when(sensorEventService.ingestEvent(any())).thenThrow(new RuntimeException("DynamoDB unavailable"));

        service.processBatch(List.of(msg("m1", null, reading("COMP-01", 40))));

        verify(sqsClient, never()).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void fifoGroupIsHaltedAfterAFailureButOtherGroupsContinue() {
        when(sensorEventService.ingestEvent(argThat(r -> r != null && r.getValue() == 1.0)))
                .thenThrow(new RuntimeException("transient"));

        service.processBatch(List.of(
                msg("a1", "A", reading("A", 1.0)),
                msg("b1", "B", reading("B", 5.0)),
                msg("a2", "A", reading("A", 2.0)),
                msg("b2", "B", reading("B", 6.0))));

        verifyNotDeleted("a1");
        verifyNotDeleted("a2");
        verifyDeleted("b1");
        verifyDeleted("b2");
        // a2 must not be ingested ahead of a1
        verify(sensorEventService, never()).ingestEvent(argThat(r -> r != null && r.getValue() == 2.0));
    }

    @Test
    void redeliveredMessageIsNotIngestedTwice() {
        when(sqsClient.deleteMessage(any(DeleteMessageRequest.class)))
                .thenThrow(SqsException.builder().message("throttled").build())
                .thenReturn(null);
        Message message = msg("m1", "A", reading("COMP-01", 40));

        service.processBatch(List.of(message)); // ingested, delete fails
        service.processBatch(List.of(message)); // redelivered: delete only

        verify(sensorEventService, times(1)).ingestEvent(any());
        verify(sqsClient, times(2)).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void alertRecordsOnTheQueueAreNotReingestedAsTelemetry() {
        String alertJson = "{\"alertId\":\"a-1\",\"deviceId\":\"COMP-01\",\"sensorType\":\"TEMPERATURE\",\"value\":60}";

        service.processBatch(List.of(msg("m1", "ALERTS", alertJson)));

        verifyNoInteractions(sensorEventService);
        verifyDeleted("m1");
    }

    @Test
    void receiveErrorIsSwallowedAndNothingIsDeleted() {
        when(sqsClient.receiveMessage(any(ReceiveMessageRequest.class)))
                .thenThrow(SqsException.builder().message("network").build());

        service.pollQueue();

        verify(sqsClient, never()).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void noQueueConfiguredMeansNoAwsCalls() {
        ReflectionTestUtils.setField(service, "queueUrl", "");

        service.pollQueue();

        assertThat(service.enqueueAlert(Alert.builder().alertId("x").build())).isEqualTo("SQS_SKIPPED");
        assertThat(service.enqueueEvent(SensorEvent.builder().deviceId("d").build())).isEqualTo("SQS_SKIPPED");
        verifyNoInteractions(sqsClient);
    }

    @Test
    void alertsUseOneFifoGroupAndAlertIdForDeduplication() {
        when(sqsClient.sendMessage(any(SendMessageRequest.class)))
                .thenReturn(SendMessageResponse.builder().messageId("mid-1").build());

        String id = service.enqueueAlert(Alert.builder().alertId("alert-123").deviceId("COMP-01").build());

        ArgumentCaptor<SendMessageRequest> sent = ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(sqsClient).sendMessage(sent.capture());
        assertThat(id).isEqualTo("mid-1");
        assertThat(sent.getValue().messageGroupId()).isEqualTo("ALERTS");
        assertThat(sent.getValue().messageDeduplicationId()).isEqualTo("alert-123");
    }

    @Test
    void eventsAreOrderedPerDeviceAndDeduplicatedByDeviceAndTimestamp() {
        when(sqsClient.sendMessage(any(SendMessageRequest.class)))
                .thenReturn(SendMessageResponse.builder().messageId("mid-2").build());

        service.enqueueEvent(SensorEvent.builder().deviceId("COMP-01").timestamp("2026-01-01T00:00:00Z").build());

        ArgumentCaptor<SendMessageRequest> sent = ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(sqsClient).sendMessage(sent.capture());
        assertThat(sent.getValue().messageGroupId()).isEqualTo("COMP-01");
        assertThat(sent.getValue().messageDeduplicationId()).isEqualTo("COMP-01#2026-01-01T00:00:00Z");
    }

    @Test
    void sendFailureIsReportedNotThrown() {
        when(sqsClient.sendMessage(any(SendMessageRequest.class)))
                .thenThrow(SqsException.builder().message("denied").build());

        assertThat(service.enqueueAlert(Alert.builder().alertId("a").build())).isEqualTo("SQS_FAILED");
    }
}
