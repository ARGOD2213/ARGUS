# ARGUS - Event-Driven Industrial IoT Monitoring Platform

ARGUS watches sensors on industrial machines (compressors, pumps, reformers, NH3 zones),
raises alerts when readings cross safety limits, and gives operators dashboards to acknowledge,
review and hand over those alerts. It is a decision-support (advisory) system: it never writes
back to plant control systems (ADR-002).

This README is a knowledge-transfer (KT) document. It explains what each part does, how a
request flows through the code, and the questions an interviewer is likely to ask about it.
Short Q&A versions live in [`docs/INTERVIEW-NOTES.md`](docs/INTERVIEW-NOTES.md).
Common interview questions answered from this code, with exact class, function and test names: [`docs/INTERVIEW-QA.md`](docs/INTERVIEW-QA.md).

---

## 1. What it is and the tech used

There are **two alert paths** that share one DynamoDB table:

1. **Event pipeline (main path, ADR-001):** edge PC -> SQS FIFO -> AWS Lambda rule engine -> SNS + DynamoDB.
2. **Spring Boot API:** `POST /api/v1/sensor/ingest` evaluates thresholds itself, adds a local
   predictive "advisory", stores the reading and sends alerts. After an alert is sent it can ask
   Gemini for a short operator note (section 6.7). It also serves all dashboards
   and the operator workflows (acknowledge, review/approve, handover, timeline).

| Area | Technology | Where |
|---|---|---|
| API | Java 17, Spring Boot 3.2 (Web, Validation, Security, Cache, Scheduling) | `src/main/java/com/mahindra/iot` |
| Security | Spring Security, HTTP Basic, stateless, one in-memory user (role `OPERATOR`) | `config/SecurityConfig` |
| Main store | DynamoDB table `iot-sensor-events` (AWS SDK v2, enhanced + low-level client) | `repository/SensorEventRepository` |
| Messaging | SQS FIFO `iot-events.fifo` + DLQ `iot-events-dlq.fifo`, SNS topic `iot-alerts` | `service/SqsService`, `service/SnsAlertService` |
| Rule engine | Python 3 AWS Lambda, rules in S3 (`config/rules.json`), dedup table `argodreign-dedup` | `lambda/rule_engine/handler.py` |
| Edge | Python agent: MQTT -> SQLite ring buffer -> SQS | `edge/agent` |
| History | S3 + Athena (`argodreign_analytics.sensor_events_partitioned`) | `service/AthenaAnalyticsService` |
| Documents | S3 (handover notes, predictive-analysis cache, rules file) | `ShiftHandoverService`, `PredictiveAnalysisCacheService` |
| Read cache | Caffeine (default) per instance, 5 min TTL; Redis optional for the live feed | `config/CacheConfig`, `SensorEventService` |
| "AI" | Local in-process models for the risk score; optional Gemini note (REST `generateContent`) for alerts, off without `GEMINI_API_KEY` | `PredictiveAnalysisService`, `LocalPredictiveIntelligenceService`, `GeminiAdvisoryClient` |
| Weather | OpenWeather HTTP API, synthetic fallback when no key | `service/WeatherService` |
| Ops | Ops Lambda (start/stop the EC2 host from a phone page) | `lambda/ops_control/handler.py` |
| Tests | JUnit 5, Mockito, AssertJ, Spring MockMvc, Testcontainers (LocalStack), Python `unittest` | `src/test`, `tests/python` |

MySQL/JPA dependencies are still in `pom.xml`, but `DataSourceAutoConfiguration` and
`HibernateJpaAutoConfiguration` are excluded in `application.properties`; nothing uses MySQL.

---

## 2. Architecture

```mermaid
flowchart LR
    subgraph Edge["Edge PC (edge/agent)"]
        MQTT[MQTT sensors] --> N[normaliser.normalise] --> RB[(SQLite ring buffer)]
        RB --> F[SqsForwarder]
        N -. cloud down .-> LR[LocalRules -> JSONL log]
        HB[HealthBeacon]
    end
    F -->|send_message_batch<br/>group = machine_id<br/>dedup id = sha256 of body| Q[[SQS iot-events.fifo]]
    Q -->|batch of 10,<br/>ReportBatchItemFailures| L[Lambda rule engine]
    Q -. after maxReceiveCount .-> DLQ[[iot-events-dlq.fifo]]
    S3R[(S3 config/rules.json)] --> L
    L -->|conditional put| D[(DynamoDB argodreign-dedup)]
    L --> SNS[[SNS iot-alerts]]
    L -->|alert row| E[(DynamoDB iot-sensor-events)]
    HB --> SNS
    HB --> E

    UI[Dashboards / curl] -->|HTTP Basic| API[Spring Boot controllers]
    API --> SVC[SensorEventService<br/>+ other services]
    SVC --> T[ThresholdConfig]
    SVC --> W[AiAdvisoryWrapper.runGuarded]
    W --> P[PredictiveAnalysisService<br/>local model / S3 cache / rules]
    SVC -->|after the alert is sent| WG[AiAdvisoryWrapper.runGeminiAdvisory]
    WG --> GC[GeminiAdvisoryClient]
    GC -->|HTTPS generateContent| GEM[(Gemini API)]
    SVC --> E
    SVC --> SNS
    SVC -->|alert copy| Q
    Q -. "pollQueue every 10 s<br/>(same queue, see section 8)" .-> SVC
    API --> ATH[(Athena over S3)]
    API --> S3N[(S3 handover notes)]
```

**Edge agent (`edge/agent`).** `main.on_mqtt_message` parses each MQTT message, `normaliser.normalise`
turns it into one snake_case shape (`machine_id`, `sensor_type`, `sensor_value`, `timestamp`...),
and `RingBuffer.write` stores it in SQLite (WAL mode, 4 hours kept, unsent rows never purged).
`SqsForwarder.drain_once` sends up to 10 unsent rows every 5 s with `send_message_batch` and marks
only the successful ones as replayed. While the cloud is unreachable, `LocalRules.evaluate` checks
the same `rules.json` locally and writes alerts to a JSONL file. `HealthBeacon` sends a heartbeat to
SNS and a heartbeat row to DynamoDB every 60 s.

**SQS FIFO.** One message group per machine (`message_group_id` = `machine_id`, max 128 chars,
`"default"` if empty), so readings of one machine are processed in order while different machines
run in parallel. The dedup id is a SHA-256 of the sorted JSON body, so a resend of the same buffered
reading inside SQS's 5-minute window is dropped. Messages that keep failing go to the DLQ after the
redrive `maxReceiveCount` (5 in `scripts/bootstrap-aws.sh`).

**Lambda rule engine (`lambda/rule_engine/handler.py`).** `lambda_handler` loads the rule pack
(cached 5 min, last good copy kept if S3 fails), then for each record: parse -> canonicalise
(accepts edge snake_case and API camelCase) -> match rules -> pick the highest severity -> skip if
below `publish_min_severity` (WARNING) -> claim a dedup key in DynamoDB -> publish to SNS -> write an
alert row into `iot-sensor-events`. It returns `batchItemFailures` so only failed records are retried.

**Spring Boot API.** Controllers are thin; services hold the logic. The main write path is
`SensorController.ingestEvent -> SensorEventService.ingestEvent`. Everything else reads the same
DynamoDB table, S3 or Athena, or returns demo data. Dashboards are static HTML in
`src/main/resources/static` (index, machine, intelligence, safety, plant, compliance, handover,
timeline, ops).

