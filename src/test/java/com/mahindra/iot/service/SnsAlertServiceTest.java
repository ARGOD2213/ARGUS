package com.mahindra.iot.service;

import com.mahindra.iot.model.Alert;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishRequest;
import software.amazon.awssdk.services.sns.model.PublishResponse;
import software.amazon.awssdk.services.sns.model.SnsException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SnsAlertServiceTest {

    @Mock SnsClient snsClient;
    @InjectMocks SnsAlertService service;

    private static Alert alert() {
        return Alert.builder().alertId("a-1").deviceId("COMP-01").sensorType("VIBRATION")
                .severity("CRITICAL").value(12.0).threshold(4.5).message("msg").build();
    }

    @Test
    void skipsWhenTopicNotConfigured() {
        ReflectionTestUtils.setField(service, "topicArn", "");

        assertThat(service.publishAlert(alert())).isEqualTo("SNS_SKIPPED");
        verifyNoInteractions(snsClient);
    }

    @Test
    void publishesWithSeverityInSubject() {
        ReflectionTestUtils.setField(service, "topicArn", "arn:aws:sns:ap-south-1:000000000000:alerts");
        when(snsClient.publish(any(PublishRequest.class))).thenReturn(PublishResponse.builder().messageId("m-1").build());

        String id = service.publishAlert(alert());

        ArgumentCaptor<PublishRequest> req = ArgumentCaptor.forClass(PublishRequest.class);
        verify(snsClient).publish(req.capture());
        assertThat(id).isEqualTo("m-1");
        assertThat(req.getValue().subject()).startsWith("[CRITICAL]").contains("VIBRATION").contains("COMP-01");
        assertThat(req.getValue().message()).contains("12.00").contains("AI Analysis: N/A");
    }

    @Test
    void publishFailureIsReportedNotThrown() {
        ReflectionTestUtils.setField(service, "topicArn", "arn:aws:sns:ap-south-1:000000000000:alerts");
        when(snsClient.publish(any(PublishRequest.class))).thenThrow(SnsException.builder().message("denied").build());

        assertThat(service.publishAlert(alert())).isEqualTo("SNS_FAILED");
    }
}
