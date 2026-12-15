"""
ARGUS rule engine Lambda.

Trigger: SQS FIFO queue iot-events.fifo (event source mapping with ReportBatchItemFailures).
For every record:  parse -> canonicalise -> match rules.json -> severity filter ->
dedup claim (DynamoDB conditional put) -> SNS publish -> DynamoDB alert row.

The rules come from S3 (RULES_BUCKET / RULES_KEY) and are cached for 5 minutes per container.
"""
import json
import logging
import os
import time
from datetime import datetime, timezone
from typing import Any, Dict, List, Optional

import boto3
from botocore.exceptions import ClientError

LOGGER = logging.getLogger()
LOGGER.setLevel(logging.INFO)

SEVERITY_RANK = {
    "NORMAL": 0,
    "WARNING": 1,
    "CRITICAL": 2,
    "P1": 3
}

RULES_BUCKET = os.environ.get("RULES_BUCKET", "iot-alert-engine-mahindra")
RULES_KEY = os.environ.get("RULES_KEY", "config/rules.json")
SNS_TOPIC_ARN = os.environ.get("SNS_TOPIC_ARN", "")
DEDUP_TABLE = os.environ.get("DEDUP_TABLE", "")
ALERT_TABLE = os.environ.get("ALERT_TABLE", "iot-sensor-events")
PUBLISH_MIN_SEVERITY_ENV = os.environ.get("PUBLISH_MIN_SEVERITY", "").upper()
DEDUP_WINDOW_ENV = os.environ.get("DEDUP_WINDOW_SECONDS", "")

S3_CLIENT = boto3.client("s3")
SNS_CLIENT = boto3.client("sns")
DDB_CLIENT = boto3.client("dynamodb")

_RULE_CACHE: Dict[str, Any] = {}
_RULE_CACHE_TS = 0
_RULE_CACHE_TTL_SECONDS = 300


def _upper_or_empty(value: Any) -> str:
    if value is None:
        return ""
    return str(value).strip().upper()


def _to_float(value: Any) -> Optional[float]:
    if value is None:
        return None
    try:
        return float(value)
    except (TypeError, ValueError):
        return None


def _severity_rank(severity: str) -> int:
    return SEVERITY_RANK.get(_upper_or_empty(severity), -1)


def _load_rules_config(force_refresh: bool = False) -> Dict[str, Any]:
    """Return rules.json from S3, cached for 5 minutes in this Lambda container."""
    global _RULE_CACHE, _RULE_CACHE_TS

    now = int(time.time())
    if not force_refresh and _RULE_CACHE and (now - _RULE_CACHE_TS) < _RULE_CACHE_TTL_SECONDS:
        return _RULE_CACHE

    try:
        response = S3_CLIENT.get_object(Bucket=RULES_BUCKET, Key=RULES_KEY)
        body = response["Body"].read().decode("utf-8")
        config = json.loads(body)
        if not isinstance(config, dict) or not isinstance(config.get("rules"), list):
            raise ValueError("rules.json must contain a top-level 'rules' array")
    except Exception:  # pylint: disable=broad-except
        if _RULE_CACHE:
            # Keep evaluating with the last good rulepack rather than failing every record.
            LOGGER.exception("Rules refresh failed; continuing with cached rulepack")
            return _RULE_CACHE
        raise

    _RULE_CACHE = config
    _RULE_CACHE_TS = now
    return config


def _parse_json_dict(text: str) -> Dict[str, Any]:
    """
    Parse a record body into a dict, tolerating the shapes we have seen from test tools:
    plain JSON, JSON wrapped in single quotes, escaped quotes, single-quoted keys, or a JSON
    string that itself contains JSON. Raises JSONDecodeError if nothing works (poison record).
    """
    stripped = text.strip()
    candidates = [text]
    if stripped.startswith("'") and stripped.endswith("'") and len(stripped) > 1:
        candidates.append(stripped[1:-1])
    candidates.append(stripped.replace('\\"', '"'))
    candidates.append(stripped.replace("'", '"'))

    for candidate in candidates:
        try:
            parsed = json.loads(candidate)
        except json.JSONDecodeError:
            continue
        if isinstance(parsed, dict):
            return parsed
        if isinstance(parsed, str):
            try:
                nested = json.loads(parsed)
            except json.JSONDecodeError:
                continue
            if isinstance(nested, dict):
                return nested

    raise json.JSONDecodeError("Unable to parse record body into JSON object", text, 0)