**SNS `iot-alerts`.** Fan-out to operators (email/SMS subscriptions). Both the Lambda and the Spring
API publish alerts to it. Escalations and edge heartbeats also go there.

**DynamoDB `iot-sensor-events`.** One table for readings, alerts, acknowledgement audit rows,
advisory review state and edge heartbeats (section 4).

**S3 + Athena.** Bulk historical data is uploaded to S3 as date-partitioned files and queried with
Athena for trends and OEE. S3 also holds the rule pack, the predictive-analysis cache and handover notes.

---

## 3. Project tree

```
argus/
├── pom.xml                          Spring Boot 3.2, AWS SDK v2, Caffeine, Testcontainers
├── docker-compose.yml               app + redis (+ unused mysql)
├── src/main/java/com/mahindra/iot/
│   ├── IotAlertEngineApplication    @EnableScheduling
│   ├── config/                      SecurityConfig, CacheConfig, ThresholdConfig, AWS clients
│   ├── controller/                  12 REST controllers + ApiExceptionHandler (ProblemDetail)
│   ├── dto/SensorIngestRequest      validated ingest body
│   ├── enums/SensorType             sensor categories and default units
│   ├── model/                       SensorEvent (DynamoDB bean), Alert
│   ├── repository/SensorEventRepository   DynamoDB access for iot-sensor-events
│   ├── service/                     business logic (ingest, alerts, ack, advisory, ops, safety)
│   │   └── GeminiAdvisoryClient     REST call to Gemini generateContent (RestClient, key from env)
│   └── util/AiAdvisoryWrapper       time-boxed, validated advisory runner (local model + Gemini note) + labels
├── src/main/resources/
│   ├── application.properties
│   ├── ml/                          bundled reference profiles for the local models
│   └── static/                      dashboards (HTML/JS)
├── src/test/java/...                JUnit 5 tests (section 7)
├── lambda/
│   ├── rule_engine/handler.py       SQS -> rules -> dedup -> SNS + DynamoDB
│   ├── rule_engine/config/rules.json
│   ├── ops_control/handler.py       phone start/stop of the EC2 host
│   └── lambda_function.py           CSV-in-S3 -> SQS simulator
├── edge/agent/                      main, normaliser, ring_buffer, sqs_forwarder, local_rules, health_beacon
├── tests/python/                    unittest suites for Lambda + edge + ops Lambda
├── scripts/                         AWS setup / deploy helpers (bash, PowerShell)
└── docs/                            ADRs, SIL register, interview notes, runbooks
```

---

## 4. Database

### DynamoDB `iot-sensor-events`

| Key | Attribute | Why |
|---|---|---|
| Partition key | `deviceId` (S) | All rows of one machine live together, so "history of device X" is one `Query`. |
| Sort key | `timestamp` (S, ISO-8601 UTC) | ISO strings sort by time, so a time window is a key range (`timestamp >= :from`). |

There are **no secondary indexes**. DynamoDB has no unique constraints beyond the primary key;
uniqueness and "only once" rules are done with conditional writes (below).

Row types in the same table:

| Row type | How to recognise it | Written by |
|---|---|---|
| Reading | no `alertId` | `SensorEventService.ingestEvent` (Spring) |
| Alert (Spring) | `alertId` = random UUID, `status` WARNING/CRITICAL | `SensorEventService.fireAlert` (same row as the reading, saved a second time) |
| Alert (Lambda) | `alertId` = `machine:sensor:epochSeconds`, `sensorCategory` = `RuleEngine` | `handler._persist_alert` |
| Acknowledgement state | `ackStatus`, `acknowledgedBy`, `acknowledgedAt` on the alert row | `AlertAcknowledgementService.acknowledge` (conditional update) |
| Acknowledgement audit | `recordType` = `ALERT_ACKNOWLEDGEMENT`, `alertId` = `ack#<id>`, `timestamp` = ack time, `ttl` 90 days | `AlertAcknowledgementService` |
| Gemini operator note | `geminiAdvisory`, `geminiAdvisoryStatus` (AVAILABLE/UNAVAILABLE/SKIPPED), `geminiAdvisoryReason` on the alert row | `SensorEventService.fireAlert` (saved by the second save) |
| Advisory review state | `aiReviewStatus` DRAFT/REVIEWED/APPROVED/REJECTED, `aiReviewedBy`, `aiReviewNote` | `AdvisoryWorkflowService` (conditional put) |
| Edge heartbeat | `sensorType` = `EDGE_HEARTBEAT`, `alertId` = `edge_heartbeat#...` | `edge/agent/health_beacon.py` |

How duplicates and races are handled at the database level:

* **Acknowledge** uses `UpdateItem` with `attribute_not_exists(ackStatus)` on the alert row. Two
  operators clicking at the same time: DynamoDB applies exactly one; the loser gets
  `ConditionalCheckFailedException`, reads the row with a consistent read and returns the winner.
* **Advisory review** uses a conditional `PutItem` (`aiReviewStatus = :expected`, or
  `attribute_not_exists(aiReviewStatus)` for DRAFT). A stale second reviewer gets HTTP 409 instead
  of silently overwriting (optimistic locking on the status field).
* **Lambda dedup** uses a separate table (below) with a conditional put.
* **Readings** are plain `PutItem` (upsert). The key is `deviceId` + server time, so the Spring
  ingest has **no idempotency key**: a client retry creates a second row (section 8).

### DynamoDB `argodreign-dedup` (Lambda only)

| Key | TTL attribute | Other attributes |
|---|---|---|
| `dedup_key` (S) = `machine#SENSOR#SEVERITY` | `expires_at` (epoch seconds) | `created_at` |

The Lambda claims a key with `attribute_not_exists(dedup_key) OR expires_at < :now`: one alert per
machine + sensor + severity per window (600 s). The `expires_at < :now` part lets an expired claim be
reused at once, because DynamoDB TTL deletion can lag by hours.

### S3 and Athena

* `config/rules.json` - Lambda rule pack.
* `predictive-analysis-cache/...` - last advisory per machine (30 min TTL), used when the model fails.
* `handover/{date}/note_{epoch}_{random}.json` - operator handover notes.
* Athena table `sensor_events_partitioned` (date partitions) - bulk history for trends and OEE.

---

## 5. API walkthrough (every endpoint)

Common rules for all endpoints:

* **Security:** HTTP Basic, stateless (no session; CSRF is off because no cookies are used).
  Public: `GET /api/v1/health` and `GET /api/platform/status`. Everything else needs the one
  configured user (`ARGUS_DASHBOARD_USER` / `ARGUS_DASHBOARD_PASS`, role `OPERATOR`).
  No credentials or a wrong password -> **401**. There is only one role, so no endpoint returns **403**.
  The app refuses to start with a blank password, or with `changeme` outside `demo`/`local`.
* **Errors:** `ApiExceptionHandler` returns RFC 7807 `ProblemDetail`: 400 for bean validation and
  malformed JSON, 404 for an unknown advisory, 409 for a forbidden review step or a lost review race.
* **Caching:** `@Cacheable` results live 5 minutes in Caffeine **per instance**. Every ingest clears
  the reading-dependent caches (`@CacheEvict(allEntries = true)` on `ingestEvent`).

### 5.1 SensorController (`/api/v1`)

