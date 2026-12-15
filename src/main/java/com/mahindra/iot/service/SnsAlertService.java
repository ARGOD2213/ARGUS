package com.mahindra.iot.service;

import com.mahindra.iot.model.Alert;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishRequest;
import software.amazon.awssdk.services.sns.model.PublishResponse;

@Service
@RequiredArgsConstructor
@Slf4j
public class SnsAlertService {

    private final SnsClient snsClient;

    @Value("${aws.sns.topic.arn:}")
    private String topicArn;

    /**
     * Publishes the alert e-mail/SMS text to the SNS topic.
     *
     * <p>Never throws: returns the SNS message id, or "SNS_SKIPPED" (no topic configured) or
     * "SNS_FAILED" (AWS error). The caller stores this marker on the event, so an outage is
     * visible in the data but never blocks the alert pipeline.
     */
    public String publishAlert(Alert alert) {
        if (topicArn == null || topicArn.isBlank()) {
            log.warn("SNS topic ARN not configured — skipping notification");
            return "SNS_SKIPPED";
        }
        try {
            String message = buildMessage(alert);
            PublishRequest request = PublishRequest.builder()
                    .topicArn(topicArn)
                    .subject(String.format("[%s] IoT Alert — %s on %s",
                            alert.getSeverity(), alert.getSensorType(), alert.getDeviceId()))
                    .message(message)
                    .build();

            PublishResponse response = snsClient.publish(request);
            log.info("SNS alert published: alertId={}, messageId={}", alert.getAlertId(), response.messageId());
            return response.messageId();
        } catch (Exception e) {
            log.error("SNS publish failed: {}", e.getMessage());
            return "SNS_FAILED";
        }
    }

    private String buildMessage(Alert alert) {
        return String.format("""
                🚨 IoT ALERT — %s
                
                Device   : %s
                Sensor   : %s
                Value    : %.2f
                Threshold: %.2f
                Severity : %s
                Time     : %s
                
                AI Analysis: %s
                Risk Score : %s
                
                Recommended Action: %s
                Weather Note: %s
                """,
                alert.getSeverity(),
                alert.getDeviceId(),
                alert.getSensorType(),
                numberOrZero(alert.getValue()),
                numberOrZero(alert.getThreshold()),
                alert.getSeverity(),
                alert.getTimestamp(),
                textOrNa(alert.getAiSummary()),
                textOrNa(alert.getAiRiskScore()),
                alert.getMessage(),
                textOrNa(alert.getWeatherNote())
        );
    }

    private static double numberOrZero(Double value) {
        if (value == null) {
            return 0.0;
        }
        return value;
    }

    private static Object textOrNa(Object value) {
        if (value == null) {
            return "N/A";
        }
        return value;
    }
}