def _extract_payload(record_or_event: Dict[str, Any]) -> Dict[str, Any]:
    """Get the sensor payload out of an SQS record (or a direct test invocation)."""
    if "body" in record_or_event:
        body = record_or_event.get("body", "{}")
        if isinstance(body, str):
            payload = _parse_json_dict(body)
        elif isinstance(body, dict):
            payload = body
        else:
            payload = {}
    else:
        payload = record_or_event

    # SNS forwarded payloads can come wrapped as {"Message":"{...json...}"}
    if isinstance(payload, dict) and "Message" in payload and isinstance(payload["Message"], str):
        try:
            payload = json.loads(payload["Message"])
        except json.JSONDecodeError:
            pass
    if isinstance(payload, dict):
        return payload
    return {}


def _canonicalize_event(payload: Dict[str, Any]) -> Dict[str, Any]:
    """Map both payload styles (edge snake_case and API camelCase) to one internal shape."""
    machine_id = payload.get("machine_id") or payload.get("deviceId") or payload.get("machineId") or "UNKNOWN_MACHINE"
    machine_class = payload.get("machine_class") or payload.get("machineClass") or ""
    sensor_type = payload.get("sensor_type") or payload.get("sensorType") or "UNKNOWN_SENSOR"
    sensor_value = payload.get("sensor_value")
    if sensor_value is None:
        sensor_value = payload.get("value")
    unit = payload.get("sensor_unit") or payload.get("unit") or ""
    location = payload.get("plant_zone") or payload.get("location") or payload.get("area") or ""
    ts = payload.get("timestamp") or payload.get("_originalTimestamp") or datetime.now(timezone.utc).isoformat()

    return {
        "machine_id": str(machine_id).strip(),
        "machine_class": str(machine_class).strip(),
        "sensor_type": _upper_or_empty(sensor_type),
        "sensor_value": _to_float(sensor_value),
        "sensor_unit": str(unit).strip(),
        "plant_zone": str(location).strip(),
        "timestamp": str(ts),
        "raw_payload": payload
    }


def _operator_match(operator: str, value: float, threshold: float) -> bool:
    op = _upper_or_empty(operator)
    if op == "GT":
        return value > threshold
    if op == "GTE":
        return value >= threshold
    if op == "LT":
        return value < threshold
    if op == "LTE":
        return value <= threshold
    if op == "EQ":
        return value == threshold
    if op == "NEQ":
        return value != threshold
    raise ValueError(f"Unsupported operator '{operator}' in rules.json")


def _rule_matches(rule: Dict[str, Any], event: Dict[str, Any]) -> bool:
    if event["sensor_value"] is None:
        return False

    sensor_type = _upper_or_empty(rule.get("sensor_type"))
    if sensor_type and sensor_type != event["sensor_type"]:
        return False

    rule_machine_class = _upper_or_empty(rule.get("machine_class", ""))
    if rule_machine_class and rule_machine_class != _upper_or_empty(event["machine_class"]):
        return False

    operator = rule.get("operator", "GT")
    threshold = _to_float(rule.get("threshold"))
    if threshold is None:
        return False

    return _operator_match(operator, event["sensor_value"], threshold)


def _pick_highest_severity_rule(matched_rules: List[Dict[str, Any]]) -> Dict[str, Any]:
    """Most severe rule wins; on a tie, the rule with the higher threshold wins."""
    best_rule = None
    best_key = None
    for rule in matched_rules:
        rank = _severity_rank(str(rule.get("severity", "NORMAL")))
        threshold = _to_float(rule.get("threshold")) or 0
        key = (rank, threshold)
        if best_key is None or key > best_key:
            best_rule = rule
            best_key = key
    return best_rule


def _min_publish_severity(config: Dict[str, Any]) -> str:
    if PUBLISH_MIN_SEVERITY_ENV:
        return PUBLISH_MIN_SEVERITY_ENV
    return _upper_or_empty(config.get("publish_min_severity") or "WARNING")


def _dedup_window_seconds(config: Dict[str, Any]) -> int:
    if DEDUP_WINDOW_ENV:
        try:
            return max(60, int(DEDUP_WINDOW_ENV))
        except ValueError:
            LOGGER.warning("Invalid DEDUP_WINDOW_SECONDS env '%s'. Falling back to config.", DEDUP_WINDOW_ENV)
    return int(config.get("dedup_window_seconds", 600))


def _should_publish(severity: str, min_severity: str) -> bool:
    return _severity_rank(severity) >= _severity_rank(min_severity)