#### POST /api/v1/sensor/ingest
Role: OPERATOR. Request:
```json
{ "deviceId": "COMP-01", "sensorType": "VIBRATION", "value": 12.5, "unit": "mm/s",
  "location": "COMPRESSOR", "skipAiAnalysis": false, "skipWeatherCorrelation": true }
```
Response 201:
```json
{ "message": "Event ingested successfully", "deviceId": "COMP-01", "timestamp": "2026-12-15T06:00:00.123Z",
  "sensorType": "VIBRATION", "value": 12.5, "status": "CRITICAL", "alertFired": true,
  "aiRiskScore": 82, "alertPrecisionScore": 91, "alertActionability": "HIGH",
  "primaryFailureMode": "...", "weatherNote": "N/A", "analysisSource": "LOCAL_ML_PUBLIC_SAMPLE_BLEND",
  "aiAdvisory": { "label": "AI ADVISORY", "notice": "Not a control action", "...": "..." } }
```
Flow: `SensorController.ingestEvent()` -> `SensorEventService.ingestEvent()` ->
`ThresholdConfig.evaluate()`, `AiAdvisoryWrapper.runGuarded()`, `SensorEventRepository.save()` ->
DynamoDB `iot-sensor-events`; alerts via `SnsAlertService.publishAlert()` and `SqsService.enqueueAlert()`.

1. `@Valid` checks `deviceId`, `sensorType` (not blank) and `value` (not null) -> 400 ProblemDetail if missing.
2. `ThresholdConfig.evaluate(type, value)` gives the **final** verdict NORMAL/WARNING/CRITICAL
   (high-is-bad, low-is-bad and binary sensors; unknown sensor types effectively never alert).
3. `buildEvent()` fills unit, category, location, facility and both thresholds; timestamp = server time.
4. `WeatherCorrelationService.enrich()` adds weather context unless `skipWeatherCorrelation`.
5. `runAdvisory()` -> `AiAdvisoryWrapper.runGuarded(event, PredictiveAnalysisService::analyze, 2 s, pool)`.
   The model works on a **copy**; only validated advisory fields are copied back. Failure ->
   advisory `UNAVAILABLE` with reason `ERROR`/`TIMEOUT`/`INVALID_OUTPUT`/`OVERLOADED`; the verdict is unchanged.
6. `repository.save(event)` - required. If DynamoDB throws, the request fails with 500 **before** any alert is sent.
7. `cacheLiveEvent()` - in-memory list (50) and, if Redis is there, `LPUSH` + `LTRIM`.
8. WARNING/CRITICAL -> `fireAlert()`: build the `Alert` (threshold shown = the limit actually crossed),
   `SnsAlertService.publishAlert()` and `SqsService.enqueueAlert()` (both return `SNS_FAILED`/`SQS_FAILED`
   instead of throwing), `AdvisoryWorkflowService.initializeDraftEvidence()` (review status DRAFT),
   then `addGeminiAdvisory()` (the Gemini operator note, section 6.7 - only now, after the alert is out),
   second `save()` with the alert ids and the note (best-effort: logged, not thrown), `cacheAlert()`.

Interview angles:
* *Duplicates / idempotency:* no idempotency key; each call is a new row (new timestamp) and each
  breaching reading sends a new alert (no cooldown on the Spring path). Fix: client `eventId` + conditional put.
* *Why save before alerting?* So we never alert about a reading we failed to store; a client retry
  after a 500 is safe. *Why is the second save best-effort?* The alert is already sent; a 500 there
  would make the client retry and send a second alert.
* *Model down / slow:* the alert still goes out; the bounded pool (2-4 threads, queue 64) rejects
  extra work as `OVERLOADED` instead of piling up threads.
* *Gemini down / slow / no key:* the alert was already published before Gemini is called; the note
  is just marked `UNAVAILABLE` (reason `DISABLED`, `TIMEOUT`, `ERROR: ...`, `INVALID_OUTPUT: ...`,
  `OVERLOADED`). It can add up to the Gemini budget (3 s) to the response time of an alerting request.
* *Transactions:* none. DynamoDB, SNS and SQS are separate systems; ordering plus best-effort
  markers replace a distributed transaction.
* *Caching:* all reading-based caches are cleared after each ingest.

#### GET /api/v1/dashboard/live
Last 50 readings, newest first. Flow: `SensorController.getLiveDashboard()` ->
`SensorEventService.getLiveDashboard()` (`@Cacheable("live-dashboard")`) -> Redis list
`live:events`, or the in-memory copy if Redis is down. *Angle:* the in-memory copy is per instance.

#### GET /api/v1/dashboard/overview
Counts by status, average risk, top 5 sensor types, latest 10 events, advisory approval counts.
Flow: `DashboardService.getOverview()` -> `SensorEventService.getLiveDashboard()` +
`getAlertHistory()` + `AdvisoryWorkflowService.getApprovalSummary()` (full table scan via
`SensorEventRepository.findAll()`, not cached). *Angle:* fine at demo volume; at scale use a counter
table or an index.

#### GET /api/v1/alerts/history
Latest alert per device. Flow: `SensorEventService.getAlertHistory()` (`@Cacheable("alert-history")`)
-> Redis hash `alerts:latest`, or the in-memory map.

#### GET /api/v1/device/{deviceId}/history
All rows of one device, oldest first. Flow: `SensorEventService.getDeviceHistory()` ->
`SensorEventRepository.findByDeviceId()` -> DynamoDB `Query` on `deviceId` (empty list if DynamoDB
fails). *Angle:* no paging or limit on the API yet.

#### GET /api/v1/device/{deviceId}/stats
```json
{ "deviceId": "COMP-01", "totalEvents": 120, "warnings": 9, "criticals": 3,
  "averageValue": 5.2, "latestEvent": "2026-12-15T06:00:00Z" }
```
Flow: `SensorEventService.getDeviceStats()` (`@Cacheable("device-stats", key = deviceId)`) ->
`findByDeviceId()`. Only reading rows count (acknowledgement audit rows and rows without a value are
skipped); `latestEvent` is the newest timestamp.

#### GET /api/v1/device/{deviceId}/prediction?forecastSteps=6
Short trend forecast and estimated time to the critical limit. Flow:
`PredictiveMaintenanceService.predict()` -> `findByDeviceId()` + `ThresholdConfig`. In-process maths only.

#### GET /api/v1/health
Public. `{"status":"UP","service":"ARGODREIGN IoT Alert Engine","version":"2.0.0"}`. Checks no dependencies.

#### GET /api/v1/weather/current?lat=17.385&lon=78.4867
Temperature, humidity, wind, WBGT and work/rest band. Flow: `WeatherService.getWeather()`
(`@Cacheable("weather")`) -> OpenWeather; without an API key or on error -> synthetic values with
`"source":"SYNTHETIC_FALLBACK"`.

### 5.2 AlertWorkflowController (`/api/v1/alerts`)

#### POST /api/v1/alerts/{alertId}/acknowledge
Request `{"operatorId":"op-7","note":"on my way"}`. Response 200:
```json
{ "alertId": "a1b2", "status": "ACKNOWLEDGED", "acknowledgedBy": "op-7",
  "acknowledgedAt": "2026-12-15T06:01:00Z", "note": "on my way" }
```
Flow: `AlertWorkflowController.acknowledge()` -> `AlertAcknowledgementService.acknowledge()` ->
DynamoDB `Scan` (paged), `UpdateItem`, `GetItem`, `PutItem` on `iot-sensor-events`.

1. `findAlertEvent()` scans for the alert row and follows `LastEvaluatedKey` across pages
   (DynamoDB applies `Limit` before the filter, so one page can miss it). Not found -> 404.
2. The row already has `ackStatus` -> return the existing acknowledgement (idempotent, nothing written).
3. Conditional `UpdateItem`: `SET ackStatus, acknowledgedBy, acknowledgedAt, operatorNote`
   only if `attribute_not_exists(ackStatus)`.
