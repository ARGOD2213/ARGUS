# ARGUS - interview Q&A

Short answers in my own words, then the exact places in this repo. Java paths are under
`src/main/java/com/mahindra/iot/`, Java tests under `src/test/java/com/mahindra/iot/`, Python tests under
`tests/python/`. Longer background is in [INTERVIEW-NOTES.md](INTERVIEW-NOTES.md) and the [README](../README.md).

### Explain the event-driven architecture end to end
A sensor reading enters at the edge agent, which writes it to a local SQLite buffer first and then sends it to an
SQS FIFO queue. A Lambda rule engine reads the queue, checks the reading against a JSON rule pack, and for a
WARNING or CRITICAL result claims a dedup key in DynamoDB, publishes to SNS and stores the alert in DynamoDB.
The Spring Boot API has its own ingest for dashboards and operator workflows (acknowledge, escalate, review),
and long-term history sits in S3 and is queried with Athena.

In this repo: edge - `edge/agent/ring_buffer.py`, `edge/agent/sqs_forwarder.py`; Lambda -
`lambda/rule_engine/handler.py` (`lambda_handler`, `_process_record`, `_dedup_pass`, `_publish_alert`, `_persist_alert`);
Spring - `SensorController` (`POST /api/v1/sensor/ingest`) -> `SensorEventService.ingestEvent` -> `SensorEventRepository.save`,
`SnsAlertService.publishAlert`, `SqsService.enqueueAlert`; history - `AthenaAnalyticsService`.

### Why SQS FIFO (message group id, deduplication id)?
FIFO keeps order inside a message group, so I use the machine id as the group: one machine's readings stay in
order, different machines are processed in parallel. The deduplication id lets SQS drop a resend of the same
message within its 5-minute window, which matters when the edge is not sure a send worked and sends again.

In this repo: `edge/agent/sqs_forwarder.py` - `message_group_id` and `dedup_id` (SHA-256 of the canonical body);
Spring - `SqsService.enqueueEvent` (`messageGroupId(event.getDeviceId())`) and `SqsService.enqueueAlert`
(`messageGroupId("ALERTS")`, `messageDeduplicationId(alert.getAlertId())`). Tests:
`test_edge_sqs_forwarder.py` (`test_dedup_id_is_stable_and_content_based`, `test_resend_after_ambiguous_failure_reuses_dedup_ids`),
`SqsServiceTest.alertsUseOneFifoGroupAndAlertIdForDeduplication`.

### What is at-least-once delivery?
SQS promises a message is delivered at least once, not exactly once. If a consumer crashes or doesn't delete the
message before the visibility timeout ends, the message comes back. So every consumer must be safe to run twice.

In this repo: `SqsService.pollQueue` receives with `visibilityTimeout(30)` and deletes only after success;
a failed message is left for redelivery (`SqsServiceTest.ingestFailureLeavesMessageForRedelivery`).

### How do you make consumers idempotent?
In the Lambda, before sending an alert I do a conditional put of a dedup key (machine + sensor + severity) in
DynamoDB. Only one invocation can win that write inside the window, so a redelivered or duplicate reading
notifies operators once. The Spring poller remembers recent message ids and skips repeats.

In this repo: `_dedup_key` and `_dedup_pass` in `lambda/rule_engine/handler.py`
(`ConditionExpression="attribute_not_exists(dedup_key) OR expires_at < :now"`); `SqsService` field `processedMessageIds`.
Tests: `test_rule_engine.py` (`test_duplicate_and_redelivered_records_notify_once`, `test_second_claim_inside_window_is_suppressed`),
`SqsServiceTest.redeliveredMessageIsNotIngestedTwice`.
Not in this repo: idempotent Spring HTTP ingest - there is no client event id, so a retried `POST /api/v1/sensor/ingest` stores a second row.

### What happens with a poison message (DLQ, partial batch failures)?
A body that can never be parsed is logged and dropped, because retrying it would block its FIFO group forever.
A temporary failure is returned in `batchItemFailures`, so only that record is retried, not the whole batch.
After 5 receives SQS moves it to the dead-letter queue, whose depth is shown on an endpoint and alarmed.