def _dedup_key(event: Dict[str, Any], severity: str) -> str:
    """One alert per machine + sensor + severity per window, e.g. COMP-01#VIBRATION#CRITICAL."""
    return f"{event['machine_id']}#{event['sensor_type']}#{severity}"


def _dedup_pass(dedup_key: str, window_seconds: int) -> bool:
    """
    Try to claim the dedup key. True = first alert in the window, go ahead and publish.

    The conditional put is atomic in DynamoDB: if two Lambda invocations race on the same key,
    exactly one put succeeds and the other gets ConditionalCheckFailedException (-> suppressed).
    "expires_at < :now" lets an expired claim be taken over without waiting for DynamoDB TTL.
    """
    if not DEDUP_TABLE:
        return True

    now = int(time.time())
    expires_at = now + window_seconds

    try:
        DDB_CLIENT.put_item(
            TableName=DEDUP_TABLE,
            Item={
                "dedup_key": {"S": dedup_key},
                "created_at": {"N": str(now)},
                "expires_at": {"N": str(expires_at)}
            },
            ConditionExpression="attribute_not_exists(dedup_key) OR expires_at < :now",
            ExpressionAttributeValues={
                ":now": {"N": str(now)}
            }
        )
        return True
    except ClientError as err:
        if err.response.get("Error", {}).get("Code") == "ConditionalCheckFailedException":
            return False
        raise


def _dedup_release(dedup_key: str) -> None:
    """Undo a dedup claim so a retried record is not suppressed by its own failed attempt."""
    if not DEDUP_TABLE:
        return
    try:
        DDB_CLIENT.delete_item(TableName=DEDUP_TABLE, Key={"dedup_key": {"S": dedup_key}})
    except ClientError:
        LOGGER.exception("Could not release dedup key %s; retry may be suppressed until it expires", dedup_key)


def _build_alert(event: Dict[str, Any], matched_rules: List[Dict[str, Any]]) -> Dict[str, Any]:
    top_rule = _pick_highest_severity_rule(matched_rules)
    severity = _upper_or_empty(top_rule.get("severity"))
    threshold = _to_float(top_rule.get("threshold")) or 0.0
    now_iso = datetime.now(timezone.utc).isoformat()
    alert_id = f"{event['machine_id']}:{event['sensor_type']}:{int(time.time())}"

    return {
        "alert_id": alert_id,
        "generated_at": now_iso,
        "severity": severity,
        "machine_id": event["machine_id"],
        "machine_class": event["machine_class"],
        "sensor_type": event["sensor_type"],
        "sensor_value": event["sensor_value"],
        "sensor_unit": event["sensor_unit"],
        "plant_zone": event["plant_zone"],
        "event_timestamp": event["timestamp"],
        "warning_threshold": threshold,
        "critical_threshold": threshold,
        "title": top_rule.get("title", "Rule threshold matched"),
        "recommendation": top_rule.get("recommendation", "Review asset immediately."),
        "reference": top_rule.get("reference", ""),
        "matched_rule_ids": [r.get("id") for r in matched_rules if r.get("id")],
        "source": "ARGODREIGN_RULE_ENGINE",
        "raw_payload": event["raw_payload"]
    }


def _publish_alert(alert: Dict[str, Any]) -> str:
    if not SNS_TOPIC_ARN:
        raise ValueError("SNS_TOPIC_ARN environment variable is required")

    subject = f"[{alert['severity']}] {alert['machine_id']} {alert['sensor_type']}"
    response = SNS_CLIENT.publish(
        TopicArn=SNS_TOPIC_ARN,
        Subject=subject[:100],
        Message=json.dumps(alert, default=str)
    )
    return response.get("MessageId", "")


def _persist_alert(alert: Dict[str, Any]) -> None:
    DDB_CLIENT.put_item(
        TableName=ALERT_TABLE,
        Item={
            "deviceId": {"S": str(alert["machine_id"])},
            "timestamp": {"S": str(alert["generated_at"])},
            "sensorType": {"S": str(alert["sensor_type"])},
            "sensorCategory": {"S": "RuleEngine"},
            "unit": {"S": str(alert.get("sensor_unit", ""))},
            "value": {"N": str(alert.get("sensor_value", 0.0))},
            "status": {"S": str(alert["severity"])},
            "location": {"S": str(alert.get("plant_zone", ""))},
            "facilityId": {"S": "FACTORY-HYD-001"},
            "processedAt": {"S": str(alert["generated_at"])},
            "alertId": {"S": str(alert["alert_id"])},
            "warningThreshold": {"N": str(alert.get("warning_threshold", 0.0))},
            "criticalThreshold": {"N": str(alert.get("critical_threshold", 0.0))},
            "aiIncidentSummary": {"S": "[AI ADVISORY | Not a control action | Rule engine has final authority]"},
            "aiRiskScore": {"N": "0"},
            "llmConsensus": {"S": "RULE_ENGINE_ONLY"}
        }
    )