4. Lost the race (`ConditionalCheckFailedException`) -> consistent `GetItem`, return the winner.
5. The winner writes one audit row (`recordType = ALERT_ACKNOWLEDGEMENT`, 90-day TTL).

Angles: *idempotency* (a retry returns the same result), *concurrency* (atomic condition inside
DynamoDB, proven by `AlertAcknowledgementDynamoDbTest` with 8 threads), *transactions* (alert update
and audit row are two writes; if the audit write fails, the acknowledgement still stands),
*scale* (finding the row is a scan; a GSI on `alertId` would make it one read).

#### GET /api/v1/alerts/unacknowledged
CRITICAL alert rows without `ackStatus` (and without a legacy audit row). Flow:
`AlertAcknowledgementService.getUnacknowledged()` -> paged filtered `Scan`.

#### POST /api/v1/alerts/{alertId}/escalate
Request `{"machineId":"COMP-01","sensorType":"VIBRATION","value":"12.5"}`. Response
`{"alertId":"...","action":"ESCALATED","message":"Escalation notification sent via SNS"}`.
Flow: `AlertAcknowledgementService.escalate()` -> `SnsClient.publish()`. Angles: it does not check
that the alert exists or is still unacknowledged, every call sends another SNS message (not
idempotent), and an SNS error returns 500.

#### GET /api/v1/alerts/{alertId}/ack-status
`{"alertId":"...","acknowledged":true}`. Flow: `AlertAcknowledgementService.isAcknowledged()` ->
`ackStatus` on the alert row, else a legacy audit row (paged scans).

#### POST /api/v1/alerts/{alertId}/review | /approve | /reject
Request `{"reviewer":"shift-lead","note":"checked on site"}`. Response 200:
```json
{ "alertId": "a1b2", "reviewStatus": "REVIEWED", "reviewedBy": "shift-lead",
  "reviewedAt": "2026-12-15T06:02:00Z", "reviewNote": "checked on site", "evidenceId": "evidence-..." }
```
State machine: `DRAFT -> REVIEWED -> APPROVED`; `reject` is allowed from DRAFT or REVIEWED.
Flow: `AlertWorkflowController.review()` -> `AdvisoryWorkflowService.review()` ->
`SensorEventRepository.findByAlertId()` (scan) -> `requireCurrentState()` -> `persistDecision()` ->
`SensorEventRepository.saveIfReviewStatus()` (conditional `PutItem`).
Unknown alert -> 404; step not allowed (e.g. approve a DRAFT) -> 409; another reviewer changed the
status between our read and our write -> 409 "changed by another reviewer". Angle: optimistic
concurrency on the status field, the same idea as a JPA `@Version` column.

#### GET /api/v1/alerts/{alertId}/evidence and GET /api/v1/alerts/evidence
Evidence record of one advisory (input tags, rule/model version, review state) or the newest 25.
Flow: `AdvisoryWorkflowService.getEvidence()` / `getRecentEvidence()` -> `findByAlertId()` / `findAll()`.

### 5.3 OperationsController (`/api`)

| Endpoint | Role | Flow | Notes |
|---|---|---|---|
| `GET /api/platform/status` | public | `PlatformStatusService.getPlatformStatus()` (`@Cacheable("platform-status")`) -> `findAll()` + `getDlqStatus()` + Athena config | Rule-engine mode, DLQ depth, counts. Public so the phone page can poll it. |
| `GET /api/admin/dlq-status` | OPERATOR | `PlatformStatusService.getDlqStatus()` (`@Cacheable("dlq-status")`) -> SQS `GetQueueAttributes` | Visible / in-flight DLQ messages. |
| `GET /api/machines` | OPERATOR | `MachineOpsService.getMachines()` (`@Cacheable("machines-list")`) -> `findAll()` | Latest status per machine. |
| `GET /api/machines/{id}/alerts?limit=10` | OPERATOR | `MachineOpsService.getMachineAlerts()` -> `findByDeviceId()` | Newest alerts of one machine. |
| `GET /api/machines/{id}/trend?hours=24` | OPERATOR | `MachineOpsService.getMachineTrend()` -> `AthenaAnalyticsService.queryMachineTrend()`, fallback `findByDeviceId()` | Athena first (history), DynamoDB if Athena is off, empty or failing. |
| `GET /api/kpi/oee/{machineId}?hours=24` | OPERATOR | `MachineOpsService.getMachineOee()` -> `AthenaAnalyticsService.queryMachineOee()`, fallback DynamoDB | OEE estimate. |

Angles: Athena queries take seconds and cost per byte scanned, so results are cached and the API
falls back to DynamoDB; DLQ depth is the main "is the pipeline healthy" signal.

### 5.4 MachineIntelligenceController (`/api/v1/intelligence`)

| Endpoint | Flow | Returns |
|---|---|---|
| `GET /{machineId}/summary` | `LocalPredictiveIntelligenceService.analyzeMachine()` -> `findByDeviceId()` | Named local model scores (similarity, trajectory breach, maintenance debt...). |
| `GET /{machineId}/deep-dive` | `AdvancedMachineIntelligenceService.deepDive()` | Drift, cascade stress, recovery stability, alert precision. |
| `POST /chat` `{"machineId":"COMP-01","question":"why is it hot?"}` | `AdvancedMachineIntelligenceService.answerQuestion()` | Answer built from the local scores with templates (no LLM). |
| `GET /fleet-watchlist` | `AdvancedMachineIntelligenceService.fleetWatchlist()` -> `findAll()` | Machines ranked by risk. |
| `GET /sources` | inline in the controller | Model list and the note "No paid inference API calls". |

### 5.5 SafetyController (`/api/v1/safety`)

| Endpoint | Flow | Data |
|---|---|---|
| `GET /nh3-zones` | `WeatherService.getWeather()` + `getNh3DispersionDirection()` | Hard-coded zone ppm values + live or synthetic wind direction. |
| `GET /fatigue` | `FatigueAssessmentService.assess()` + `WorkerExposureService` | Five demo workers with fatigue score and NH3 exposure. |
| `GET /ptw` | inline | Static permit-to-work table. |
| `GET /fatigue-score?shiftHours=&consecutiveDays=&currentHour=&hoursSinceLastSleep=` | `FatigueAssessmentService.assess()` | FAID-lite score; a missing parameter -> 400. |

### 5.6 ComplianceController

| Endpoint | Data source |
|---|---|
| `GET /api/v1/compliance/ocs-score`, `/summary`, `/sprint8-readiness`, `/inspections`, `/environment` | Static demo values. |
| `POST /api/compliance/form7` | `AdvisoryWorkflowService.getApprovalSummary()` (status DRAFT while advisories still need review). |
| `GET /api/compliance/monthly-report` | Static CSV (`text/plain`). |
| `GET /api/v1/compliance/report?month=current` (old path `/report` still works) | Demo KPIs + live advisory approval counts. |
| `GET /api/v1/compliance/sil-status` (old path `/sil-status` still works) | Static SIL register summary. |

### 5.7 Other controllers

