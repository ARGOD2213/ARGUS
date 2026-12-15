import os
import unittest

import support  # noqa: F401  pylint: disable=unused-import

from edge.agent import sqs_forwarder
from edge.agent.ring_buffer import RingBuffer


class FakeSqs:
    def __init__(self, fail_ids=(), error=None):
        self.fail_ids = set(fail_ids)
        self.error = error
        self.batches = []

    def send_message_batch(self, QueueUrl, Entries):  # noqa: N803  pylint: disable=invalid-name
        self.batches.append(Entries)
        if self.error:
            raise self.error
        ok = [{"Id": e["Id"]} for e in Entries if e["Id"] not in self.fail_ids]
        failed = [{"Id": e["Id"], "Code": "X"} for e in Entries if e["Id"] in self.fail_ids]
        return {"Successful": ok, "Failed": failed}


class SqsForwarderTests(unittest.TestCase):
    def setUp(self):
        self.buffer = RingBuffer(db_path=os.path.join(support.temp_dir(), "b.db"))
        self.forwarder = sqs_forwarder.SqsForwarder(self.buffer)
        self.sqs = FakeSqs()
        self.forwarder.sqs = self.sqs
        self._old_url = sqs_forwarder.SQS_QUEUE_URL
        sqs_forwarder.SQS_QUEUE_URL = "https://sqs.local/000000000000/iot-events.fifo"

    def tearDown(self):
        sqs_forwarder.SQS_QUEUE_URL = self._old_url

    def test_dedup_id_is_stable_and_content_based(self):
        a = sqs_forwarder.dedup_id({"machine_id": "M", "v": 1, "t": "x"})
        self.assertEqual(a, sqs_forwarder.dedup_id({"t": "x", "v": 1, "machine_id": "M"}))
        self.assertNotEqual(a, sqs_forwarder.dedup_id({"machine_id": "M", "v": 2, "t": "x"}))
        self.assertLessEqual(len(a), 128)

    def test_message_group_id_is_always_valid_for_fifo(self):
        self.assertEqual(sqs_forwarder.message_group_id({"machine_id": " COMP-01 "}), "COMP-01")
        self.assertEqual(sqs_forwarder.message_group_id({"machine_id": None}), "default")
        self.assertEqual(sqs_forwarder.message_group_id({"machine_id": "   "}), "default")
        self.assertEqual(sqs_forwarder.message_group_id({}), "default")
        self.assertEqual(len(sqs_forwarder.message_group_id({"machine_id": "M" * 300})), 128)

    def test_resend_after_ambiguous_failure_reuses_dedup_ids(self):
        self.buffer.write({"machine_id": "COMP-01", "sensor_value": 1})
        self.sqs.error = TimeoutError("read timeout")
        self.forwarder.drain_once()
        self.assertFalse(self.forwarder.cloud_available)

        self.sqs.error = None
        self.forwarder.drain_once()

        first, second = self.sqs.batches
        self.assertEqual(first[0]["MessageDeduplicationId"], second[0]["MessageDeduplicationId"])
        self.assertTrue(self.forwarder.cloud_available)
        self.assertEqual(self.buffer.get_unreplayed(), [])

    def test_messages_grouped_per_machine_in_buffer_order(self):
        for machine, seq in [("A", 1), ("B", 1), ("A", 2)]:
            self.buffer.write({"machine_id": machine, "seq": seq})
        self.forwarder.drain_once()
        entries = self.sqs.batches[0]
        self.assertEqual([e["MessageGroupId"] for e in entries], ["A", "B", "A"])
        self.assertNotIn("_buf_id", entries[0]["MessageBody"])

    def test_only_successful_entries_are_marked_replayed(self):
        for seq in range(3):
            self.buffer.write({"machine_id": "A", "seq": seq})
        ids = [e["_buf_id"] for e in self.buffer.get_unreplayed()]
        self.sqs.fail_ids = {str(ids[1])}

        self.forwarder.drain_once()

        self.assertFalse(self.forwarder.last_send_ok)
        self.assertEqual([e["seq"] for e in self.buffer.get_unreplayed()], [1])

    def test_missing_queue_url_keeps_events_buffered(self):
        sqs_forwarder.SQS_QUEUE_URL = ""
        self.buffer.write({"machine_id": "A"})
        self.forwarder.drain_once()
        self.assertEqual(self.sqs.batches, [])
        self.assertFalse(self.forwarder.cloud_available)
        self.assertEqual(len(self.buffer.get_unreplayed()), 1)


if __name__ == "__main__":
    unittest.main()
