# ARGUS — Event-Driven Industrial IoT Monitoring Platform

Industrial decision-support platform for continuous process facilities. Event-driven alerting, named predictive intelligence models, local machine Q&A, safety workflows, and operator-facing operational dashboards.

## Why This Repo Stands Out

- Full-stack industrial IoT product, not just a model notebook: ingestion, alerting, dashboards, safety logic, handover workflow, PTW, timeline, and compliance views
- Cost-aware AI architecture: local predictive ensemble for machine intelligence, no paid runtime inference API dependency required for the showcase path
- Context-rich analytics: weather-aware, maintenance-aware, and trend-aware scoring with operator-facing explanations instead of black-box labels
- Portfolio-ready UX: multiple dashboards, phone start/stop control path, machine chat, and visibly named models that are easy to discuss in interviews

---

## Sprint Status

| Sprint | Status | Key Deliverables |
|--------|--------|-----------------|
| Sprint 1 | CLOSED | Data foundation, Lambda rule engine, schema |
| Sprint 2 | CLOSED | 5 dashboards, predictive analysis pipeline, sensor health |
| Sprint 3 | CLOSED | Safety backends (WBGT, NH3 TWA, FAID-lite, dispersion) |
| Sprint 4 | CLOSED | Phone control, ACK/escalation, handover, zone risk, timeline |
| Sprint 5 | CLOSED | PTW workflow, compliance export, AI feedback loop |
| Sprint 6 | CLOSED | SIL register, CEMS monitoring, edge layer ADR |
| Sprint 7 | CLOSED | Edge agent, ring buffer, offline rules, ops.html edge status |
| Sprint 8 | CLOSED | OPC-UA readiness pack, load-test harness, LOPA workpack, advisory evidence workflow, and mobile start hardening |

---

## Architecture

```
Phone (S3 ops.html)
  → API Gateway + Lambda (start/stop EC2)
    → EC2 t3.micro — Spring Boot 3.2
        → DynamoDB (alerts, PTW, ACK, votes)
        → S3 (handover notes, audit artifacts)
        → Athena (historical sensor data)
        → Local predictive ensemble (named model stack + machine chat)
  → Lambda rule engine (always-on, SQS trigger)
        → SNS iot-alerts (CRITICAL/WARNING notifications)
```

Rule engine is AWS Lambda only (ADR-001).  
Zero write path to OT layer (ADR-002).  
All advisory output uses AiAdvisoryWrapper semantics and remains non-control guidance.  
Athena + S3 for history, DynamoDB for events (ADR-004).  
Sprint 8 adds explicit human approval states plus alert evidence records for AI advisories without changing the read-only OT boundary.

No ECS. No ALB. No NAT Gateway. No MySQL. Redis is optional: the live feed and
latest-alert cache fall back to bounded in-memory structures when Redis is absent.

### Alert pipeline

```mermaid
flowchart LR
    subgraph Edge["Edge PC (edge/agent)"]
        MQTT[MQTT sensors] --> N[normaliser] --> RB[(SQLite ring buffer)]
        RB --> F[SQS forwarder]
        N -. cloud down .-> LR[local rules]
    end
    F -->|FIFO, group = machine_id,<br/>content-hash dedup id| Q[[SQS iot-events.fifo]]
    Q --> L[Lambda rule engine<br/>lambda/rule_engine]
    L -->|conditional put| D[(DynamoDB dedup table)]
    L --> SNS[[SNS iot-alerts]]
    L --> E[(DynamoDB iot-sensor-events)]
    Q -. redrive .-> DLQ[[DLQ]]

    API[POST /api/v1/sensor/ingest] --> S[Spring Boot<br/>SensorEventService]
    S --> T[ThresholdConfig<br/>rule verdict]
    S --> W[AiAdvisoryWrapper.runGuarded<br/>time-boxed, validated]
    W --> P[PredictiveAnalysisService<br/>local ensemble / cache / rules]
    S --> E
    S --> SNS
    E --> DASH[Operator dashboards]
```

### Ingest request flow (Spring Boot)

```mermaid
sequenceDiagram
    participant C as Client / SQS poller
    participant S as SensorEventService
    participant R as ThresholdConfig
    participant A as AiAdvisoryWrapper
    participant M as Advisory (model)
    participant N as SNS + SQS
    C->>S: SensorIngestRequest
    S->>R: evaluate(type, value)
    R-->>S: NORMAL / WARNING / CRITICAL (final)
    S->>A: runGuarded(copy of event, timeout)
    A->>M: analyze(copy)
    alt valid result within budget
        A-->>S: advisory fields copied, AVAILABLE
    else error / timeout / garbage / pool full
        A-->>S: advisory UNAVAILABLE + reason
    end
    S->>S: save event (DynamoDB)
    opt WARNING or CRITICAL
        S->>N: publish alert (failures logged, never thrown)
    end
    S-->>C: event + labelled advisory block
```