| Endpoint | Flow | Notes |
|---|---|---|
| `GET /api/v1/cems/current` | `CemsService.getCurrentReadings()` | Synthetic stack-emission readings vs CPCB limits. `@CrossOrigin("*")`. |
| `GET /api/v1/sensor/health/{machineId}` | `SensorHealthMonitor.getMachineHealth()` -> `findByDeviceId()` | GOOD / SUSPECT (e.g. flatline) / BAD per sensor; synthetic snapshot when there is no data. |
| `GET /api/v1/handover/summary?shiftHours=8` | `ShiftHandoverService.generateSummary()` -> paged filtered `Scan` | Alert counts for the shift; acknowledged = `ackStatus` on the row, else legacy lookup. `shiftHours` outside 1-24 -> 8. |
| `POST /api/v1/handover/note` `{"operatorId":"OP-01","note":"..."}` | `ShiftHandoverService.saveNote()` -> S3 `PutObject` | Blank note -> 400. Stored as escaped JSON; random key suffix so two notes in the same second never overwrite each other. |
| `GET /api/v1/handover/notes?date=YYYY-MM-DD` | `ShiftHandoverService.getNotes()` -> S3 list + get | First 1,000 keys of that day. |
| `GET /api/v1/timeline?machineId=COMP-01&hours=24` | `TimelineService.buildTimeline()` -> paged DynamoDB `Query` (`deviceId = :mid AND timestamp >= :from`) | Alerts, advisory notes and acknowledgements in time order. Blank `machineId` -> 400; `hours` outside 1-72 -> 24. |
| `GET /api/v1/zones/risk` | `ZoneRiskScoringService.scorePlant()` | Hard-coded zone inputs. |
| `GET /api/v1/zones/risk/{zone}?wbgt=&nh3Ppm=&activeCritical=&activeWarning=` | `ZoneRiskScoringService.scoreZone()` | Scores the given inputs. |

### 5.8 Background jobs (no HTTP endpoint)

* `SqsService.pollQueue()` - every 10 s, long-polls `aws.sqs.queue.url` (up to 10 messages) and
  ingests camelCase telemetry (e.g. from `lambda/lambda_function.py`) through
  `SensorEventService.ingestEvent()`. See 6.1 and section 8.
* `SensorSimulatorService.simulate()` - every 30 s, only when `simulator.enabled=true`.

---

## 6. Cross-cutting topics

### 6.1 Event pipeline end to end (edge -> SQS FIFO -> Lambda -> SNS / DynamoDB / S3 / Athena)

1. A sensor publishes MQTT -> `on_mqtt_message` -> `normalise` -> `RingBuffer.write` (stored durably first).
2. `SqsForwarder.drain_once` reads unsent rows in insertion order and calls `send_message_batch`
   with `MessageGroupId = machine_id` and `MessageDeduplicationId = sha256(body)`.
3. SQS invokes the Lambda with up to 10 records (`ReportBatchItemFailures` enabled by
   `scripts/setup-rule-engine-trigger.ps1`).
4. `lambda_handler` loads rules, processes records in order and returns `{"batchItemFailures": [...]}`.
5. A matching alert -> dedup claim -> `SNS.publish` -> `_persist_alert` writes the alert row into
   `iot-sensor-events`, where dashboards, acknowledge and review see it.
6. History: bulk sensor data is loaded into S3 separately (`scripts/upload-industrial-dump.ps1`,
   `scripts/setup-athena-partitioned.ps1`) and read by `AthenaAnalyticsService`. The Lambda does not
   store normal readings.

**FIFO ordering and message group ids.** Order is guaranteed only inside one message group. Group =
machine, so one machine's readings stay in order and machines do not block each other. When a
record fails, the Lambda also returns every later record **of the same group** in that batch as
failed, without processing it (`failed_groups`), so the retry keeps the original order. SQS also
does not deliver more messages of a group while one of its messages is in flight. The Spring poller
does the same with `blockedGroups`. The cost: one stuck message blocks its machine until it reaches the DLQ.

**Duplicate messages and dedup.** Three layers:
1. Edge: the same buffered reading gives the same SHA-256 dedup id, so SQS drops resends within
   5 minutes. After 5 minutes (long outage, replay) a duplicate can reach the Lambda.
2. Lambda: SQS is at-least-once even for FIFO (e.g. after a Lambda timeout), so `_dedup_pass` claims
   `machine#SENSOR#SEVERITY` in DynamoDB with a conditional put. The put is atomic, so two concurrent
   invocations cannot both publish. It also suppresses alert storms (one alert per 10 min per key).
3. Spring poller: remembers the last 10,000 message ids it ingested (per instance) and only deletes
   redeliveries. Messages with an `alertId` (its own alert copies) are ignored, never re-ingested.

**Retries, poison messages, partial batch failure.**
* Poison (body is not JSON / not an object): counted, logged and **dropped** (not returned),
  because a retry can never succeed and it would block the group.
* Transient error (SNS, dedup table, any other exception): the record id goes into
  `batchItemFailures`; SQS redelivers only those after the visibility timeout; after
  `maxReceiveCount` the message moves to the DLQ. `PlatformStatusService` reports DLQ depth and
  `scripts/setup-dlq-alarm.ps1` creates a CloudWatch alarm on it.
* If SNS fails after the dedup claim, `_dedup_release` deletes the claim so the retry is not
  suppressed by its own failed attempt.
* If SNS worked but the DynamoDB alert write failed, the record is **not** retried (operators were
  already notified; a retry would only be deduplicated). It is counted in `persist_failures`.

**What happens when a dependency is down.**

| Down | Lambda path | Spring path |
|---|---|---|
| DynamoDB (main table) | Alert already sent via SNS; row missing, counted in `persist_failures` | Ingest returns 500 before any alert; the client should retry. Reads return empty lists or 500. |
| DynamoDB (dedup table) | Exception -> record retried -> DLQ if it lasts. No alerts while it is down. | n/a |
| SNS | Dedup claim released, record retried, later DLQ | Logged, `snsMessageId = SNS_FAILED`, ingest still 201 |
| SQS | Edge keeps readings in SQLite, uses local rules, replays later in order | `enqueueAlert` returns `SQS_FAILED`; poller logs and tries again next tick |
| S3 rules file | Last good rule pack is kept; fails only if none was ever loaded | n/a |
| Redis | n/a | In-memory fallback for live feed and latest alerts (per instance) |
| Weather API | n/a | Synthetic weather, `SYNTHETIC_FALLBACK` |
| Local model | n/a | If it throws, hangs or returns garbage, `AiAdvisoryWrapper.runGuarded` marks the advisory `UNAVAILABLE`; the alert is unchanged. |
| Gemini API | n/a (the Lambda never calls Gemini) | Called only after the alert is published. Any failure marks the Gemini note `UNAVAILABLE` (section 6.7); the alert is unchanged. |

**The advisory wrapper (`util/AiAdvisoryWrapper`).** `runGuarded(event, model, budget, executor)`:
1. copies the event, so the model cannot change `status`, `value` or thresholds;
2. submits the model call to a bounded pool (`OVERLOADED` if full) and waits at most the budget
   (`TIMEOUT`; the worker thread is not interrupted, but it writes only to the copy);
3. `validate()` checks the result (risk score 0-100, known confidence level, non-blank summary,
   precision 0-100, finite model score) -> otherwise `INVALID_OUTPUT`;
4. copies only advisory fields back and returns `AVAILABLE`; it never throws.

`fromEvent()` always adds the labels "AI ADVISORY | Not a control action | Rule engine has final
authority" (ADR-003). Inside the model, `PredictiveAnalysisService.analyze()` falls back from the
local model to the S3 cache (`LOCAL_CACHE`) to simple rules (`RULE_BASED`).

`runGeminiAdvisory()` uses the same steps for the Gemini note (section 6.7); both share one private
helper, `callWithTimeBudget()`, so the timeout, error and pool-full handling is written once.