In this repo: `lambda_handler` returns `{"batchItemFailures": [...]}`; `SqsService.logPoison`; DLQ redrive
`maxReceiveCount` 5 in `scripts/bootstrap-aws.sh`; `scripts/setup-dlq-alarm.ps1`; `OperationsController` `GET /api/admin/dlq-status`.
Tests: `test_malformed_record_is_dropped_not_retried`, `test_returns_partial_batch_response_shape`,
`SqsServiceTest.malformedMessagesAreDroppedNotRetried`.

### How do you handle out-of-order events?
I avoid them instead of reordering: FIFO per machine, the edge replays its buffer in insertion order, and when one
record fails, the later records of the same machine in that batch are returned unprocessed so the retry keeps order.
Other machines continue.

In this repo: `_message_group` and `_process_record` in the Lambda; `blockedGroups` in `SqsService.pollQueue`.
Tests: `test_fifo_group_after_failure_is_returned_unprocessed_in_order`, `SqsServiceTest.fifoGroupIsHaltedAfterAFailureButOtherGroupsContinue`,
`test_edge_ring_buffer.py` `test_replay_order_is_insertion_order_even_within_one_second`.
Not in this repo: event-time ordering or watermarks - the Spring ingest stamps server time, and a late reading is not rejected.

### Why DynamoDB and how conditional writes prevent lost updates?
The access pattern is simple key lookups by device and time, writes are high, and it is serverless with no
connection pool, which suits Lambda. A conditional write says "only write if this is still true", so two
operators acknowledging the same alert can't overwrite each other: one wins, the other gets the winner's result.

In this repo: table `iot-sensor-events` (key `deviceId` + `timestamp`); `AlertAcknowledgementService.acknowledge`
(`conditionExpression("attribute_not_exists(ackStatus)")`, catches `ConditionalCheckFailedException`);
`SensorEventRepository.saveIfReviewStatus` for review approve/reject. Tests (LocalStack):
`AlertAcknowledgementDynamoDbTest.concurrentAcknowledgementsHaveExactlyOneWinner`,
`advisoryReviewSaveIsRejectedWhenTheStatusAlreadyChanged`; `AlertWorkflowControllerTest.reviewThatLosesARaceWithAnotherReviewerIsAConflict`.

### How do alerts reach operators (SNS)?
When a rule fires, the alert is published to an SNS topic, and subscribers (email/SMS) get it. In the Lambda, if
SNS fails I release the dedup claim so the SQS retry can try again; if SNS worked but storing the row failed,
I don't retry, because operators were already told.

In this repo: `_publish_alert` and `_dedup_release` in `lambda/rule_engine/handler.py`; `SnsAlertService.publishAlert`
on the Spring path. Tests: `test_publish_failure_is_retried_and_dedup_claim_released`,
`test_persist_failure_after_publish_is_not_retried`, `SnsAlertServiceTest`.

### Why S3 + Athena for history?
Old readings are rarely read but large, so keeping them in DynamoDB is expensive. S3 is cheap storage and Athena
runs SQL over date-partitioned files only when someone asks for a trend or OEE. If Athena is off or fails, the
API falls back to recent DynamoDB data.

In this repo: `AthenaAnalyticsService.queryMachineTrend`, `queryMachineOee`, `isConfigured`;
`MachineOpsService` falls back to `SensorEventRepository.findByDeviceId`; setup in `scripts/setup-athena-partitioned.ps1`.
Not in this repo: a streaming writer from the live pipeline into S3 - history is uploaded in bulk (`scripts/upload-industrial-dump.ps1`).

### Sync vs async communication
Sync means the caller waits for the answer, like the REST ingest returning the saved event. Async means the
sender puts a message on a queue or topic and moves on; the edge and Lambda use SQS and SNS, so the edge keeps
working if the rule engine is slow or down.

In this repo: sync - `SensorController` -> `SensorEventService.ingestEvent`; async - `edge/agent/sqs_forwarder.py`,
`lambda/rule_engine/handler.py`, `SnsAlertService`, `SqsService.pollQueue` (`@Scheduled(fixedDelay = 10000)`).