def _iter_records(event: Dict[str, Any]) -> List[Dict[str, Any]]:
    records = event.get("Records")
    if isinstance(records, list) and records:
        return records
    return [event]


class PoisonRecord(Exception):
    """A record that can never be processed (malformed body); retrying will not help."""


def _message_group(record: Dict[str, Any]) -> Optional[str]:
    attributes = record.get("attributes")
    if isinstance(attributes, dict):
        return attributes.get("MessageGroupId")
    return None


def _process_record(record: Dict[str, Any], rules: List[Dict[str, Any]], min_severity: str,
                    dedup_window: int, summary: Dict[str, int]) -> None:
    try:
        payload = _extract_payload(record)
    except (json.JSONDecodeError, TypeError) as exc:
        raise PoisonRecord(str(exc)) from exc
    canonical = _canonicalize_event(payload)

    matched_rules = [rule for rule in rules if _rule_matches(rule, canonical)]
    if not matched_rules:
        summary["no_rule_match"] += 1
        return

    alert = _build_alert(canonical, matched_rules)
    severity = alert["severity"]

    if not _should_publish(severity, min_severity):
        summary["alerts_below_min_severity"] += 1
        return

    key = _dedup_key(canonical, severity)
    if not _dedup_pass(key, dedup_window):
        summary["alerts_dedup_suppressed"] += 1
        return

    try:
        message_id = _publish_alert(alert)
    except Exception:
        # SNS failed: give the claim back so the SQS retry of this record is not suppressed
        # by our own failed attempt, then re-raise so the record is reported as failed.
        _dedup_release(key)
        raise
    summary["alerts_published"] += 1
    LOGGER.info("Published alert %s (%s)", message_id, alert["alert_id"])

    try:
        _persist_alert(alert)
    except Exception:  # pylint: disable=broad-except
        # Operators were already notified; retrying would only be suppressed by dedup
        # (or, without dedup, notify twice). Record and move on.
        summary["persist_failures"] += 1
        LOGGER.exception("Alert %s published but not persisted", alert["alert_id"])


def lambda_handler(event: Dict[str, Any], context: Any) -> Dict[str, Any]:
    """
    SQS (FIFO) -> rules -> dedup -> SNS + DynamoDB.

    Returns the SQS partial-batch shape {"batchItemFailures": [...]} (requires
    ReportBatchItemFailures on the event source mapping) so that only records that
    failed for a transient reason are redelivered. Malformed records are counted and
    dropped. For FIFO queues, once a record of a message group fails, every later
    record of that group in the batch is also returned as failed, unprocessed, so the
    group is retried in its original order.
    """
    config = _load_rules_config()
    rules = config.get("rules", [])
    min_severity = _min_publish_severity(config)
    dedup_window = _dedup_window_seconds(config)

    summary = {
        "records_received": 0,
        "alerts_published": 0,
        "alerts_dedup_suppressed": 0,
        "alerts_below_min_severity": 0,
        "no_rule_match": 0,
        "parse_failures": 0,
        "retryable_failures": 0,
        "persist_failures": 0,
        "skipped_for_group_order": 0
    }
    batch_item_failures: List[Dict[str, str]] = []
    failed_groups = set()

    for record in _iter_records(event):
        summary["records_received"] += 1
        message_id = record.get("messageId")
        group = _message_group(record)

        if group is not None and group in failed_groups:
            summary["skipped_for_group_order"] += 1
            if message_id:
                batch_item_failures.append({"itemIdentifier": message_id})
            continue

        try:
            _process_record(record, rules, min_severity, dedup_window, summary)
        except PoisonRecord as exc:
            summary["parse_failures"] += 1
            LOGGER.error("Dropping malformed record %s: %s", message_id, exc)
        except Exception as exc:  # pylint: disable=broad-except
            summary["retryable_failures"] += 1
            LOGGER.exception("Record %s failed, will be retried: %s", message_id, exc)
            if message_id:
                batch_item_failures.append({"itemIdentifier": message_id})
            if group is not None:
                failed_groups.add(group)

    LOGGER.info("Rule engine summary: %s", json.dumps(summary))
    return {
        "statusCode": 200,
        "body": json.dumps(summary),
        "batchItemFailures": batch_item_failures
    }