### 6.2 Two rule sets: Spring and Lambda thresholds differ

The Spring API uses `ThresholdConfig` (`>=` limits, by sensor type only). The Lambda uses
`rules.json` (`GT`/`LT`, optionally per machine class). They were written separately and **do not
agree**:

| Sensor | Spring `ThresholdConfig` (warning / critical) | Lambda `rules.json` |
|---|---|---|
| VIBRATION | 4.5 / 10.0 | Compressor > 7.1 CRITICAL; Pump > 4.5 WARNING |
| GAS_LEAK (NH3 ppm) | 500 / 1000 | > 25 CRITICAL |
| BEARING_TEMPERATURE | 70 / 90 | > 72 WARNING |
| TEMPERATURE | 35 / 50 | Reformer > 900, Reactor > 195 CRITICAL; Environmental > 38 WARNING |
| OIL_PRESSURE (low is bad) | 1.5 / 0.5 | Compressor < 5 CRITICAL |
| POWER_FACTOR (low is bad) | 0.85 / 0.70 | < 0.85 WARNING |

So the same reading can be CRITICAL on one path and NORMAL on the other (e.g. NH3 = 100 ppm).
The edge local rules read the Lambda's `rules.json`, so edge and Lambda agree. Fix: load one rule
pack (`rules.json`) in both places.

### 6.3 Concurrency and locking

* No locks on the request path; correctness comes from DynamoDB conditional writes
  (acknowledge, review, Lambda dedup).
* `SqsService.RecentMessageIds` is synchronized; the in-memory caches are concurrent collections.
* Advisory work runs on a bounded `ThreadPoolExecutor`, so a slow model cannot use up request threads.

### 6.4 Validation and errors

Bean validation on `SensorIngestRequest`; workflow endpoints take `Map<String,String>` bodies with
defaults (`operatorId` -> `UNKNOWN`). ProblemDetail for 400/404/409; anything unexpected is a 500.

### 6.5 Caching

Caffeine, 5 minutes, max 2,000 entries per cache, per instance (`CacheConfig`). Ingest clears
`live-dashboard`, `device-stats`, `alert-history`, `machines-list`, `machine-alerts`,
`machine-trends`, `kpi-oee`, `platform-status` and `dlq-status`. With two instances, the other
instance can serve data up to 5 minutes old.

### 6.6 Security summary

HTTP Basic (send it only over HTTPS), stateless, CSRF off because no cookies, `{noop}` in-memory
password from the environment, and a startup check against a blank or default password. The ops
Lambda compares its password in constant time. Swagger UI sits behind the same login.

### 6.7 Gemini operator advisory (live LLM call, optional)

**What it does.** For WARNING/CRITICAL readings on the Spring path, after the alert has been sent to
SNS and SQS, ARGUS asks Google Gemini for a short (max 3 sentences) note telling the operator what to
check first. The note is stored on the alert row and returned in `aiAdvisory.geminiAdvisory`. It never
changes the severity, the alert or the local risk score.

**Where the code is.**

| Piece | Class / method | Job |
|---|---|---|
| HTTP client | `service/GeminiAdvisoryClient.generateAdvisory()` | `POST {base-url}/v1beta/models/{model}:generateContent` with header `x-goog-api-key`, reads `candidates[0].content.parts[*].text` |
| Prompt | `GeminiAdvisoryClient.buildPrompt()` | Alert facts only: device, location, sensor, reading + unit, severity, both thresholds, local risk score and summary, weather note. Missing facts are left out. Tells the model the alert is already final. |
| Guard | `util/AiAdvisoryWrapper.runGeminiAdvisory()` | No key -> `DISABLED` without any request; otherwise copy of the event, bounded pool, time budget, `validateGeminiText()` |
| Caller | `SensorEventService.fireAlert()` -> `addGeminiAdvisory()` | Runs after `publishAlert()` / `enqueueAlert()`, before the second `save()` |
| Output | `AiAdvisoryWrapper.fromEvent()` | Adds `geminiAdvisory`, `geminiAdvisoryStatus`, `geminiAdvisoryReason` (`NOT_REQUESTED` for NORMAL readings and older rows) |

**Flow (one CRITICAL reading).**
1. `ThresholdConfig.evaluate()` -> CRITICAL (final). Local advisory runs, reading is saved.
2. `fireAlert()` publishes to SNS and SQS. **The alert is out at this point.**
3. `addGeminiAdvisory()`: if `skipAiAnalysis=true` -> note `SKIPPED`, no call.
4. `runGeminiAdvisory()`: if `GeminiAdvisoryClient.isEnabled()` is false (no key) -> `UNAVAILABLE` / `DISABLED`.
5. Otherwise the call runs on the advisory pool with a copy of the event; the wrapper waits at most
   `ai.gemini.timeout-ms` (3 s).
6. Text that is blank or longer than 1000 characters -> `INVALID_OUTPUT`. Good text -> `AVAILABLE`.
7. Second `save()` stores the alert ids and the note on the same row (no extra DynamoDB write).

**Configuration** (`application.properties`). The key is read only from the environment and is
never committed; `.env.example` has an empty `GEMINI_API_KEY=` line.

| Property | Env variable | Default |
|---|---|---|
| `ai.gemini.api-key` | `GEMINI_API_KEY` | empty -> disabled |
| `ai.gemini.model` | `GEMINI_MODEL` | `gemini-2.5-flash` |
| `ai.gemini.base-url` | `GEMINI_BASE_URL` | `https://generativelanguage.googleapis.com` |
| `ai.gemini.timeout-ms` | `GEMINI_TIMEOUT_MS` | `3000` (HTTP connect + read timeout, and the wrapper budget) |

**Failure handling.**

| What goes wrong | What the code does | Stored reason |
|---|---|---|
| No API key | No request is sent | `DISABLED` |
| HTTP 429 (quota) | `RestClient` throws `HttpClientErrorException.TooManyRequests` | `ERROR: TooManyRequests` |
| HTTP 500 | `HttpServerErrorException.InternalServerError` | `ERROR: InternalServerError` |
| Socket read timeout | `ResourceAccessException` | `ERROR: ResourceAccessException` |
| Answer slower than the budget | Wrapper stops waiting | `TIMEOUT` |
| Malformed JSON | Body conversion fails, `RestClientException` | `ERROR: ...` |
| JSON without text / text too long | Validation | `INVALID_OUTPUT: empty advisory` / `advisory too long` |
| Pool and queue full | `RejectedExecutionException` | `OVERLOADED` |

Why the HTTP read timeout as well as the wrapper budget? The wrapper only stops *waiting*; it cannot
stop a blocked HTTP read. The read timeout is what frees the pool thread, so a hanging Gemini cannot
slowly fill the pool.

**Interview angles.**
* *Why after the alert, not before?* An LLM call is slow and can fail; the alert must not wait for it.
  The cost: the HTTP response of an alerting ingest can take up to ~3 s longer.
* *Why not retry on 429/500?* The note is optional and time-boxed; a retry would only delay the
  response. The local advisory is still there.
* *Duplicates:* a client retry of the same reading creates a new row, a new alert and a new Gemini call
  (no idempotency key on ingest, section 8).
* *Security:* the key goes in a header, not the URL, so it does not appear in access logs; it is never logged.
* *Cost control:* only WARNING/CRITICAL readings call Gemini, never NORMAL ones, and
  `maxOutputTokens` is 200.

