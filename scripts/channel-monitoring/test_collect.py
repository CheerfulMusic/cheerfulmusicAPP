import unittest
from unittest.mock import patch

import collect


class ChannelCollectionTests(unittest.TestCase):
    def setUp(self):
        self.spec = {"adapter": "kie", "keyEnv": "TEST_KEY"}
        self.config = {"collectors": {"kie": self.spec},
            "onlineChannels": {"kie-b": {"state": "enabled", "checkedAt": "2026-12-04T14:51:52Z"}}, "metrics": [
            {"channel": "kie-b", "metric": "credit_balance", "unit": "credits", "collector": "kie"}
        ]}

    def test_planning_requires_no_api_access(self):
        with patch.object(collect, "get", side_effect=AssertionError("network in plan")):
            row, = collect.collect(self.config, {}, plan=True)["metrics"]
        self.assertIsNone(row["value"])
        self.assertFalse(row["collectionFailed"])

    def test_failure_preserves_last_success_only_for_same_binding(self):
        with patch.dict(collect.os.environ, {"TEST_KEY": "synthetic"}):
            with patch.object(collect, "get", return_value={"code": 200, "data": 17}):
                row, = collect.collect(self.config, {})["metrics"]
            previous = {("kie-b", "credit_balance", "credits", "vendor", "kie", "credit_balance"): row}
            with patch.object(collect, "get", side_effect=OSError):
                failed, = collect.collect(self.config, previous)["metrics"]
                self.spec["keyEnv"] = "OTHER_KEY"
                changed, = collect.collect(self.config, previous)["metrics"]
        self.assertTrue(failed["collectionFailed"])
        self.assertEqual(failed["value"], 17)
        self.assertEqual(failed["observedAt"], row["observedAt"])
        self.assertIsNone(changed["value"])

    def test_prometheus_empty_result_is_unknown_not_zero(self):
        with patch.object(collect, "get", return_value={"status": "success",
                "data": {"resultType": "vector", "result": []}}):
            with self.assertRaises(ValueError):
                collect.prometheus({"origin": "http://127.0.0.1:9090", "query": "metric"})

    def test_openai_limits_paginate_and_match_configured_model(self):
        responses = [
            {"data": [{"model": "other"}], "has_more": True, "last_id": "rl_first"},
            {"data": [{"model": "gpt", "max_requests_per_1_minute": 5, "max_tokens_per_1_minute": 100}]},
        ]
        with patch.dict(collect.os.environ, {"TEST_KEY": "synthetic"}):
            with patch.object(collect, "get", side_effect=responses) as fetch:
                result = collect.openai({"project": "proj_test", "model": "gpt", "keyEnv": "TEST_KEY"})
        self.assertEqual(result, {"rpm": 5, "tpm": 100})
        self.assertIn("after=rl_first", fetch.call_args.args[0])

    def test_ace_is_rejected(self):
        self.config["metrics"][0]["channel"] = "ace"
        with self.assertRaises(ValueError):
            collect.collect(self.config, {}, plan=True)

    def test_disabled_and_unverified_channels_do_not_call_out(self):
        for status in ("disabled", "unverified"):
            with self.subTest(status=status):
                self.config["onlineChannels"]["kie-b"]["state"] = status
                with patch.object(collect, "get", side_effect=AssertionError("unexpected network call")):
                    row, = collect.collect(self.config, {})["metrics"]
                self.assertEqual(status, row["onlineState"])
                self.assertIsNone(row["value"])
                self.assertFalse(row["collectionFailed"])

    def test_recharge_threshold_is_projected_only_for_rechargeable_metrics(self):
        entry = self.config["metrics"][0]
        entry["rechargeBelow"] = 300
        row, = collect.collect(self.config, {}, plan=True)["metrics"]
        self.assertEqual(row["rechargeBelow"], 300)
        entry["metric"] = "daily_quota"
        with self.assertRaises(ValueError):
            collect.collect(self.config, {}, plan=True)
