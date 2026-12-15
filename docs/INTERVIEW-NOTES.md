# ARGUS - interview notes

Answers to the "why" and "what if" questions about this codebase, written from what
the code does today. File references are relative to the repository root.

## 1. What is the core design idea?

Deterministic rules decide; the model only advises.

- **Rule verdict**: `ThresholdConfig.evaluate()` (Spring path) and
  `lambda/rule_engine/handler.py` with `config/rules.json` (Lambda path) turn a reading
  into `NORMAL` / `WARNING` / `CRITICAL`. Nothing else can change that verdict.
- **Advisory**: `PredictiveAnalysisService` adds a risk score, summary, recommended action
  and confidence. It runs through `AiAdvisoryWrapper.runGuarded()`, which:
  1. copies the event (`SensorEvent.toBuilder()`), so the advisory works on a draft;
  2. runs it on a small bounded thread pool with a time budget (`ai.advisory.timeout-ms`, default 2000 ms);
  3. validates the output (risk 0-100, confidence LOW/MEDIUM/HIGH, non-blank summary, finite numbers);
  4. copies back **only advisory fields**. `status`, `value` and thresholds are never copied.
- Every advisory shown to operators carries the ADR-003 banner
  "AI ADVISORY | Not a control action | Rule engine has final authority" (`AiAdvisoryWrapper.fromEvent`).

## 2. What happens if the model is down, slow or returns garbage?

| Case | Mechanism | Result |
|---|---|---|
| Throws | `ExecutionException` caught | `advisoryStatus=UNAVAILABLE`, reason `ERROR: <ExceptionType>` |
| Slow | `future.get(timeout)` -> `TimeoutException`, future cancelled | reason `TIMEOUT`; late writes land on the draft copy, not the event |
| Garbage | `validate()` | reason `INVALID_OUTPUT: <what was wrong>` |
| Too many in flight | pool of 2-4 threads, queue 64, `AbortPolicy` | reason `OVERLOADED` instead of queueing behind a slow model |

In all four cases the alert is still published to SNS/SQS with the threshold severity.
Proved by `AiAdvisoryWrapperTest` and `SensorEventServiceTest`
(e.g. `slowAdvisoryDoesNotDelayTheAlertBeyondTheBudget`, `garbageAdvisoryIsDiscardedAndAlertStillRaised`).

Why a copy instead of passing the real event? A timed-out task keeps running until it
notices the interrupt; if it held the real event it could overwrite fields after we had
already published. With a copy, a late answer simply goes nowhere.

Inside the advisory there is a second fallback chain (`PredictiveAnalysisService`):
local predictive ensemble -> fresh cached analysis (S3, 30 min TTL) -> rule-based text.

Note on models: the runtime advisory in this repo is the local predictive ensemble
(`LocalPredictiveIntelligenceService`). There is no live LLM call in the current code;
`geminiRiskScore` / `llmConsensus` fields are kept for stored evidence records. Any
future model client plugs in behind the same wrapper without touching alerting.

## 3. Delivery guarantees: at-least-once, duplicates, ordering

SQS (standard and FIFO) is at-least-once to the consumer: a message is redelivered if
the consumer does not delete it before the visibility timeout. So every consumer here
must tolerate duplicates.

**Producers**

- Edge forwarder (`edge/agent/sqs_forwarder.py`): FIFO `MessageGroupId = machine_id`
  (per-machine order), `MessageDeduplicationId = sha256(canonical event JSON)`. A batch
  re-sent after an ambiguous failure (timeout after SQS accepted it) is dropped by SQS
  FIFO dedup (5-minute window). Previously a random UUID was used, which defeated dedup.
- Ring buffer replays `ORDER BY id` (insertion order); `created_at` has 1-second
  resolution and could reorder events written in the same second.
- Spring `SqsService.enqueueEvent`: group = deviceId, dedup id = `deviceId#timestamp`.
  `enqueueAlert`: single group `ALERTS`, dedup id = alertId.

**Lambda consumer** (`lambda/rule_engine/handler.py`)

- Returns `{"batchItemFailures": [...]}` (needs `ReportBatchItemFailures` on the event
  source mapping; `scripts/setup-rule-engine-trigger.ps1` sets it). Only records that
  failed for a transient reason are retried; malformed records are counted and dropped.
- FIFO order: once a record in group G fails, every later record of G in that batch is
  returned as failed **without being processed**, so G is retried in its original order.
  Other groups continue.
- Duplicate notifications: DynamoDB conditional put on `machine#sensor#severity`
  (`attribute_not_exists OR expires_at < now`), window 600 s by default. A redelivered
  record finds the key and is suppressed.
