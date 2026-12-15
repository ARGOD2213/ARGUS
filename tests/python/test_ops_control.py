"""Ops control Lambda: auth, routing, uptime and edge heartbeat status. AWS is mocked."""
import base64
import datetime
import importlib.util
import json
import sys
import types
import unittest
from unittest import mock

import support


def _install_dynamodb_conditions_stand_in() -> None:
    try:
        import boto3.dynamodb.conditions  # noqa: F401  pylint: disable=unused-import,import-outside-toplevel
        return
    except ImportError:
        pass

    class Attr:  # minimal shape: Attr(name).begins_with(prefix)
        def __init__(self, name):
            self.name = name

        def begins_with(self, prefix):
            return ("begins_with", self.name, prefix)

    dynamodb = types.ModuleType("boto3.dynamodb")
    conditions = types.ModuleType("boto3.dynamodb.conditions")
    conditions.Attr = Attr
    dynamodb.conditions = conditions
    sys.modules["boto3"].dynamodb = dynamodb
    sys.modules["boto3.dynamodb"] = dynamodb
    sys.modules["boto3.dynamodb.conditions"] = conditions


_install_dynamodb_conditions_stand_in()


def load_ops_control():
    path = support.REPO_ROOT / "lambda" / "ops_control" / "handler.py"
    spec = importlib.util.spec_from_file_location("argus_ops_control_handler", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def http_event(path, method="POST", body=None, headers=None, b64=False):
    event = {"requestContext": {"http": {"method": method, "path": path}},
             "headers": headers or {}}
    if body is not None:
        raw = body if isinstance(body, str) else json.dumps(body)
        event["body"] = base64.b64encode(raw.encode()).decode() if b64 else raw
        event["isBase64Encoded"] = b64
    return event


NOW = datetime.datetime.now(datetime.timezone.utc)


class OpsControlTests(unittest.TestCase):

    def setUp(self):
        self.ops = load_ops_control()
        self.ops.ec2 = mock.Mock()
        self.ops.ssm = mock.Mock()
        self.ops.ssm.get_parameter.return_value = {"Parameter": {"Value": "s3cret"}}
        self.ops._cached_password = None
        self.set_instance("stopped")
        self.table = mock.Mock()
        self.table.scan.return_value = {"Items": []}
        resource = mock.Mock()
        resource.Table.return_value = self.table
        patcher = mock.patch.object(self.ops.boto3, "resource", return_value=resource, create=True)
        patcher.start()
        self.addCleanup(patcher.stop)

    def set_instance(self, state, launch=None):
        instance = {"State": {"Name": state}}
        if launch is not None:
            instance["LaunchTime"] = launch
        self.ops.ec2.describe_instances.return_value = {"Reservations": [{"Instances": [instance]}]}

    def call(self, *args, **kwargs):
        response = self.ops.lambda_handler(http_event(*args, **kwargs), None)
        return response["statusCode"], json.loads(response["body"])

    # ── auth ────────────────────────────────────────────────────────────────

    def test_wrong_or_missing_password_is_rejected_and_nothing_is_started(self):
        for body in ({"password": "nope"}, {}, {"password": 12345}, "[1, 2]", "{not json"):
            with self.subTest(body=body):
                code, _ = self.call("/ops/start", body=body)
                self.assertEqual(code, 401)
        self.ops.ec2.start_instances.assert_not_called()

    def test_empty_stored_password_never_authenticates(self):
        self.ops.ssm.get_parameter.return_value = {"Parameter": {"Value": ""}}
        code, _ = self.call("/ops/stop", body={"password": ""})
        self.assertEqual(code, 401)
        self.ops.ec2.stop_instances.assert_not_called()

    def test_password_accepted_from_body_header_or_base64_body(self):
        self.assertEqual(self.call("/ops/start", body={"password": "s3cret"})[0], 200)
        self.assertEqual(self.call("/ops/start", headers={"X-Ops-Password": "s3cret"})[0], 200)
        self.assertEqual(self.call("/ops/start", body={"password": "s3cret"}, b64=True)[0], 200)
        self.ops.ssm.get_parameter.assert_called_once()  # cached after first read

    # ── routing ─────────────────────────────────────────────────────────────

    def test_start_only_acts_on_a_stopped_instance(self):
        code, body = self.call("/ops/start", body={"password": "s3cret"})
        self.assertEqual(code, 200)
        self.ops.ec2.start_instances.assert_called_once()

        self.ops.ec2.start_instances.reset_mock()
        self.set_instance("running", NOW)
        code, body = self.call("/ops/start", body={"password": "s3cret"})
        self.assertIn("no action taken", body["message"])
        self.ops.ec2.start_instances.assert_not_called()

    def test_status_is_public_and_options_short_circuits(self):
        self.assertEqual(self.call("/ops/status", method="GET")[0], 200)
        self.assertEqual(self.call("/ops/stop", method="OPTIONS")[0], 200)
        self.ops.ec2.stop_instances.assert_not_called()
        self.ops.ssm.get_parameter.assert_not_called()

    def test_unknown_route_is_404_after_auth(self):
        self.assertEqual(self.call("/ops/reboot", body={"password": "s3cret"})[0], 404)

    # ── status ──────────────────────────────────────────────────────────────

    def test_uptime_does_not_wrap_after_a_day(self):
        self.set_instance("running", NOW - datetime.timedelta(days=1, minutes=5))
        _, body = self.call("/ops/status", method="GET")
        self.assertGreaterEqual(body["uptimeMinutes"], 24 * 60 + 5)

    def test_edge_status_reads_every_scan_page(self):
        fresh = (NOW - datetime.timedelta(seconds=30)).isoformat().replace("+00:00", "Z")
        stale = (NOW - datetime.timedelta(hours=2)).isoformat().replace("+00:00", "Z")
        self.table.scan.side_effect = [
            {"Items": [{"timestamp": stale}], "LastEvaluatedKey": {"k": 1}},
            {"Items": [{"timestamp": fresh}]},
        ]
        _, body = self.call("/ops/status", method="GET")
        self.assertEqual(body["edgeStatus"], "ONLINE")
        self.assertEqual(self.table.scan.call_args_list[1].kwargs["ExclusiveStartKey"], {"k": 1})

    def test_edge_status_offline_and_unknown(self):
        stale = (NOW - datetime.timedelta(minutes=10)).isoformat().replace("+00:00", "Z")
        self.table.scan.return_value = {"Items": [{"timestamp": stale}]}
        self.assertEqual(self.call("/ops/status", method="GET")[1]["edgeStatus"], "OFFLINE")
        self.table.scan.return_value = {"Items": []}
        self.assertEqual(self.call("/ops/status", method="GET")[1]["edgeStatus"], "UNKNOWN")
        self.table.scan.side_effect = RuntimeError("throttled")
        self.assertEqual(self.call("/ops/status", method="GET")[1]["edgeStatus"], "UNKNOWN")


if __name__ == "__main__":
    unittest.main()
