package com.mahindra.iot.startup;

import com.mahindra.iot.service.GeminiAdvisoryClient;
import com.mahindra.iot.service.SensorEventService;
import com.mahindra.iot.service.SqsService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starts the app with the production settings from application.properties and the real AWS SDK
 * clients built by AwsConfig, not the mocks that ApplicationContextSmokeTest uses.
 *
 * Why this test exists: a test that replaces beans with mocks also skips the code that builds
 * them, so a wiring problem in that code (for example a circular dependency, a missing property
 * or a client that cannot be built) passes every test and only fails on the real deployment.
 * Here Athena and the predictive analysis stay switched on, as they are by default in production.
 *
 * Nothing outside this machine is called. The AWS credentials are dummy values, the SQS queue URL
 * and SNS topic stay empty (so the poller and the alert publisher skip their calls), and the Gemini
 * base URL points at a closed local port.
 */
@SpringBootTest(properties = {
        "AWS_ACCESS_KEY_ID=dummy-access-key",
        "AWS_SECRET_ACCESS_KEY=dummy-secret-key",
        "aws.region=ap-south-1",
        "aws.sqs.queue.url=",
        "aws.sns.topic.arn=",
        "ai.gemini.api-key=dummy-key-for-startup-test",
        "ai.gemini.base-url=http://localhost:9"
})
class ProductionWiringTest {

    @Autowired DynamoDbClient dynamoDbClient;
    @Autowired SnsClient snsClient;
    @Autowired SqsClient sqsClient;
    @Autowired AthenaClient athenaClient;
    @Autowired S3Client s3Client;
    @Autowired SensorEventService sensorEventService;
    @Autowired SqsService sqsService;
    @Autowired GeminiAdvisoryClient geminiAdvisoryClient;

    @Test
    void contextStartsWithTheRealAwsClientsAndProductionDefaults() {
        assertThat(Mockito.mockingDetails(dynamoDbClient).isMock()).isFalse();
        assertThat(Mockito.mockingDetails(snsClient).isMock()).isFalse();
        assertThat(Mockito.mockingDetails(sqsClient).isMock()).isFalse();
        assertThat(Mockito.mockingDetails(athenaClient).isMock()).isFalse();
        assertThat(Mockito.mockingDetails(s3Client).isMock()).isFalse();
        assertThat(sensorEventService).isNotNull();
        assertThat(sqsService).isNotNull();
        assertThat(geminiAdvisoryClient).isNotNull();
    }
}
