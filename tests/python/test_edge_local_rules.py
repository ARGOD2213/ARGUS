import json
import os
import unittest

import support  # noqa: F401  pylint: disable=unused-import

from edge.agent.local_rules import LocalRuleEngine


def event(machine, sensor, value, machine_class=""):
    return {"machine_id": machine, "sensor_type": sensor, "sensor_value": value,
            "machine_class": machine_class, "sensor_unit": "x", "plant_zone": "Z"}


class LocalRulesWithCloudRulepackTests(unittest.TestCase):
    """The edge fallback must give the same verdicts as the Lambda for the shared rules.json."""

    def setUp(self):
        self.engine = LocalRuleEngine(rules_path=os.environ["RULES_PATH"])
        self.engine.alert_log_path = os.path.join(support.temp_dir(), "edge-alerts.jsonl")

    def test_critical_gas_leak(self):
        alert = self.engine.evaluate(event("NH3-AREA-01", "gas_leak", 30))
        self.assertEqual(alert["severity"], "CRITICAL")
        self.assertEqual(alert["ruleId"], "NH3_AREA_PPM_GT_25")
        self.assertIn("Rule engine has final authority", alert["note"])

    def test_machine_class_scoping(self):
        self.assertEqual(self.engine.evaluate(event("BFW-PUMP-01", "VIBRATION", 5.0, "Pump"))["severity"], "WARNING")
        self.assertIsNone(self.engine.evaluate(event("BFW-PUMP-01", "VIBRATION", 5.0, "Blower")))

    def test_normal_and_missing_values_raise_nothing(self):
        self.assertIsNone(self.engine.evaluate(event("NH3-AREA-01", "GAS_LEAK", 10)))
        self.assertIsNone(self.engine.evaluate(event("NH3-AREA-01", "GAS_LEAK", None)))
        self.assertIsNone(self.engine.evaluate(event("NH3-AREA-01", "GAS_LEAK", "n/a")))

    def test_alerts_are_appended_to_local_log(self):
        self.engine.evaluate_batch([event("NH3-AREA-01", "GAS_LEAK", 30), event("NH3-AREA-01", "GAS_LEAK", 1)])
        with open(self.engine.alert_log_path, encoding="utf-8") as handle:
            lines = [json.loads(line) for line in handle]
        self.assertEqual(len(lines), 1)
        self.assertEqual(lines[0]["source"], "LOCAL_RULE_ENGINE - cloud unavailable")


class LocalRuleFormatTests(unittest.TestCase):
    def setUp(self):
        directory = support.temp_dir()
        self.rules_path = os.path.join(directory, "rules.json")
        with open(self.rules_path, "w", encoding="utf-8") as handle:
            json.dump([
                {"id": "temp", "sensor": "TEMPERATURE", "op": "gt", "warn": 40, "crit": 60},
                {"id": "oil", "sensor": "OIL_PRESSURE", "op": "lt", "warn": 1.5, "crit": 0.5},
            ], handle)
        self.engine = LocalRuleEngine(rules_path=self.rules_path)
        self.engine.alert_log_path = os.path.join(directory, "alerts.jsonl")

    def test_warn_and_crit_bands(self):
        self.assertIsNone(self.engine.evaluate(event("M", "TEMPERATURE", 40)))
        self.assertEqual(self.engine.evaluate(event("M", "TEMPERATURE", 41))["severity"], "WARNING")
        self.assertEqual(self.engine.evaluate(event("M", "TEMPERATURE", 61))["severity"], "CRITICAL")

    def test_low_is_bad_rules(self):
        self.assertEqual(self.engine.evaluate(event("M", "OIL_PRESSURE", 1.0))["severity"], "WARNING")
        self.assertEqual(self.engine.evaluate(event("M", "OIL_PRESSURE", 0.2))["severity"], "CRITICAL")

    def test_rules_are_reloaded_on_change(self):
        with open(self.rules_path, "w", encoding="utf-8") as handle:
            json.dump({"rules": [{"sensor": "TEMPERATURE", "op": "gt", "crit": 10}]}, handle)
        self.assertEqual(self.engine.evaluate(event("M", "TEMPERATURE", 11))["severity"], "CRITICAL")

    def test_broken_rules_file_disables_rules_instead_of_crashing(self):
        with open(self.rules_path, "w", encoding="utf-8") as handle:
            handle.write("{broken")
        self.assertIsNone(self.engine.evaluate(event("M", "TEMPERATURE", 999)))


if __name__ == "__main__":
    unittest.main()
