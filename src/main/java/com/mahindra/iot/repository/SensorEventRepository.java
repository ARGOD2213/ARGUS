package com.mahindra.iot.repository;

import com.mahindra.iot.model.SensorEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Repository;
import software.amazon.awssdk.enhanced.dynamodb.*;
import software.amazon.awssdk.enhanced.dynamodb.model.*;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;

import java.util.*;

@Repository
@RequiredArgsConstructor
@Slf4j
public class SensorEventRepository {

    private final DynamoDbEnhancedClient dynamoDbEnhancedClient;
    private static final String TABLE_NAME = "iot-sensor-events";

    private DynamoDbTable<SensorEvent> table() {
        return dynamoDbEnhancedClient.table(TABLE_NAME,
                TableSchema.fromBean(SensorEvent.class));
    }

    public void save(SensorEvent event) {
        try {
            table().putItem(event);
            log.debug("Saved event: device={}, type={}", event.getDeviceId(), event.getSensorType());
        } catch (DynamoDbException e) {
            log.error("DynamoDB save failed: {}", e.getMessage());
            throw new RuntimeException("Failed to save sensor event", e);
        }
    }

    /**
     * Saves the event only if, in DynamoDB, its advisory review status is still
     * {@code expectedStatus} (a missing status counts as DRAFT). This is an optimistic check:
     * DynamoDB evaluates the condition and writes in one atomic step, so when two reviewers act
     * on the same advisory at the same time only the first write succeeds.
     *
     * @return true if saved, false if someone else changed the status first
     */
    public boolean saveIfReviewStatus(SensorEvent event, String expectedStatus) {
        String condition = "aiReviewStatus = :expected";
        if ("DRAFT".equals(expectedStatus)) {
            condition = "attribute_not_exists(aiReviewStatus) OR aiReviewStatus = :expected";
        }
        Expression onlyIfUnchanged = Expression.builder()
                .expression(condition)
                .putExpressionValue(":expected", AttributeValue.fromS(expectedStatus))
                .build();
        try {
            table().putItem(PutItemEnhancedRequest.builder(SensorEvent.class)
                    .item(event)
                    .conditionExpression(onlyIfUnchanged)
                    .build());
            return true;
        } catch (ConditionalCheckFailedException e) {
            log.info("Review status of alert {} changed concurrently; not saved", event.getAlertId());
            return false;
        } catch (DynamoDbException e) {
            log.error("DynamoDB conditional save failed: {}", e.getMessage());
            throw new RuntimeException("Failed to save sensor event", e);
        }
    }

    /** All rows of one device (partition), in sort-key order = OLDEST first. */
    public List<SensorEvent> findByDeviceId(String deviceId) {
        try {
            QueryConditional qc = QueryConditional.keyEqualTo(
                    Key.builder().partitionValue(deviceId).build());
            return table().query(qc).items().stream().toList();
        } catch (DynamoDbException e) {
            log.error("DynamoDB query failed for device {}: {}", deviceId, e.getMessage());
            return Collections.emptyList();
        }
    }

    /** Full table scan. Only for dashboards at demo volume; results are cached by the callers. */
    public List<SensorEvent> findAll() {
        try {
            return table().scan().items().stream().toList();
        } catch (DynamoDbException e) {
            log.error("DynamoDB scan failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /** Linear search over a full scan (no GSI on alertId yet). */
    public Optional<SensorEvent> findByAlertId(String alertId) {
        return findAll().stream()
                .filter(event -> alertId.equals(event.getAlertId()))
                .findFirst();
    }
}
