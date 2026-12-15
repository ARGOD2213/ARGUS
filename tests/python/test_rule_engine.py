import io
import json
import unittest

import support

REAL_RULES = json.loads((support.REPO_ROOT / "lambda" / "rule_engine" / "config" / "rules.json").read_text())


class FakeS3:
    def __init__(self, config=None, error=None):
        self.config = config
        self.error = error
        self.calls = 0

    def get_object(self, Bucket, Key):  # noqa: N803  pylint: disable=invalid-name
        self.calls += 1
        if self.error:
            raise self.error
        return {"Body": io.BytesIO(json.dumps(self.config).encode("utf-8"))}


class FakeSns:
    def __init__(self, error=None):
        self.error = error
        self.published = []

    def publish(self, **kwargs):
        if self.error:
            raise self.error
        self.published.append(kwargs)
        return {"MessageId": f"sns-{len(self.published)}"}


class FakeDynamo:
    """Implements the conditional put used for dedup plus plain puts for alerts."""

    def __init__(self, persist_error=None):
        self.dedup = {}
        self.alerts = []
        self.deleted = []
        self.persist_error = persist_error

    def put_item(self, TableName, Item, **kwargs):  # noqa: N803  pylint: disable=invalid-name
        if "ConditionExpression" in kwargs:
            key = Item["dedup_key"]["S"]
            now = int(kwargs["ExpressionAttributeValues"][":now"]["N"])
            existing = self.dedup.get(key)
            if existing is not None and existing >= now:
                raise support.client_error("ConditionalCheckFailedException")
            self.dedup[key] = int(Item["expires_at"]["N"])
            return {}
        if self.persist_error:
            raise self.persist_error
        self.alerts.append(Item)
        return {}

    def delete_item(self, TableName, Key):  # noqa: N803  pylint: disable=invalid-name
        self.deleted.append(Key["dedup_key"]["S"])
        self.dedup.pop(Key["dedup_key"]["S"], None)
        return {}


def sqs_record(message_id, payload, group=None):
    record = {"messageId": message_id, "body": json.dumps(payload) if not isinstance(payload, str) else payload}
    if group is not None:
        record["attributes"] = {"MessageGroupId": group}
    return record


def reading(machine="NH3-AREA-01", sensor="GAS_LEAK", value=40.0, machine_class=""):
    return {"machine_id": machine, "sensor_type": sensor, "sensor_value": value, "machine_class": machine_class}


class RuleEngineTestCase(unittest.TestCase):
    def setUp(self):
        self.h = support.load_rule_engine()
        self.s3 = FakeS3(REAL_RULES)
        self.sns = FakeSns()
        self.ddb = FakeDynamo()
        self.h.S3_CLIENT = self.s3
        self.h.SNS_CLIENT = self.sns
        self.h.DDB_CLIENT = self.ddb
        self.h.SNS_TOPIC_ARN = "arn:aws:sns:ap-south-1:000000000000:alerts"
        self.h.DEDUP_TABLE = "dedup"
        self.h.PUBLISH_MIN_SEVERITY_ENV = ""
        self.h.DEDUP_WINDOW_ENV = ""

    def run_batch(self, *records):
        result = self.h.lambda_handler({"Records": list(records)}, None)
        return json.loads(result["body"]), [f["itemIdentifier"] for f in result["batchItemFailures"]]


class OperatorAndMatchingTests(RuleEngineTestCase):
    def test_operators(self):
        m = self.h._operator_match
        self.assertTrue(m("gt", 5, 4))
        self.assertFalse(m("GT", 4, 4))
        self.assertTrue(m("GTE", 4, 4))
        self.assertTrue(m("LT", 3, 4))
        self.assertTrue(m("LTE", 4, 4))
        self.assertTrue(m("EQ", 4, 4))
        self.assertTrue(m("NEQ", 5, 4))
        with self.assertRaises(ValueError):
            m("BETWEEN", 1, 2)

    def test_rule_filters_on_sensor_type_machine_class_and_value(self):
        rule = {"sensor_type": "VIBRATION", "machine_class": "Compressor", "operator": "GT", "threshold": 7.1}
        canon = self.h._canonicalize_event
        self.assertTrue(self.h._rule_matches(rule, canon(reading("C1", "vibration", 8, "compressor"))))
        self.assertFalse(self.h._rule_matches(rule, canon(reading("P1", "VIBRATION", 8, "Pump"))))
        self.assertFalse(self.h._rule_matches(rule, canon(reading("C1", "TEMPERATURE", 8, "Compressor"))))
        self.assertFalse(self.h._rule_matches(rule, canon(reading("C1", "VIBRATION", 7.1, "Compressor"))))
        self.assertFalse(self.h._rule_matches(rule, canon(reading("C1", "VIBRATION", None, "Compressor"))))
        self.assertFalse(self.h._rule_matches({**rule, "threshold": "n/a"}, canon(reading("C1", "VIBRATION", 99, "Compressor"))))

    def test_highest_severity_then_highest_threshold_wins(self):
        rules = [
            {"id": "w", "severity": "WARNING", "threshold": 100},
            {"id": "c-low", "severity": "CRITICAL", "threshold": 10},
            {"id": "c-high", "severity": "CRITICAL", "threshold": 20},
        ]
        self.assertEqual(self.h._pick_highest_severity_rule(rules)["id"], "c-high")

    def test_canonicalises_alias_fields(self):
        canon = self.h._canonicalize_event({"deviceId": " COMP-01 ", "sensorType": "vibration", "value": "7.5",
                                            "unit": "mm/s", "location": "Ammonia-Unit", "machineClass": "Compressor"})
        self.assertEqual(canon["machine_id"], "COMP-01")
        self.assertEqual(canon["sensor_type"], "VIBRATION")
        self.assertEqual(canon["sensor_value"], 7.5)
        self.assertEqual(canon["plant_zone"], "Ammonia-Unit")
        self.assertEqual(canon["machine_class"], "Compressor")
        self.assertIsNone(self.h._canonicalize_event({"value": "abc"})["sensor_value"])