### Failure handling

| Failure | Behaviour |
|---|---|
| Model throws, hangs past `ai.advisory.timeout-ms` (2 s), returns out-of-range / blank output, or advisory pool is saturated | Alert is still raised from the threshold verdict; advisory marked `UNAVAILABLE` with a reason (`ERROR`, `TIMEOUT`, `INVALID_OUTPUT`, `OVERLOADED`). The advisory runs on a copy, so it can never change `status`, `value` or thresholds. |
| SNS / SQS publish fails (Spring) | Logged; message id recorded as `SNS_FAILED` / `SQS_FAILED`; ingest does not fail. |
| Redis down | In-memory fallback (last 50 events, latest alert per device). |
| SQS message malformed | Dropped as poison (Spring poller and Lambda). |
| Ingest / SNS fails for a queued message | Spring poller leaves it undeleted; Lambda returns it in `batchItemFailures`. It is retried, then redriven to the DLQ. |
| FIFO message fails | Later messages of the same message group in that batch are not processed and are retried with it, preserving per-machine order. |
| Redelivered / duplicate message | Lambda: DynamoDB conditional-put dedup per `machine#sensor#severity` window (claim released if SNS publish fails). Spring poller: recently ingested message ids are skipped. |
| Rules file in S3 unreadable | Lambda keeps the last good rulepack; fails only if none was ever loaded. |
| Cloud unreachable at the edge | Events stay in the SQLite ring buffer and are replayed in insertion order; local rules raise alerts to a JSONL log. Re-sends reuse the same dedup id. |

More detail and trade-offs: [`docs/INTERVIEW-NOTES.md`](docs/INTERVIEW-NOTES.md).

---

## Predictive Intelligence Stack

The machine intelligence path now exposes a named ensemble instead of a single generic score:

- `ARGUS Atlas Similarity`: nearest-neighbor failure signature matching against bundled public-dataset-inspired profiles
- `ARGUS Trajectory Breach`: threshold-ratio and slope acceleration model for near-term breach risk
- `ARGUS Operating Envelope`: volatility and ambient-stress model for operating-point instability
- `ARGUS Maintenance Debt`: maintenance-history and sensor-quality penalty model
- `ARGUS Failure Mode Consensus`: agreement model showing which failure family the ensemble is converging on

These models power the machine chat, predictive summary cards, driver breakdowns, and the local advisory path used for portfolio demos without paid runtime inference.

Additional depth now exposed in the intelligence console:

- `ARGUS Sensor Drift Sentinel`: machine-baseline deviation scoring for subtle drift detection
- `ARGUS Cascade Stress Graph`: cross-sensor corroboration for multi-signal machine stress
- `ARGUS Recovery Stability`: oscillation tracking after excursions instead of assuming clean recovery
- `ARGUS Alert Precision Engine`: operator-facing alert trust and actionability scoring

---

## Dashboards (9 live)

| URL | Purpose |
|-----|---------|
| /index.html | Overview — KPI cards, alert feed, platform status |
| /machine.html | Machine grid, trend chart, OEE, ACK, AI advisory |
| /intelligence.html | Predictive ensemble console, model cards, and machine chat |
| /safety.html | WBGT, NH3 zones, fatigue score, zone risk, PTW status |
| /plant.html | Cascade indicator, zone risk cards, weather bar |
| /compliance.html | OCS score, SIL status, CEMS, audit report |
| /handover.html | Shift summary, AI note, operator notes history |
| /timeline.html | Chronological event log per machine |
| /ptw.html | Permit-to-Work issue form and live permit board |

---

## Phone Start (Zero Friction)

1. Open bookmarked S3 ops URL on phone
2. Tap Start ARGUS
3. Wait for GitHub Action success and health check completion
4. Tap Open Dashboard
5. Enter username + password once per session

Default login is `argus` / `changeme` unless you configured
`ARGUS_DASHBOARD_USER` and `ARGUS_DASHBOARD_PASS` in GitHub Actions secrets.

One-time setup: `bash scripts/deploy-ops-control.sh <elastic-ip>`

---

## Key API Endpoints

