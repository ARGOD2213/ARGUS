# ARGUS - interview notes

Short answers to the "why" and "what if" questions, based on what the code does today.
The long version, with every endpoint and flow, is in the [README](../README.md).

## Design

**Q: What is the core idea?**
Deterministic rules decide; the model only advises. `ThresholdConfig.evaluate()` (Spring) and
`lambda/rule_engine/handler.py` with `rules.json` (Lambda) produce NORMAL/WARNING/CRITICAL. The
advisory (`PredictiveAnalysisService`) only adds a risk score, summary and action, and every
advisory carries "AI ADVISORY | Not a control action | Rule engine has final authority" (ADR-003).

**Q: Why two alert paths?**
The Lambda (edge -> SQS FIFO -> Lambda) is the authoritative rule engine (ADR-001) and runs even
when the API host is stopped. The Spring API has its own ingest for dashboards, demos and the
operator workflows. Both write alerts to the same DynamoDB table and SNS topic.

**Q: Do the two paths use the same thresholds?**
No. Example: NH3 (`GAS_LEAK`) is CRITICAL above 25 ppm in `rules.json` but only at 1000 in
`ThresholdConfig`; compressor vibration is CRITICAL above 7.1 in the Lambda but at 10.0 in Spring.
The edge local rules use `rules.json`, so edge and Lambda agree. The fix is one shared rule pack.

**Q: Is there a Gemini / LLM call?**
No. All "AI" is local in-process scoring. `geminiRiskScore`, `llmConsensus` and the
`gemini-1.5-pro` version strings are leftovers kept for stored records. A real model client would
plug in behind `AiAdvisoryWrapper` without touching alerting.

## Advisory wrapper

**Q: What happens if the model throws, hangs, returns garbage or is overloaded?**
`AiAdvisoryWrapper.runGuarded()` marks the advisory `UNAVAILABLE` with reason `ERROR`, `TIMEOUT`
(2 s budget, task cancelled), `INVALID_OUTPUT` (risk not 0-100, unknown confidence, blank summary,
non-finite numbers) or `OVERLOADED` (pool of 2-4 threads, queue 64, `AbortPolicy`). The alert is
still sent with the rule severity.

**Q: Why run the model on a copy of the event?**
A timed-out task keeps running until it notices the interrupt. With the real event it could
overwrite fields after we already published. With a copy (`toBuilder().build()`), a late answer
goes nowhere, and only advisory fields are ever copied back, never `status`, `value` or thresholds.

**Q: Fallbacks inside the advisory?**
Local model -> fresh S3 cache (30 min) -> simple rule-based text (`LOCAL_CACHE`, `RULE_BASED`).

## Pipeline: ordering, duplicates, retries

**Q: How is ordering kept?**
FIFO `MessageGroupId = machine_id`. Order holds inside a group; machines run in parallel. If a
record fails, the Lambda returns every later record of the same group in that batch as failed
without processing it, so the retry keeps order. The Spring poller does the same (`blockedGroups`).
The edge ring buffer replays by row id (insertion order).

**Q: How are duplicates handled?**
Edge: dedup id = SHA-256 of the body, so SQS drops resends within 5 minutes. Lambda: conditional
put on `machine#SENSOR#SEVERITY` in `argodreign-dedup` (`attribute_not_exists OR expires_at < now`,
600 s window); it is atomic, so two invocations cannot both publish. Spring poller: remembers the
last 10,000 message ids per instance and ignores its own alert copies (`alertId` present).

**Q: Poison messages and partial batch failure?**
Malformed bodies are logged and dropped (a retry can never succeed and would block the group).
Transient failures go into `batchItemFailures` (`ReportBatchItemFailures` is enabled), so only
those records are redelivered; after `maxReceiveCount` they land in the DLQ, whose depth is shown
by `/api/admin/dlq-status` and alarmed by CloudWatch.

**Q: SNS fails after the dedup claim?**
The claim is deleted before the error propagates; otherwise the retry would be suppressed by its
own failed attempt and the alert lost for the window.

