import unittest

from evidence import evidence_rows


class ReceiptTest(unittest.TestCase):
    at = "2026-12-09T10:11:00+00:00"

    def rows(self, fixtures):
        return {r["label"]: r for cards in evidence_rows(fixtures).values() for r in cards}

    def test_absence_is_not_zero(self):
        self.assertTrue(all(r["value"] is None for r in self.rows({}).values()))

    def test_status_and_privacy(self):
        rows = self.rows({"counts-A.json": {
            "observed": self.at, "musicByRoute": ["kie-suno:b\tFAILED\t3",
                                                "private-provider\tSUCCEEDED\t9"],
            "activeMusic": [], "activeAI": {"failed": True}}})
        self.assertEqual(rows["历史 · KIE B 音乐结果"]["value"], "0 成功 / 3 失败 / 0 取消")
        self.assertEqual(rows["历史 · 未终结音乐任务"]["value"], "0")
        self.assertIsNone(rows["历史 · 活动模型任务"]["value"])
        self.assertNotIn("private-provider", str(rows))

    def test_sources_and_sample_time(self):
        rows = self.rows({"balance-receipt.json": {
            "observedAt": self.at, "balances": {"primary": {"status": "read", "credits": "12.5"}}},
            "payment_watch_dec09-A.json": {"observation": ["2026-12-09 10:11:00\t0"],
                                           "balances": ["181\t2\t0"]},
            "payment_watch_pointer-A.json": {"distinctManualRefunds": ["1"]}})
        self.assertEqual(rows["历史 · KIE 主 供应商积分余额"]["value"], "12.5")
        self.assertIsNone(rows["历史 · KIE 主 供应商当日费用"]["value"])
        account = rows["历史 · 物化积分账户账实不符"]
        self.assertEqual((account["level"], account["observedAt"]), ("critical", self.at))
        self.assertIsNone(rows["历史 · 人工退款资源"]["observedAt"])

    def test_signup_zero_denominator_and_media_timeout(self):
        rows = self.rows({"signup-A.json": {"journalExit": 0, "windowMinutes": 60,
                                            "signup": {}, "paired": 0, "utc": self.at},
                          "media-receipt.json": {"firstMs": "timeout", "playedSeconds": 0}})
        self.assertIsNone(rows["历史 · 节点 A 注册成功率"]["value"])
        self.assertIn("无尝试样本", rows["历史 · 节点 A 注册成功率"]["detail"])
        self.assertIsNone(rows["历史 · CDN 浏览器首播"]["value"])


if __name__ == "__main__":
    unittest.main()