- If SNS publish fails after the dedup claim, the claim is deleted before the error
  propagates. Without that, the retry would be suppressed by its own failed attempt and
  the alert would be lost for the whole window.
- If persisting the alert fails after a successful publish, the record is **not** retried
  (operators were notified; a retry would be suppressed or duplicate the page). It is
  counted in `persist_failures` and logged. Trade-off: notification over bookkeeping.

**Spring poller** (`SqsService.pollQueue`, every 10 s, 10 messages, visibility 30 s)

- Malformed -> deleted (poison). Ingest failure -> not deleted, retried, then DLQ.
- Same FIFO group halt as the Lambda.
- Recently ingested message ids (bounded set, 10k) are skipped; this covers the
  "ingested but delete call failed" redelivery on the same instance.
- Alert records on the queue (`alertId` present) are not re-ingested as telemetry;
  doing so would raise a fresh alert for the same reading and loop.

## 4. What breaks if you run two Spring instances?

- The processed-message-id set and the Redis-less fallbacks are per instance, so a
  redelivery landing on the other instance would be ingested again. The fix would be a
  shared idempotency store (DynamoDB conditional put on messageId, like the Lambda dedup).
- The Lambda path has no such issue: its dedup state lives in DynamoDB.

## 5. Scaling

- Lambda + FIFO: one in-flight batch per message group, so parallelism equals the number
  of active machines (group = machine_id). Hot machine -> serialised, which is what we
  want for ordered evaluation.
- `enqueueAlert` uses a single group `ALERTS`, which serialises alert records. Fine for
  alert volumes; for high volume use group = deviceId.
- The Spring advisory pool is deliberately small; overload degrades the advisory, not alerting.
- History goes to S3 + Athena (partitioned, ADR-004); DynamoDB holds recent events.
  `SensorContextEnricher` can call Athena on the hot path, which is exactly why the
  advisory is time-boxed.

## 6. Edge offline behaviour

- Normaliser rejects payloads without machine id / type / numeric finite value; naive ISO
  timestamps are treated as UTC.
- Every event is written to SQLite (WAL) first; the forwarder drains 10 at a time and
  marks only the successfully sent ids as replayed.
- While the cloud is unreachable the local rule engine evaluates the same `rules.json` as
  the Lambda and appends alerts to `edge-alerts.jsonl` (no OT write path, ADR-002).
- `purge_old` deletes only replayed events older than the window; unreplayed events are
  kept regardless of age, so a long outage grows the file rather than losing data.

## 7. Security

- HTTP Basic, stateless, one in-memory user (`ROLE_OPERATOR`). All endpoints except
  `/api/v1/health` and `/api/platform/status` require authentication
  (`SensorControllerSecurityTest`, `AlertWorkflowControllerTest`).
- CSRF disabled because there is no cookie session (stateless Basic auth API).
- Startup guard: blank password refuses to start; the default `changeme` only starts in
  `demo` / `local` environments.
- Advisory review is a state machine: `DRAFT -> REVIEWED -> APPROVED`, `DRAFT|REVIEWED -> REJECTED`.
  Unknown alert -> 404, illegal step -> 409 (ProblemDetail).
- Gap: no role separation (an operator can approve their own review). A next step would be
  a `REVIEWER` role and a check that approver != reviewer.

## 8. Known gaps (honest list)

- Two rule sources: Spring `ThresholdConfig` (dashboard / demo ingest path) and Lambda
  `rules.json` (authoritative per ADR-001) use different thresholds, e.g. `GAS_LEAK`.
  A single rulepack shared by both would remove the drift.
- In the Spring path the event is saved before the alert is published; if DynamoDB is
  down the request fails and no alert is sent from that path (the Lambda path is separate).
- Lambda alert ids are `machine:sensor:epochSecond`; uniqueness relies on the dedup window.
- Persisted Lambda alerts use `generated_at` as the sort key, so a retried persist would
  create a second row rather than overwrite.

## 9. How it is tested

- `mvn -B verify`: unit tests (Mockito, no Spring context) for thresholds, scoring,
  advisory wrapper, ingest orchestration, SQS/SNS services; WebMvc slice tests for
  security and the review workflow; one full-context smoke test with mocked AWS clients.
  JaCoCo report in `target/site/jacoco`.
- `python3 -I -m unittest discover -s tests/python -t tests/python`: Lambda handler and
  edge agent and ops control Lambda with in-memory stand-ins for S3, SNS, DynamoDB, SQS,
  EC2 and SSM (no boto3 needed).
- CI runs both on every push / PR without secrets.