**Tests that prove it.** `GeminiAdvisoryClientTest` binds the `RestClient` to Spring's
`MockRestServiceServer`, so **the real Gemini API is never called in tests**: success (request
URL, key header and prompt facts checked), 429, 500, socket timeout, slow answer past the budget,
malformed JSON, empty and overlong text, missing key (no request sent), full pool, and the rendered
`aiAdvisory` block. `SensorEventServiceTest` proves the order (SNS and SQS before Gemini), that a
Gemini failure or missing key leaves the alert unchanged, that `skipAiAnalysis` skips it, and that
NORMAL readings never call it.

**Limits.** The live call has only been tested against this in-process stub, not against the real
Gemini service, so response shapes or error codes Google adds later are untested. The note is
plain text, not checked for content quality. The old `geminiRiskScore`, `claudeRiskScore`,
`gpt4RiskScore` and `llmConsensus` fields and the `gemini-1.5-pro` string in
`AdvisoryWorkflowService.resolveModelVersion` are leftovers kept for stored records; the live
Gemini call does not fill them.

---

## 7. Run and test

```bash
cp .env.example .env            # dashboard user/password, AWS settings, optional WEATHER_API_KEY / GEMINI_API_KEY
mvn -q -DskipTests package
java -jar target/iot-alert-engine-2.0.0.jar      # http://localhost:8080
```

Tests need no AWS account or keys (AWS clients are mocks, or real clients with dummy credentials that are never called; models are stand-ins; the Gemini
client talks to `MockRestServiceServer`, never the real API). One test class
uses LocalStack in Docker and is skipped when Docker is not available.

```bash
mvn -B verify                                                     # 135 Java tests + JaCoCo report
python3 -I -m unittest discover -s tests/python -t tests/python   # 74 Python tests
```

| Test class | Claim it proves |
|---|---|
| `ThresholdConfigTest` | Warning/critical boundaries, low-is-bad and binary sensors, unknown sensors |
| `AiAdvisoryWrapperTest` | Model error / timeout / invalid output / full pool -> `UNAVAILABLE`; the advisory cannot change the verdict |
| `SensorEventServiceTest` | Alert still sent when the model fails; SNS/SQS failure does not fail ingest; a failed second save does not fail ingest; stats ignore ack rows; a CRITICAL alert shows the critical limit; Gemini is called only after SNS/SQS, only for alerts, and its failure or missing key leaves the alert unchanged |
| `GeminiAdvisoryClientTest` | Gemini REST call against `MockRestServiceServer` (no real API): success, 429, 500, socket timeout, slow answer -> `TIMEOUT`, malformed JSON, empty/overlong text, missing key -> `DISABLED` with no request, full pool -> `OVERLOADED` |
| `SnsAlertServiceTest` | SNS skipped/failed markers, never throws |
| `SqsServiceTest` | Poison vs retry, FIFO group halt, duplicate delivery, own alert copies ignored, group/dedup ids on send |
| `AlertAcknowledgementServiceTest` | Alert found on a later scan page, conditional update + audit row, second ack writes nothing, lost race returns the winner, unknown alert -> not found |
| `AlertAcknowledgementDynamoDbTest` (LocalStack) | 8 concurrent acks -> exactly one winner and one audit row; a review save is rejected when the status already changed |
| `AdvisoryWorkflowServiceTest` | Review saves only if still DRAFT; lost race -> conflict; illegal step rejected before any write |
| `AlertWorkflowControllerTest` | Review state machine over HTTP: 200 / 404 / 409, lost race 409, 401 without login |
| `TimelineServiceTest`, `TimelineControllerTest` | Timeline reads every query page; event details and colours; an advisory stays right after its alert and an alert before its same-second acknowledgement; blank machine id -> 400; hours clamped |
| `DashboardServiceTest` | Overview counts statuses case-insensitively, averages only known risk scores, keeps the top 5 sensor types and the latest 10 readings, skips entries it cannot convert |
| `ShiftHandoverServiceTest` | Handover counts every scan page and ranks the top 3 machines; notes are valid JSON with unique keys |
| `ComplianceControllerTest` | Report and SIL status served on the dashboard paths and the old paths; 401 without login |
| `SensorControllerSecurityTest`, `SecurityConfigTest` | 401 rules, public endpoints, validation ProblemDetail, blank/default password refused |
| `OperationalAlertScoringServiceTest`, `PredictiveAnalysisServiceTest` | Precision score bounds; model -> cache -> rule-based fallback |
| `ApplicationContextSmokeTest` | The whole Spring context starts with mocked AWS clients |
| `ProductionWiringTest` | The context starts with the real AWS clients from `AwsConfig`, Athena and predictive analysis on (production defaults), dummy credentials, no outside call; catches wiring bugs that mocks hide |
| `tests/python/test_rule_engine.py` | Rule matching, dedup window and takeover, partial batch failures, FIFO group skip, dedup release on SNS failure, poison drop, stale rule pack fallback |
| `tests/python/test_edge_*.py` | Ring buffer order/purge/restart, normaliser, local rules parity with `rules.json`, idempotent resend, partial batch send, MQTT callback, health beacon |
| `tests/python/test_ops_control.py` | Ops Lambda auth (constant time, empty/invalid rejected), start/stop routing, heartbeat lookup |

CI (`.github/workflows/ci.yml`) runs both suites on every push and pull request.

---

## 8. Not implemented / known limits

* **Gemini is optional and only stub-tested.** The live `generateContent` call is tested only against
  `MockRestServiceServer`, not the real service. Without `GEMINI_API_KEY` it is off. Only the Spring
  path calls it (the Lambda does not), there is no retry, and the risk score still comes from the
  local model. `geminiRiskScore`, `claudeRiskScore`, `gpt4RiskScore` and `llmConsensus` are old
  stored fields, not filled by the live call.
* **Spring and Lambda thresholds differ** (section 6.2).
* **The Spring poller and the Lambda share one queue in the deploy config.** `start-server.yml` sets
  `AWS_SQS_QUEUE_URL` to `iot-events.fifo`, the queue that triggers the Lambda. While the API runs,
  `SqsService.pollQueue` competes with the Lambda for messages: edge (snake_case) messages it receives
  have no `deviceId`, so it deletes them as poison and the Lambda never sees them. Spring also puts its
  alert copies on that queue, where the Lambda evaluates them again (a second SNS message is possible).
  Fix: give the API its own queue (or a flag to switch the poller off) and keep `iot-events.fifo` for the Lambda.
* **No idempotency key on `POST /sensor/ingest`** and no alert cooldown on the Spring path.
* **Escalate is not idempotent** and does not check the alert state.
* **Scans:** finding an alert by id, the unacknowledged list, the approval summary, the machines list
  and the fleet watchlist scan the table (paged, but cost grows with the table). A GSI on `alertId` /
  `status` is the fix.
* **Per-instance state:** Caffeine caches, the in-memory live feed fallback, the poller's message-id memory.
* **Edge heartbeat rows carry an `alertId`**, so the handover summary and evidence list can count them as alerts.
* **Demo data:** CEMS, zone risk, PTW table, compliance scores, inspections and fatigue workers are
  hard-coded or synthetic.
* **Dashboard calls with no backend:** `safety.html` calls `/api/v1/ptw/active` and `machine.html`
  calls `/api/v1/ai-feedback/vote`; neither endpoint exists (404). PTW issuing and AI feedback votes
  are not implemented.
* **One user, one role:** no per-operator accounts, so `acknowledgedBy` / `reviewer` are whatever the
  client sends, and there is no 403 case.
