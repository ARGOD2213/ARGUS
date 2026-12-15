"""MQTT callback wiring of the edge agent: parse -> normalise -> persist -> local fallback."""
import json
import sys
import types
import unittest
from unittest import mock

import support  # noqa: F401  pylint: disable=unused-import


def _install_paho_stand_in() -> None:
    try:
        import paho.mqtt.client  # noqa: F401  pylint: disable=unused-import,import-outside-toplevel
        return
    except ImportError:
        pass
    paho = types.ModuleType("paho")
    paho_mqtt = types.ModuleType("paho.mqtt")
    paho_client = types.ModuleType("paho.mqtt.client")
    paho_client.Client = mock.MagicMock
    paho.mqtt = paho_mqtt
    paho_mqtt.client = paho_client
    sys.modules.update({"paho": paho, "paho.mqtt": paho_mqtt, "paho.mqtt.client": paho_client})


_install_paho_stand_in()

from edge.agent import main  # noqa: E402  pylint: disable=wrong-import-position


def mqtt_message(payload, topic="argus/plant/NH3-AREA-01/gas_leak"):
    body = payload if isinstance(payload, bytes) else json.dumps(payload).encode("utf-8")
    return types.SimpleNamespace(payload=body, topic=topic)


VALID = {"machine_id": "NH3-AREA-01", "sensor_type": "GAS_LEAK", "sensor_value": 30,
         "sensor_unit": "ppm", "timestamp": "2026-01-01T00:00:00Z"}


class OnMqttMessageTests(unittest.TestCase):

    def setUp(self):
        self.ring_buffer = mock.Mock()
        self.ring_buffer.write.return_value = True
        self.local_rules = mock.Mock()
        self.local_rules.evaluate.return_value = None
        self.forwarder = mock.Mock(cloud_available=True)
        patcher = mock.patch.dict(main._components, {
            "ring_buffer": self.ring_buffer,
            "local_rules": self.local_rules,
            "forwarder": self.forwarder,
        }, clear=True)
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_malformed_payload_is_dropped(self):
        main.on_mqtt_message(None, None, mqtt_message(b"{not json"))
        main.on_mqtt_message(None, None, mqtt_message(b"\xff\xfe"))
        self.ring_buffer.write.assert_not_called()
        self.local_rules.evaluate.assert_not_called()

    def test_event_rejected_by_normaliser_is_not_persisted(self):
        with mock.patch.object(main, "normalise", return_value=None):
            main.on_mqtt_message(None, None, mqtt_message(VALID))
        self.ring_buffer.write.assert_not_called()

    def test_valid_event_is_persisted_and_cloud_has_authority(self):
        main.on_mqtt_message(None, None, mqtt_message(VALID))
        self.ring_buffer.write.assert_called_once()
        written = self.ring_buffer.write.call_args.args[0]
        self.assertEqual(written["sensor_value"], 30.0)
        # While the cloud path is up the Lambda rule engine decides; no local alert.
        self.local_rules.evaluate.assert_not_called()

    def test_local_rules_run_only_when_cloud_is_unavailable(self):
        self.forwarder.cloud_available = False
        self.local_rules.evaluate.return_value = {"severity": "CRITICAL"}
        with self.assertLogs("argus.edge", level="WARNING") as logs:
            main.on_mqtt_message(None, None, mqtt_message(VALID))
        self.local_rules.evaluate.assert_called_once()
        self.assertTrue(any("LOCAL_ALERT" in line for line in logs.output))

    def test_ring_buffer_failure_still_evaluates_local_rules(self):
        self.ring_buffer.write.return_value = False
        self.forwarder.cloud_available = False
        main.on_mqtt_message(None, None, mqtt_message(VALID))
        self.local_rules.evaluate.assert_called_once()


if __name__ == "__main__":
    unittest.main()
