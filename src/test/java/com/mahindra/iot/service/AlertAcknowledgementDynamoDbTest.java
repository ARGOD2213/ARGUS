package com.mahindra.iot.service;

import com.mahindra.iot.model.SensorEvent;
import com.mahindra.iot.repository.SensorEventRepository;
import com.mahindra.iot.service.AlertAcknowledgementService.AckResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.enhanced.dynamodb.DynamoDbEnhancedClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.sns.SnsClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Real DynamoDB API (LocalStack in Docker). Proves two claims that mocks cannot:
 * the paginated scan finds an alert hidden behind many other rows, and concurrent
 * acknowledgements produce exactly one winner and one audit record. It also checks that
 * the conditional save used by the advisory review workflow rejects a stale write.
 */
@Testcontainers(disabledWithoutDocker = true)
class AlertAcknowledgementDynamoDbTest {

    private static final String TABLE = "iot-sensor-events";

    @Container
    static final LocalStackContainer LOCALSTACK = new LocalStackContainer(DockerImageName.parse("localstack/localstack:3.8"))
            .withServices(LocalStackContainer.Service.DYNAMODB);

    static DynamoDbClient dynamo;
    static AlertAcknowledgementService service;

    @BeforeAll
    static void createTableAndData() {
        dynamo = DynamoDbClient.builder()
                .endpointOverride(LOCALSTACK.getEndpoint())
                .region(Region.of(LOCALSTACK.getRegion()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey())))
                .build();
        dynamo.createTable(builder -> builder.tableName(TABLE)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("deviceId").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("timestamp").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("deviceId").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("timestamp").keyType(KeyType.RANGE).build()));

        // 40 normal readings, then one CRITICAL alert row.
        for (int i = 0; i < 40; i++) {
            put(Map.of(
                    "deviceId", AttributeValue.fromS("PUMP-" + i),
                    "timestamp", AttributeValue.fromS(Instant.now().minusSeconds(i).toString()),
                    "sensorType", AttributeValue.fromS("TEMPERATURE"),
                    "value", AttributeValue.fromN("20"),
                    "status", AttributeValue.fromS("NORMAL")));
        }
        put(Map.of(
                "deviceId", AttributeValue.fromS("COMP-01"),
                "timestamp", AttributeValue.fromS(Instant.now().minusSeconds(600).toString()),
                "sensorType", AttributeValue.fromS("VIBRATION"),
                "value", AttributeValue.fromN("12.5"),
                "status", AttributeValue.fromS("CRITICAL"),
                "alertId", AttributeValue.fromS("alert-race")));

        service = new AlertAcknowledgementService(dynamo, mock(SnsClient.class), TABLE, "arn:aws:sns:us-east-1:000000000000:alerts");
    }

    private static void put(Map<String, AttributeValue> item) {
        dynamo.putItem(builder -> builder.tableName(TABLE).item(item));
    }

    @AfterAll
    static void close() {
        if (dynamo != null) {
            dynamo.close();
        }
    }

    @Test
    void concurrentAcknowledgementsHaveExactlyOneWinner() throws Exception {
        assertThat(service.getUnacknowledged()).extracting("alertId").containsExactly("alert-race");

        int operators = 8;
        ExecutorService pool = Executors.newFixedThreadPool(operators);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AckResult>> results = new ArrayList<>();
        for (int i = 0; i < operators; i++) {
            String operatorId = "op-" + i;
            Callable<AckResult> task = () -> {
                start.await();
                return service.acknowledge("alert-race", operatorId, "on my way");
            };
            results.add(pool.submit(task));
        }
        start.countDown();

        Set<String> winners = new HashSet<>();
        for (Future<AckResult> result : results) {
            winners.add(result.get().acknowledgedBy());
        }
        pool.shutdown();

        assertThat(winners).hasSize(1);
        List<Map<String, AttributeValue>> auditRows = dynamo.scan(ScanRequest.builder()
                .tableName(TABLE)
                .filterExpression("recordType = :type")
                .expressionAttributeValues(Map.of(":type", AttributeValue.fromS("ALERT_ACKNOWLEDGEMENT")))
                .build()).items();
        assertThat(auditRows).hasSize(1);
        assertThat(service.isAcknowledged("alert-race")).isTrue();
        assertThat(service.getUnacknowledged()).isEmpty();

        // A later retry is idempotent and returns the same operator.
        assertThat(service.acknowledge("alert-race", "op-late", "").acknowledgedBy()).isIn(winners);
    }

    @Test
    void advisoryReviewSaveIsRejectedWhenTheStatusAlreadyChanged() {
        SensorEventRepository repository = new SensorEventRepository(
                DynamoDbEnhancedClient.builder().dynamoDbClient(dynamo).build());
        // WARNING (not CRITICAL) so this row stays out of the acknowledgement test above.
        SensorEvent advisory = SensorEvent.builder().deviceId("FAN-07").timestamp("2026-12-01T09:00:00Z")
                .alertId("alert-review").status("WARNING").build();
        repository.save(advisory);

        // Two reviewers both read the advisory while it was DRAFT.
        SensorEvent firstReviewer = SensorEvent.builder().deviceId("FAN-07").timestamp("2026-12-01T09:00:00Z")
                .alertId("alert-review").status("WARNING").aiReviewStatus("REVIEWED").aiReviewedBy("asha").build();
        SensorEvent secondReviewer = SensorEvent.builder().deviceId("FAN-07").timestamp("2026-12-01T09:00:00Z")
                .alertId("alert-review").status("WARNING").aiReviewStatus("REJECTED").aiReviewedBy("ravi").build();

        assertThat(repository.saveIfReviewStatus(firstReviewer, "DRAFT")).isTrue();
        assertThat(repository.saveIfReviewStatus(secondReviewer, "DRAFT")).isFalse();

        Map<String, AttributeValue> stored = dynamo.getItem(builder -> builder.tableName(TABLE)
                .key(Map.of("deviceId", AttributeValue.fromS("FAN-07"),
                        "timestamp", AttributeValue.fromS("2026-12-01T09:00:00Z")))
                .consistentRead(true)).item();
        assertThat(stored.get("aiReviewStatus").s()).isEqualTo("REVIEWED");
        assertThat(stored.get("aiReviewedBy").s()).isEqualTo("asha");
    }
}