class PayloadExtractionTests(RuleEngineTestCase):
    def test_sqs_string_body(self):
        self.assertEqual(self.h._extract_payload({"body": '{"a": 1}'}), {"a": 1})

    def test_single_quoted_and_double_encoded_bodies(self):
        self.assertEqual(self.h._extract_payload({"body": "{'a': 1}"}), {"a": 1})
        self.assertEqual(self.h._extract_payload({"body": json.dumps(json.dumps({"a": 1}))}), {"a": 1})

    def test_sns_envelope_is_unwrapped(self):
        body = json.dumps({"Message": json.dumps({"machine_id": "M1"})})
        self.assertEqual(self.h._extract_payload({"body": body}), {"machine_id": "M1"})

    def test_direct_invocation_and_dict_body(self):
        self.assertEqual(self.h._extract_payload({"machine_id": "M1"}), {"machine_id": "M1"})
        self.assertEqual(self.h._extract_payload({"body": {"machine_id": "M2"}}), {"machine_id": "M2"})

    def test_garbage_body_raises(self):
        with self.assertRaises(json.JSONDecodeError):
            self.h._extract_payload({"body": "not json at all"})


class ConfigTests(RuleEngineTestCase):
    def test_dedup_window_env_has_floor_of_60_seconds(self):
        self.h.DEDUP_WINDOW_ENV = "5"
        self.assertEqual(self.h._dedup_window_seconds({}), 60)
        self.h.DEDUP_WINDOW_ENV = "bogus"
        self.assertEqual(self.h._dedup_window_seconds({"dedup_window_seconds": 300}), 300)

    def test_min_severity_env_overrides_config(self):
        self.assertEqual(self.h._min_publish_severity({"publish_min_severity": "critical"}), "CRITICAL")
        self.h.PUBLISH_MIN_SEVERITY_ENV = "P1"
        self.assertEqual(self.h._min_publish_severity({"publish_min_severity": "WARNING"}), "P1")

    def test_rules_are_cached_between_invocations(self):
        self.h._load_rules_config()
        self.h._load_rules_config()
        self.assertEqual(self.s3.calls, 1)

    def test_stale_rules_are_used_when_refresh_fails(self):
        first = self.h._load_rules_config()
        self.s3.error = support.client_error("AccessDenied")
        self.assertIs(self.h._load_rules_config(force_refresh=True), first)

    def test_missing_rules_with_no_cache_fails_the_invocation(self):
        self.s3.error = support.client_error("NoSuchKey")
        with self.assertRaises(Exception):
            self.h.lambda_handler({"Records": [sqs_record("m1", reading())]}, None)

    def test_rulepack_without_rules_array_is_rejected(self):
        self.s3.config = {"version": "x"}
        with self.assertRaises(ValueError):
            self.h._load_rules_config(force_refresh=True)


class DedupTests(RuleEngineTestCase):
    def test_no_table_means_no_dedup(self):
        self.h.DEDUP_TABLE = ""
        self.assertTrue(self.h._dedup_pass("k", 600))
        self.assertTrue(self.h._dedup_pass("k", 600))

    def test_second_claim_inside_window_is_suppressed(self):
        self.assertTrue(self.h._dedup_pass("k", 600))
        self.assertFalse(self.h._dedup_pass("k", 600))

    def test_unexpected_dynamo_errors_propagate(self):
        class Broken(FakeDynamo):
            def put_item(self, **kwargs):
                raise support.client_error("ProvisionedThroughputExceededException")
        self.h.DDB_CLIENT = Broken()
        with self.assertRaises(Exception):
            self.h._dedup_pass("k", 600)