**Q: SNS works but writing the alert row fails?**
Not retried: operators were already notified, and a retry would only be deduplicated. Counted as
`persist_failures`. Notification wins over bookkeeping.

**Q: DynamoDB down on the Spring ingest?**
`repository.save()` throws before any alert, so the client gets 500 and can retry safely. The
second save (adding alert ids) is best-effort, because the alert is already out and a 500 would
cause a duplicate alert on retry.

**Q: Any known problem with the queues?**
Yes. The deploy config points the Spring poller at `iot-events.fifo`, the Lambda's queue. The
poller then competes with the Lambda, deletes edge (snake_case) messages as poison, and Spring's
alert copies on that queue can be evaluated again by the Lambda. Fix: separate queue for the API.

## Database, concurrency, transactions

**Q: Table design?**
`iot-sensor-events`: partition key `deviceId`, sort key `timestamp` (ISO string, sorts by time).
No GSIs. Readings, alerts, ack audit rows, review state and edge heartbeats share the table.

**Q: Two operators acknowledge the same alert at once?**
Conditional `UpdateItem` with `attribute_not_exists(ackStatus)`. Exactly one succeeds; the loser
gets `ConditionalCheckFailedException`, does a consistent read and returns the winner. A retry
returns the existing result (idempotent). Proven against LocalStack with 8 threads.

**Q: Two reviewers approve/reject the same advisory at once?**
Optimistic locking on `aiReviewStatus`: `saveIfReviewStatus()` writes only if the status is still
what we read. The loser gets 409 instead of a silent last-write-wins.

**Q: Transactions?**
None across systems. DynamoDB, SNS and SQS cannot share a transaction, so the code orders steps
(store first, then notify) and uses best-effort markers (`SNS_FAILED`, `SQS_FAILED`). The ack
update and its audit row are two writes; `TransactWriteItems` would make them atomic.

**Q: Is ingest idempotent?**
No. The key is `deviceId` + server time and there is no client event id, so a retry creates a
second row and, if breaching, a second alert. Fix: client `eventId` + conditional put.

**Q: Why did some scans miss rows before?**
DynamoDB applies `Limit` (and the 1 MB page size) before the filter. A `limit(1)` scan with a
filter usually returned nothing. Scans now follow `LastEvaluatedKey`; the timeline uses a
partition `Query` instead of a scan.

## Caching and scaling

**Q: What is cached?**
Caffeine, 5 minutes, per instance; every ingest clears the reading-based caches. Live feed and
latest alerts use Redis when present, else an in-memory copy.

**Q: Two Spring instances?**
Caches, in-memory fallbacks and the poller's message-id memory are per instance, so data can be up
to 5 minutes stale on the other node and a redelivery there would be ingested again. The Lambda
path keeps its dedup state in DynamoDB, so it scales out safely.

**Q: Scaling limits?**
Several reads scan the whole table (find alert by id, unacknowledged list, approval summary,
machines list). A GSI on `alertId` and `status` is the next step. Lambda parallelism equals the
number of active message groups (machines).

## Security

**Q: How is the API secured? 401 vs 403?**
HTTP Basic, stateless, CSRF off (no cookies), one in-memory user with role `OPERATOR`. Only
`/api/v1/health` and `/api/platform/status` are public. Missing or wrong credentials -> 401. With
one role there is no 403 case. Blank password refuses to start; `changeme` only starts in
`demo`/`local`.

**Q: Gaps?**
No per-operator accounts (the client sends `operatorId` / `reviewer`), no reviewer != approver
check, no rate limiting.

## Edge

**Q: What if the cloud is down at the edge?**
Every reading is written to SQLite first; unsent rows are never purged; the forwarder marks only
successfully sent ids. While offline, local rules (same `rules.json`) write alerts to a JSONL log.

## Testing

**Q: How is it tested?**
`mvn -B verify`: 110 Java tests (Mockito units, MockMvc slices, a context smoke test and one
LocalStack test for the DynamoDB conditional writes, skipped without Docker).
`python3 -I -m unittest discover -s tests/python -t tests/python`: 74 tests for the Lambda, edge
agent and ops Lambda with in-memory AWS stand-ins. CI runs both without secrets.
