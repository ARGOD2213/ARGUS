import os
import sqlite3
import time
import unittest

import support  # noqa: F401  pylint: disable=unused-import

from edge.agent.ring_buffer import RingBuffer


class RingBufferTests(unittest.TestCase):
    def setUp(self):
        self.path = os.path.join(support.temp_dir(), "buffer.db")
        self.buffer = RingBuffer(db_path=self.path, max_hours=1)

    def test_events_round_trip_with_buffer_id(self):
        self.assertTrue(self.buffer.write({"machine_id": "M1", "sensor_value": 1.5}))
        events = self.buffer.get_unreplayed()
        self.assertEqual(len(events), 1)
        self.assertEqual(events[0]["machine_id"], "M1")
        self.assertEqual(events[0]["sensor_value"], 1.5)
        self.assertIsInstance(events[0]["_buf_id"], int)

    def test_replay_order_is_insertion_order_even_within_one_second(self):
        for i in range(20):
            self.buffer.write({"seq": i})
        self.assertEqual([e["seq"] for e in self.buffer.get_unreplayed(limit=20)], list(range(20)))

    def test_limit_returns_oldest_first(self):
        for i in range(5):
            self.buffer.write({"seq": i})
        self.assertEqual([e["seq"] for e in self.buffer.get_unreplayed(limit=2)], [0, 1])

    def test_marked_events_are_not_replayed_again(self):
        for i in range(3):
            self.buffer.write({"seq": i})
        first = self.buffer.get_unreplayed(limit=2)
        self.buffer.mark_replayed([e["_buf_id"] for e in first])
        self.assertEqual([e["seq"] for e in self.buffer.get_unreplayed()], [2])
        self.buffer.mark_replayed([])  # no-op

    def test_purge_removes_only_old_replayed_events(self):
        for i in range(3):
            self.buffer.write({"seq": i})
        ids = [e["_buf_id"] for e in self.buffer.get_unreplayed()]
        self.buffer.mark_replayed(ids[:2])
        old = int(time.time()) - 2 * 3600
        with sqlite3.connect(self.path) as conn:
            conn.execute("UPDATE sensor_events SET created_at = ?", (old,))

        self.buffer.purge_old()

        stats = self.buffer.stats()
        self.assertEqual(stats["total_events"], 1)  # the unreplayed old event survives
        self.assertEqual(stats["unreplayed_events"], 1)
        self.assertEqual(stats["oldest_unreplayed"], old)
        self.assertEqual(stats["max_hours"], 1)

    def test_buffer_survives_restart(self):
        self.buffer.write({"seq": 1})
        reopened = RingBuffer(db_path=self.path, max_hours=1)
        self.assertEqual([e["seq"] for e in reopened.get_unreplayed()], [1])

    def test_write_failure_returns_false(self):
        self.assertFalse(self._write_with_broken_db())

    def _write_with_broken_db(self):
        with sqlite3.connect(self.path) as conn:
            conn.execute("DROP TABLE sensor_events")
        return self.buffer.write({"seq": 1})


if __name__ == "__main__":
    unittest.main()