* **No rate limiting**, no paging on the history endpoints.
* MySQL/JPA dependencies remain in `pom.xml` but are disabled.

---

## Algorithms used

Every row names the real class/function that runs it (grep the name to jump there). Java is under `src/main/java/com/mahindra/iot`, Python under `lambda/` and `edge/`.

| Algorithm / technique | Where (class.method / file:function) | Why this one | Alternatives, best to worst for this case | Complexity |
|---|---|---|---|---|
| FIFO queue ordering per device (SQS FIFO, `MessageGroupId` = deviceId) | `SqsService.enqueueEvent`, `SqsService.enqueueAlert` | Readings of one machine stay in order; different machines still run in parallel | FIFO with group per device > standard queue (no order, duplicates) > one global group (strict order, no parallelism) | O(1) per message |
| Content-based dedup id (`deviceId#timestamp`, alertId for alerts) | `SqsService.enqueueEvent` (`messageDeduplicationId`), `SqsService.enqueueAlert` | SQS drops a re-send of the same reading inside its 5-minute window | Explicit dedup id > SQS content-based dedup (body hash, breaks on any field change) > none | O(1) |
| At-least-once consume: delete only after success, visibility timeout redelivery | `SqsService.pollQueue`, `SqsService.delete` | A crash mid-processing never loses a message | Delete-after-success > delete-on-receive (loses messages) | O(batch) per poll (max 10) |
| Bounded "recently processed ids" set, oldest evicted first (`LinkedHashSet`) | `SqsService.RecentMessageIds.contains` / `add`, used in `SqsService.pollQueue` | Cheap guard against a redelivered message being processed twice on this instance | Bounded in-memory set > DynamoDB conditional put (shared, survives restart) > none | O(1); fixed memory |
| Poison message handling (log and delete malformed bodies) | `SqsService.logPoison`, `SqsService.requireTelemetryFields`; Lambda `PoisonRecord` in `lambda/rule_engine/handler.py` | A message that can never succeed must not block the group forever | Drop + log (or DLQ via redrive policy) > retry forever (FIFO group stuck) | O(1) |
| Partial batch failure (`batchItemFailures`) | `lambda/rule_engine/handler.py:lambda_handler`, `_process_record` | Only failed records are retried, not the whole batch | Partial failures > fail whole batch (re-runs good records) | O(batch) |
| Distributed dedup claim with TTL (DynamoDB conditional put `attribute_not_exists OR expires_at < :now`) | `lambda/rule_engine/handler.py:_dedup_pass`, released by `_dedup_release` when SNS fails | One alert per device/severity per window across all Lambda instances; release lets the SQS retry go through | Conditional write in DynamoDB > Redis `SET NX EX` (another service) > in-memory set (each Lambda has its own) | O(1) |
| Optimistic concurrency: conditional write on expected review status | `SensorEventRepository.saveIfReviewStatus` (`attribute_not_exists(aiReviewStatus) OR aiReviewStatus = :expected`) from `AdvisoryWorkflowService` | Two reviewers cannot overwrite each other's decision; no lock table needed | Conditional put (compare-and-set) > DynamoDB transactions (heavier) > blind put (last writer wins) | O(1) |
| Rule matching, highest severity wins | `lambda/rule_engine/handler.py:_rule_matches`, `_operator_match`, `_pick_highest_severity_rule`; edge `LocalRuleEngine.evaluate` | Thresholds from config are explainable and testable | Linear scan of rules (few rules) > rule engine library (Drools, heavy) > hard-coded ifs | O(r) per event |
| Nearest-neighbour matching (k-NN style) over labelled training samples, weighted average risk | `LocalPredictiveIntelligenceService.nearestSamples`, `LocalPredictiveIntelligenceService.distance`, `LocalPredictiveIntelligenceService.aggregateNearest` | Works offline with a small sample set, and each answer can be explained by the closest samples | Weighted k-NN > trained model (needs real labelled data and serving) > fixed thresholds only (no trend sense) | O(n log n) per query (sort n samples by distance) |
| Linear-regression slope and standard deviation of recent readings | `LocalPredictiveIntelligenceService.linearSlope`, `LocalPredictiveIntelligenceService.stdDev` | Slope says "getting worse", std dev says "unstable"; both O(n) and easy to explain | Least-squares slope > EWMA (smoother, one more tuning knob) > last-minus-first (noisy) | O(n) |
| Weighted risk scoring per zone and plant | `ZoneRiskScoringService.scoreZone`, `ZoneRiskScoringService.scorePlant` | Simple weighted sum, easy to tune and justify | Weighted sum > ML scoring (needs data) | O(z) |
| Cache: Caffeine, expire-after-write 5 min, max 2000 entries (W-TinyLFU eviction) | `CacheConfig` + `@Cacheable` on `SensorEventService`, `MachineOpsService`, `WeatherService`, `PlatformStatusService` | Dashboard reads hit DynamoDB/Athena less; TTL bounds staleness | Caffeine in-process > Redis (shared across instances, network hop) > no cache (more DynamoDB reads) | O(1) |
| Two-level cache with fallback: S3 object with freshness check, then in-memory map | `PredictiveAnalysisCacheService.readFresh`, `PredictiveAnalysisCacheService.write`, `PredictiveAnalysisCacheService.readMemoryFallback` | Analysis survives restarts in S3; memory keeps working if S3 fails | S3 + memory fallback > S3 only (fails with S3) > memory only (lost on restart) | O(1) + one S3 GET |
| Edge store-and-forward ring buffer (SQLite, time-based purge of replayed rows) | `edge/agent/ring_buffer.py:RingBuffer.write`, `get_unreplayed`, `mark_replayed`, `purge_old` | Readings survive a network outage and are replayed in order | SQLite buffer > in-memory deque (lost on power cut) > drop while offline | O(1) write; O(k) replay |
| Random ids for S3 note keys (`UUID.randomUUID`) | `ShiftHandoverService` note key building | No clash between two notes in the same second | UUID suffix > timestamp only (clashes) | O(1) |
| DynamoDB query by partition key (deviceId) + sort key (timestamp); GSIs `status-index`, `facilityId-index` declared | `SensorEvent` key annotations, `SensorEventRepository.findByDeviceId` | A key query reads only one device's items | Key/GSI query > Scan with filter (reads the whole table). Note: `SensorEventRepository.findAll` and `findByAlertId` still use a full Scan (demo volume, results cached); a GSI on alertId is the fix at scale | Query O(items returned); Scan O(table) |

Concepts explained in depth: ARGOD2213/system-design (private), docs/05-resilience.md, docs/06-caching.md, docs/12-concurrency-and-locking.md, docs/13-idempotency.md, docs/15-messaging-and-queues.md, docs/17-unique-ids.md, docs/18-search-and-ranking.md

## Architecture decisions

| ADR | Decision |
|---|---|
| ADR-001 | Rule engine = AWS Lambda |
| ADR-002 | Zero write path to the OT layer |
| ADR-003 | Model output always carries advisory labels (`AiAdvisoryWrapper`) |
| ADR-004 | Athena + S3 for history, DynamoDB for events |
| ADR-005 | Edge layer architecture |

Full documents: `docs/adr/`. Safety standards referenced (IEC 61511, ISO 7933, ACGIH TLV, EEMUA 191,
ISA-18.2, OISD-STD-105): `docs/SAFETY_STANDARDS_REFERENCE.md`. Phone start/stop and cost guardrails:
`docs/MOBILE_OPERATIONS_PLAYBOOK.md`, `docs/SPRINT1_GUARDRAILS.md`.
