import unittest
from business import business_rows


class BusinessRowsTest(unittest.TestCase):
    at = "2026-12-09T10:10:58Z"

    def rows(self, metrics, channels=None, receipts=None):
        result = business_rows({"utc": self.at, "businessMetrics": metrics}, channels or [], receipts or {})
        return {row["label"]: row for section in result.values() for row in section}

    def test_weighted_cohort_and_window(self):
        metrics = {"windowMinutes": 5, "music": [
            {"model": "ace-music", "state": state, "count": count, "avgSeconds": seconds}
            for state, count, seconds in [("SUCCEEDED", 3, 2), ("FAILED", 1, 10), ("QUEUED", 9, None)]]}
        rows = self.rows(metrics)
        self.assertEqual(rows["音乐成功率"]["value"], "75.0%")
        self.assertEqual(rows["ACE 最终路由任务整单平均耗时"]["value"], "4.00 秒")
        self.assertIn("5 分钟", rows["音乐成功率"]["detail"])
        self.assertIn("CANCELLED", rows["音乐成功率"]["detail"])
        self.assertIsNone(rows["GPT 成功率"]["value"])

    def test_unavailable_and_successful_empty_have_distinct_counts(self):
        rows = self.rows({"windowMinutes": 1, "lyrics": [], "paymentInbox": [], "refunds": None})
        self.assertIsNone(rows["歌词成功率"]["value"])
        self.assertEqual(rows["支付回调"]["value"], "0")
        self.assertIsNone(rows["退款事件记录"]["value"])
        self.assertIsNone(rows["最老活动任务"]["value"])

    def test_channel_observation_is_not_restamped_or_replaced_with_limit(self):
        old = dict(channel="kie-b", metric="credit_balance", observedAt="2026-12-08T00:00:00Z",
                   value=12, collectionFailed=False, maxAgeSeconds=1200)
        rows = self.rows({}, [old, dict(old, metric="concurrency_limit", value=80)])
        self.assertEqual(rows["KIE B 可用余额"]["observedAt"], old["observedAt"])
        self.assertEqual(rows["KIE B 可用余额"]["value"], "12")
        self.assertEqual(rows["KIE B 并发上限"]["value"], "80")
        failed = dict(old, collectionFailed=True, observedAt=self.at)
        self.assertIsNone(self.rows({}, [failed, old])["KIE B 可用余额"]["value"])

    def test_active_and_finance(self):
        metrics = {"windowMinutes": 60, "tasks": [
            dict(model="ace-music", state="RUNNING", count=1, oldestSeconds=7200, retried=1),
            dict(model="LYRICS", state="QUEUED", count=2, oldestSeconds=10, retried=None)],
            "credits": [dict(kind="DEBIT", count=2, amount=-5, unit="credits")]}
        rows = self.rows(metrics)
        self.assertEqual(rows["未终结积压"]["value"], "3")
        self.assertEqual(rows["最老活动任务"]["value"], "7200 秒")
        self.assertEqual(rows["有重试的活动音乐任务"]["value"], "1")
        self.assertIn("-5 credits", rows["积分流水 · DEBIT · credits"]["detail"])

    def test_strict_occupancy_merges_vocal_excludes_saving_and_unleased(self):
        metrics = {"occupancy": [dict(model="kie-suno:b", count=2),
                                 dict(model="kie-suno-vocal-adjustment:b", count=1),
                                 dict(model="ace-music", count=4)],
                   "tasks": [dict(model="kie-suno:b", state="SAVING", count=100)]}
        rows = self.rows(metrics)
        self.assertEqual(rows["KIE B 并发占用"]["value"], "3")
        self.assertEqual(rows["ACE 并发占用"]["value"], "4")
        self.assertIsNone(self.rows({"tasks": []})["ACE 并发占用"]["value"])

    def test_separate_byteplus_and_ark_and_cost_currency(self):
        metrics = {"windowMinutes": 1, "modelCalls": [
            dict(provider=p, count=1, state=s, avgSeconds=2) for p,s in
            [("ark","REJECTED"),("byteplus","SAVED")]],
            "modelUsage": [dict(model=p, period="MINUTE", requests=n, tokens=n)
                           for p,n in [("ark",55),("byteplus",6)]]}
        cost = dict(channel="dola",metric="cost_today_utc",value=7,observedAt=self.at,collectionFailed=False)
        rows = self.rows(metrics,[cost])
        self.assertEqual(rows["BytePlus 成功率"]["value"], "100.0%")
        self.assertEqual(rows["BytePlus 本分钟请求"]["value"], "6")
        self.assertIsNone(rows["BytePlus 当日费用"]["value"])
        row = self.rows(metrics,[dict(cost,unit="eur")])["BytePlus 当日费用"]
        self.assertEqual(row["value"], "7")
        self.assertIn("EUR", row["detail"])

    def test_long_lived_manual_does_not_vanish_in_empty_window(self):
        metrics = {"windowMinutes": 1,"paymentInbox": [],"paymentManual": [dict(kind="MANUAL",count=2,oldestSeconds=86400)],
                   "ledgerChecks": [dict(kind="refundMismatch",count=1)]}
        rows = self.rows(metrics)
        self.assertEqual(rows["支付回调"]["value"], "0")
        self.assertEqual(rows["全龄人工支付回调"]["level"], "warning")
        self.assertEqual(rows["最老人工支付回调"]["value"], "86400 秒")
        self.assertEqual(rows["积分退回与原扣分差异"]["level"], "critical")
        self.assertIsNone(rows["账户余额与流水差异"]["value"])

    def test_current_worker_limits_are_not_funds(self):
        node = {"utc":self.at,"monitorLimits":{"qingfeng.generation.ace-max-in-flight":0,
            "qingfeng.ai.capacity.text.byteplus.rpm":30, "qingfeng.ai.capacity.text.ark.rpm":300}}
        rows = {r["label"]:r for r in business_rows(node,[],{})["models"]}
        self.assertEqual(rows["ACE 并发上限"]["value"],"0")
        self.assertEqual(rows["BytePlus 每分钟请求上限"]["value"],"30")
        self.assertIsNone(rows["BytePlus 可用余额"]["value"])

    def test_fallback_does_not_attribute_task_outcome_to_attempts(self):
        metrics = {"windowMinutes": 1, "music":[dict(model="ace-music",state="SUCCEEDED",count=1,avgSeconds=6)],
                   "musicRejectedRoutes":[dict(model="kie-suno:b",error="KIE_REJECTED",count=1)],
                   "modelPending":[dict(provider="openai",model="gpt",count=2)]}
        rows = self.rows(metrics)
        self.assertEqual(rows["ACE 最终路由任务成功率"]["value"], "100.0%")
        self.assertIsNone(rows["ACE 供应商尝试失败总数"]["value"])
        self.assertIsNone(rows["KIE B 最终路由任务成功率"]["value"])
        self.assertEqual(rows["KIE B 已归属的 KIE 拒绝记录"]["value"], "1")
        self.assertEqual(rows["GPT 等待回执的调用"]["value"], "2")

    def test_refund_events_count_stages_separately(self):
        metrics = {"windowMinutes": 1,"refunds":[dict(kind=k,count=1,amount=10,unit="USD_minor")
            for k in ("recorded","terminal_failed","funds_return")]}
        rows = self.rows(metrics)
        self.assertEqual(rows["退款事件记录"]["value"], "3")
        self.assertIn("同一退款", rows["退款事件记录"]["detail"])
        self.assertEqual(rows["退款事件记录 · terminal_failed · USD_minor"]["level"], "warning")