```
GET  /api/v1/health
GET  /api/platform/status
GET  /api/v1/dashboard/overview
GET  /api/machines
GET  /api/machines/{id}/alerts
GET  /api/machines/{id}/trend
GET  /api/v1/intelligence/{machineId}/summary
GET  /api/v1/intelligence/{machineId}/deep-dive
GET  /api/v1/intelligence/fleet-watchlist
POST /api/v1/intelligence/chat
POST /api/v1/alerts/{id}/acknowledge
POST /api/v1/alerts/{id}/review
POST /api/v1/alerts/{id}/approve
POST /api/v1/alerts/{id}/reject
GET  /api/v1/alerts/unacknowledged
GET  /api/v1/alerts/evidence
GET  /api/v1/alerts/{id}/evidence
GET  /api/v1/handover/summary
POST /api/v1/handover/note
GET  /api/v1/zones/risk
GET  /api/v1/timeline
GET  /api/v1/ptw/active
POST /api/v1/ptw/issue
PUT  /api/v1/ptw/{id}/status
GET  /api/v1/compliance/report
GET  /api/v1/compliance/sil-status
GET  /api/v1/compliance/sprint8-readiness
GET  /api/v1/cems/current
POST /api/v1/ai-feedback/vote
```

---

## Safety Standards Referenced

IEC 61511:2016 — SIL assessment register in docs/sil/  
IEC 62443-3-3 — Edge layer cybersecurity (ADR-005)  
ISO 7933:2004 — WBGT heat stress computation  
ACGIH TLV-TWA — NH3 exposure limits (25 ppm)  
EEMUA 191 — Alarm management (max 6/hr/operator)  
ISA-18.2-2016 — Alarm rationalization  
OISD-STD-105 — Permit-to-Work system  
Environment Protection Act 1986 — CEMS monitoring  
Factories Act 1948 — Worker safety compliance  

---

## Local Development

```bash
cp .env.example .env
# Fill ARGUS_DASHBOARD_USER, ARGUS_DASHBOARD_PASS, AWS credentials,
# WEATHER_API_KEY
mvn -q -DskipTests package
java -jar target/iot-alert-engine-2.0.0.jar
# Open http://localhost:8080
```

The app refuses to start with a blank dashboard password, and with the default
`changeme` unless `PLATFORM_ENVIRONMENT` is `demo` or `local`.

## Testing

No AWS account, credentials or model keys are needed; AWS clients and the
advisory model are replaced by mocks / in-memory stand-ins.

```bash
mvn -B verify                                   # Java unit + WebMvc slice tests, JaCoCo report in target/site/jacoco
python3 -I -m unittest discover -s tests/python -t tests/python   # Lambda rule engine + edge agent
```

| Suite | What it proves |
|---|---|
| `ThresholdConfigTest` | Warning/critical boundaries, low-is-bad and binary sensors |
| `AiAdvisoryWrapperTest`, `SensorEventServiceTest` | Model down / slow / garbage / overloaded still raises the alert; advisory labelled unavailable; advisory cannot change the verdict |
| `OperationalAlertScoringServiceTest`, `PredictiveAnalysisServiceTest` | Precision score bounds and actionability; local model -> cache -> rule-based fallback chain |
| `SqsServiceTest` | Poison vs retryable messages, FIFO group halt, duplicate delivery, FIFO group / dedup ids on send |
| `SensorControllerSecurityTest`, `AlertWorkflowControllerTest` | 401 without credentials, ProblemDetail validation errors, review state machine 404/409 |
| `ApplicationContextSmokeTest` | Whole Spring context boots with mocked AWS clients; health public, API protected |
| `tests/python/test_rule_engine.py` | Rule matching, dedup window, partial batch failures, FIFO ordering, dedup release on publish failure, stale rulepack fallback |
| `tests/python/test_edge_*.py` | Ring buffer order/purge/restart, normaliser, offline rules parity with `rules.json`, idempotent re-send, MQTT callback (local rules only while the cloud is unreachable), health beacon partial failures and its heartbeat contract with the ops Lambda |
| `tests/python/test_ops_control.py` | Ops Lambda auth (constant-time, empty/invalid passwords rejected), start/stop routing, uptime past 24 h, paginated heartbeat lookup |

CI (`.github/workflows/ci.yml`) runs both suites on every push and pull request.

---

## Architecture Decisions

| ADR | Decision |
|-----|---------|
| ADR-001 | Rule engine = AWS Lambda only |
| ADR-002 | Zero write path to OT layer |
| ADR-003 | Generated analysis uses AiAdvisoryWrapper |
| ADR-004 | Athena+S3 for history, DynamoDB for events |
| ADR-005 | Edge layer architecture (Sprint 7 implementation) |

Full ADR documents: `docs/adr/`

---

## Cost Target

~$7 total for 6 months at ~1 hour/day usage.  
EC2 t3.micro start/stop via GitHub Actions.  
Lambda rule engine: always-on at $0 (free tier).  
Predictive intelligence demo path: local-only scoring, no paid inference endpoint required.  
See `docs/SPRINT1_GUARDRAILS.md` for cost controls.
