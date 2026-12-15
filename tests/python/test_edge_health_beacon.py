"""Edge health beacon: heartbeat payload, partial failures, loop resilience and the
contract with the ops control Lambda that turns heartbeats into ONLINE/OFFLINE."""
import json
import threading
import unittest
from unittest import mock

import support  # noqa: F401  pylint: disable=unused-import

from edge.agent import health_beacon
from test_ops_control import load_ops_control


class HealthBeaconTests(unittest.TestCase):

    def setUp(self):
        self.sns = mock.Mock()
        self.table = mock.Mock()
        ddb = mock.Mock()
        ddb.Table.return_value = self.table
        for name, value in (("client", mock.Mock(return_value=self.sns)),
                            ("resource", mock.Mock(return_value=ddb))):
            patcher = mock.patch.object(health_beacon.boto3, name, value, create=True)
            patcher.start()
            self.addCleanup(patcher.stop)
        patcher = mock.patch.object(health_beacon, "SNS_TOPIC_ARN", "arn:aws:sns:ap-south-1:000000000000:test")
        patcher.start()
        self.addCleanup(patcher.stop)
        self.beacon = health_beacon.HealthBeacon()

    def stored_item(self):
        return self.table.put_item.call_args.kwargs["Item"]

    def test_heartbeat_goes_to_sns_and_dynamodb(self):
        self.assertTrue(self.beacon.send_once({"pending": 3}))
        message = json.loads(self.sns.publish.call_args.kwargs["Message"])
        self.assertEqual(message["type"], "EDGE_HEARTBEAT")
        self.assertEqual(message["ringBuffer"], {"pending": 3})
        item = self.stored_item()
        self.assertTrue(item["alertId"].startswith("edge_heartbeat#" + self.beacon.edge_id + "#"))
        self.assertEqual(item["timestamp"], message["timestamp"])

    def test_one_sink_is_enough(self):
        self.sns.publish.side_effect = RuntimeError("sns down")
        self.assertTrue(self.beacon.send_once())
        self.sns.publish.side_effect = None
        self.table.put_item.side_effect = RuntimeError("ddb down")
        self.assertTrue(self.beacon.send_once())
        self.sns.publish.side_effect = RuntimeError("sns down")
        self.assertFalse(self.beacon.send_once())

    def test_missing_topic_still_records_heartbeat(self):
        with mock.patch.object(health_beacon, "SNS_TOPIC_ARN", ""):
            self.assertTrue(self.beacon.send_once())
        self.sns.publish.assert_not_called()
        self.table.put_item.assert_called_once()

    def test_broken_ring_buffer_stats_do_not_kill_the_beacon(self):
        ring_buffer = mock.Mock()
        ring_buffer.stats.side_effect = RuntimeError("database is locked")
        self.assertTrue(self.beacon.beat(ring_buffer))
        self.assertEqual(json.loads(self.sns.publish.call_args.kwargs["Message"])["ringBuffer"],
                         {"error": "stats_unavailable"})

    def test_stop_ends_the_loop_without_waiting_for_the_interval(self):
        self.beacon.interval = 3600
        worker = threading.Thread(target=self.beacon.run_forever, daemon=True)
        worker.start()
        self.beacon.stop()
        worker.join(timeout=2)
        self.assertFalse(worker.is_alive())
        self.assertGreaterEqual(self.table.put_item.call_count, 1)

    def test_fresh_heartbeat_reads_as_online_in_ops_control(self):
        self.beacon.send_once()
        ops = load_ops_control()
        ops.ec2 = mock.Mock()
        ops.ec2.describe_instances.return_value = {
            "Reservations": [{"Instances": [{"State": {"Name": "stopped"}}]}]}
        ops_table = mock.Mock()
        ops_table.scan.return_value = {"Items": [self.stored_item()]}
        resource = mock.Mock()
        resource.Table.return_value = ops_table
        with mock.patch.object(ops.boto3, "resource", return_value=resource, create=True):
            self.assertEqual(ops.get_status()["edgeStatus"], "ONLINE")


if __name__ == "__main__":
    unittest.main()