class HandlerTests(RuleEngineTestCase):
    def test_critical_reading_is_published_and_persisted(self):
        summary, failures = self.run_batch(sqs_record("m1", reading(value=40)))

        self.assertEqual(summary["alerts_published"], 1)
        self.assertEqual(failures, [])
        alert = json.loads(self.sns.published[0]["Message"])
        self.assertEqual(alert["severity"], "CRITICAL")
        self.assertIn("NH3_AREA_PPM_GT_25", alert["matched_rule_ids"])
        self.assertTrue(self.sns.published[0]["Subject"].startswith("[CRITICAL]"))
        self.assertLessEqual(len(self.sns.published[0]["Subject"]), 100)
        self.assertEqual(self.ddb.alerts[0]["status"]["S"], "CRITICAL")
        self.assertEqual(self.ddb.alerts[0]["llmConsensus"]["S"], "RULE_ENGINE_ONLY")

    def test_normal_reading_matches_no_rule(self):
        summary, _ = self.run_batch(sqs_record("m1", reading(value=5)))
        self.assertEqual(summary["no_rule_match"], 1)
        self.assertEqual(self.sns.published, [])

    def test_below_min_severity_is_not_published(self):
        self.h.PUBLISH_MIN_SEVERITY_ENV = "CRITICAL"
        summary, _ = self.run_batch(sqs_record("m1", reading("BFW-PUMP-01", "VIBRATION", 5.0, "Pump")))
        self.assertEqual(summary["alerts_below_min_severity"], 1)
        self.assertEqual(self.sns.published, [])

    def test_duplicate_and_redelivered_records_notify_once(self):
        summary, failures = self.run_batch(
            sqs_record("m1", reading(value=40)),
            sqs_record("m2", reading(value=45)),
            sqs_record("m1", reading(value=40)),  # SQS redelivery of the same message
        )
        self.assertEqual(summary["alerts_published"], 1)
        self.assertEqual(summary["alerts_dedup_suppressed"], 2)
        self.assertEqual(failures, [])
        self.assertEqual(len(self.sns.published), 1)

    def test_malformed_record_is_dropped_not_retried(self):
        summary, failures = self.run_batch(sqs_record("bad", "{{{"), sqs_record("ok", reading(value=40)))
        self.assertEqual(summary["parse_failures"], 1)
        self.assertEqual(summary["alerts_published"], 1)
        self.assertEqual(failures, [])

    def test_publish_failure_is_retried_and_dedup_claim_released(self):
        self.sns.error = support.client_error("InternalError")

        summary, failures = self.run_batch(sqs_record("m1", reading(value=40)))

        self.assertEqual(failures, ["m1"])
        self.assertEqual(summary["retryable_failures"], 1)
        self.assertEqual(self.ddb.dedup, {})
        self.assertEqual(self.ddb.deleted, ["NH3-AREA-01#GAS_LEAK#CRITICAL"])

        # The redelivered message now succeeds instead of being suppressed by its own claim.
        self.sns.error = None
        summary, failures = self.run_batch(sqs_record("m1", reading(value=40)))
        self.assertEqual(summary["alerts_published"], 1)
        self.assertEqual(failures, [])

    def test_persist_failure_after_publish_is_not_retried(self):
        self.ddb.persist_error = support.client_error("InternalServerError")
        summary, failures = self.run_batch(sqs_record("m1", reading(value=40)))
        self.assertEqual(summary["alerts_published"], 1)
        self.assertEqual(summary["persist_failures"], 1)
        self.assertEqual(failures, [])

    def test_fifo_group_after_failure_is_returned_unprocessed_in_order(self):
        calls = []

        class FlakySns(FakeSns):
            def publish(self, **kwargs):
                alert = json.loads(kwargs["Message"])
                calls.append(alert["machine_id"])
                if alert["machine_id"] == "NH3-A" and len(calls) == 1:
                    raise support.client_error("Throttling")
                return super().publish(**kwargs)

        self.h.SNS_CLIENT = FlakySns()
        summary, failures = self.run_batch(
            sqs_record("a1", reading("NH3-A", value=40), group="NH3-A"),
            sqs_record("b1", reading("NH3-B", value=40), group="NH3-B"),
            sqs_record("a2", reading("NH3-A", "BEARING_TEMPERATURE", 80), group="NH3-A"),
        )

        self.assertEqual(failures, ["a1", "a2"])
        self.assertEqual(summary["skipped_for_group_order"], 1)
        self.assertEqual(calls, ["NH3-A", "NH3-B"])  # a2 never evaluated ahead of a1

    def test_returns_partial_batch_response_shape(self):
        result = self.h.lambda_handler({"Records": [sqs_record("m1", reading(value=1))]}, None)
        self.assertEqual(result["statusCode"], 200)
        self.assertEqual(result["batchItemFailures"], [])


if __name__ == "__main__":
    unittest.main()
