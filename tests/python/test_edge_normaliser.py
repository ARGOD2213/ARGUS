import unittest
from datetime import datetime, timezone

import support  # noqa: F401  pylint: disable=unused-import

from edge.agent.normaliser import normalise


class NormaliserTests(unittest.TestCase):
    def test_canonical_payload_passes_through(self):
        event = normalise({
            "timestamp": 1765000000, "machine_id": "COMP-01", "machine_class": "Compressor",
            "sensor_type": "VIBRATION", "sensor_value": 7.4, "sensor_unit": "mm/s",
            "quality_tag": "good", "plant_zone": "Ammonia-Unit", "alert_severity": "warning",
        })
        self.assertEqual(event["timestamp_epoch"], 1765000000)
        self.assertEqual(event["timestamp"], "2025-12-06T05:46:40+00:00")
        self.assertEqual(event["sensor_type"], "VIBRATION")
        self.assertEqual(event["quality_tag"], "GOOD")
        self.assertEqual(event["alert_severity"], "WARNING")
        self.assertEqual(event["source"], "EDGE_AGENT")

    def test_aliases_units_and_inferred_fields(self):
        event = normalise({"ts": 1765000000000, "deviceId": "BFW-PUMP-02", "type": "vib", "val": "4.8", "unit": "MMS"})
        self.assertEqual(event["timestamp_epoch"], 1765000000)  # epoch millis
        self.assertEqual(event["machine_id"], "BFW-PUMP-02")
        self.assertEqual(event["sensor_type"], "VIBRATION")
        self.assertEqual(event["sensor_value"], 4.8)
        self.assertEqual(event["sensor_unit"], "mm/s")
        self.assertEqual(event["machine_class"], "Pump")
        self.assertEqual(event["plant_zone"], "Utilities")
        self.assertEqual(event["quality_tag"], "GOOD")
        self.assertEqual(event["alert_severity"], "NORMAL")

    def test_machine_and_type_from_mqtt_topic(self):
        event = normalise({"value": 30, "unit": "ppm"}, mqtt_topic="argus/sensors/NH3-AREA-01/nh3")
        self.assertEqual(event["machine_id"], "NH3-AREA-01")
        self.assertEqual(event["sensor_type"], "GAS_LEAK")
        self.assertEqual(event["sensor_unit"], "ppm")

    def test_iso_timestamps_with_and_without_zone_are_utc(self):
        z = normalise({"timestamp": "2026-01-01T00:00:00Z", "machine_id": "M", "type": "temp", "value": 1})
        naive = normalise({"timestamp": "2026-01-01T00:00:00", "machine_id": "M", "type": "temp", "value": 1})
        expected = int(datetime(2026, 1, 1, tzinfo=timezone.utc).timestamp())
        self.assertEqual(z["timestamp_epoch"], expected)
        self.assertEqual(naive["timestamp_epoch"], expected)

    def test_unknown_sensor_type_is_upper_cased(self):
        self.assertEqual(normalise({"machine_id": "M", "type": "flow_rate", "value": 1})["sensor_type"], "FLOW_RATE")

    def test_rejects_unusable_payloads(self):
        self.assertIsNone(normalise({"type": "temp", "value": 1}))  # no machine id anywhere
        self.assertIsNone(normalise({"machine_id": "   ", "type": "temp", "value": 1}, mqtt_topic=""))
        self.assertIsNone(normalise({"machine_id": "M", "value": 1}, mqtt_topic=""))  # no type
        self.assertIsNone(normalise({"machine_id": "M", "type": "temp"}))  # no value
        self.assertIsNone(normalise({"machine_id": "M", "type": "temp", "value": "hot"}))
        self.assertIsNone(normalise({"machine_id": "M", "type": "temp", "value": "nan"}))
        self.assertIsNone(normalise({"machine_id": "M", "type": "temp", "value": float("inf")}))
        self.assertIsNone(normalise({"machine_id": "M", "type": "temp", "value": 1, "timestamp": "yesterday"}))


if __name__ == "__main__":
    unittest.main()