### Retry and backoff
Retries mostly come from SQS itself: a failed message reappears after the visibility timeout and goes to the DLQ
after 5 tries. The edge keeps unsent rows in SQLite and tries again on its next loop. The optional LLM note is
never retried, because it is not needed for the alert.

In this repo: `SqsService.pollQueue` (`visibilityTimeout(30)`); `SqsForwarder.run_forever` and `drain_once` in
`edge/agent/sqs_forwarder.py` (`test_only_successful_entries_are_marked_replayed`). AWS SDK clients use their default retry settings.
Not in this repo: custom exponential backoff with jitter - the edge waits a fixed interval between drains.

### How is the LLM advisory layer isolated so rules never depend on the model?
The rule engine decides the severity first, and the alert is published before the model is called. The model
runs on a copy of the event in a small thread pool with a time budget, so a slow, failing or garbage answer only
marks the advisory `UNAVAILABLE`; it can never change the severity or delay the alert past the budget. The Gemini
HTTP client also has its own connect/read timeout so a hanging call frees its thread.

In this repo: `ThresholdConfig.evaluate` decides; `AiAdvisoryWrapper.runGuarded` and `AiAdvisoryWrapper.runGeminiAdvisory`
(`callWithTimeBudget`, `validate`, `validateGeminiText`, reasons `TIMEOUT`, `ERROR`, `INVALID_OUTPUT`, `OVERLOADED`, `DISABLED`);
`GeminiAdvisoryClient` (`ai.gemini.timeout-ms`, default 3000, `setConnectTimeout` / `setReadTimeout`; `isEnabled` is false without a key).
Tests: `AiAdvisoryWrapperTest.advisorCannotChangeTheRuleVerdict`, `slowModelTimesOutAndLateWritesDoNotLeakIntoTheEvent`,
`saturatedExecutorMarksAdvisoryOverloaded`; `GeminiAdvisoryClientTest.httpReadTimeoutMarksTheNoteUnavailable`,
`missingKeyDisablesTheClientAndSendsNoRequest`; `SensorEventServiceTest.geminiNoteIsRequestedOnlyAfterTheAlertIsPublishedAndIsSaved`,
`geminiFailureLeavesTheAlertAndRuleVerdictUnchanged`.
Not in this repo: a test against the real Gemini service - only a `MockRestServiceServer` stub.

### How do you test Lambdas and Spring parts?
The Python Lambda and edge agent are tested with `unittest` and in-memory stand-ins for boto3, so no AWS account
is needed. Spring services use Mockito, controllers use MockMvc slices, and the DynamoDB conditional writes are
tested against LocalStack in Docker because a mock can't prove a race.

In this repo: `tests/python/support.py` (`_install_aws_stand_ins`, `load_rule_engine`), `test_rule_engine.py`, `test_ops_control.py`;
`SensorEventServiceTest`, `SqsServiceTest`, `AlertWorkflowControllerTest`, `SensorControllerSecurityTest`,
`AlertAcknowledgementDynamoDbTest` (Testcontainers `LocalStackContainer`), `ApplicationContextSmokeTest`, `ProductionWiringTest`.
Commands: `mvn -B verify` and `python3 -I -m unittest discover -s tests/python -t tests/python`.

### How would you scale it?
The Lambda path already scales out: parallelism grows with the number of active machine groups, and dedup state
lives in DynamoDB, not in memory. For the Spring API, the per-instance pieces must move out: caches and the
poller's message-id memory are per instance. Next steps are a GSI on `alertId` and `status` to replace full-table
scans, and one shared rule pack for both paths.

In this repo: per-instance state - `CacheConfig` (Caffeine), `SqsService` `processedMessageIds`; scans in
`SensorEventRepository.findAll` and `findByAlertId`, `AlertAcknowledgementService.getUnacknowledged`.
Not in this repo: GSIs, autoscaling config, or a shared rule pack (Spring `ThresholdConfig` and Lambda `rules.json` thresholds differ).
