import datetime as dt
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from snapshot import Snapshot, authentication, latest_sample


class SnapshotTests(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = Path(directory.name)
        self.view = Snapshot(self.path, self.path, {})

    @staticmethod
    def stamp(seconds):
        return (dt.datetime(2026, 12, 9, tzinfo=dt.timezone.utc)
                + dt.timedelta(seconds=seconds)).isoformat()

    def test_cpu_requires_adjacent_valid_ticks_on_same_boot(self):
        def sample(name, seconds, total, idle, boot="one"):
            return self.view.cpu_utilization({"node": name}, self.stamp(seconds),
                                             dict(total=total, idle=idle, bootId=boot))
        self.assertIsNone(sample("A", 0, 1000, 800))
        self.assertIsNone(sample("B", 0, 2000, 300))
        self.assertEqual(sample("A", 10, 1100, 830), 70)
        self.assertEqual(sample("A", 10, 1100, 830), 70)
        self.assertEqual(sample("B", 10, 2100, 400), 0)
        self.assertIsNone(sample("A", 110, 2100, 1130))
        self.assertEqual(sample("A", 120, 2200, 1180), 50)
        self.assertIsNone(sample("A", 130, 30, 10, "two"))
        self.assertEqual(sample("A", 140, 80, 20, "two"), 80)

    def test_partial_jsonl_and_missing_node_keep_original_timestamps(self):
        def write(name, sec):
            (self.path / f"live-{name}.json").write_text(json.dumps(dict(node=name, utc=self.stamp(sec),
                systemMetrics={"units": {"api":"active"}, "probes": {"apiReady":True}})))
        write("A", 0)
        write("B", 0)
        share = self.path / "samples.jsonl"
        share.write_bytes((json.dumps(dict(utc=self.stamp(0), sharePage=True)) + "\n").encode())
        self.view.read()
        write("A", 180)
        (self.path / "live-B.json").write_bytes(b'{"utc":')
        with share.open("ab") as f:
            f.write(b'{"utc":"unfinished')
        self.assertEqual(latest_sample(share)["utc"], self.stamp(0))
        data = self.view.read()
        rows = {r["label"]:r for section in data["sections"] for r in section["rows"]}
        self.assertEqual(rows["A · API"]["observedAt"], self.stamp(180))
        self.assertEqual(rows["B · API"]["observedAt"], self.stamp(0))
        self.assertEqual(rows["公开分享页"]["observedAt"], self.stamp(0))
        self.assertEqual(data["collectedAt"], self.stamp(180))
        self.assertIsNone(rows["登录成功率"]["value"])

    def test_authentication_requires_aligned_complete_windows_and_samples(self):
        def node(name, end, ok, failed, complete=True):
            return dict(node=name, authMetrics=dict(observedAt=end, windowSeconds=300, available=True,
                        complete=complete, signup=dict(success=ok, failed=failed)))
        def signup(a,b):
            return next(r for r in authentication([a,b]) if r["label"]=="注册成功率")
        a = node("A", 1000, 3, 0)
        self.assertEqual(signup(a, node("B", 1010, 0, 1))["value"], "75.0%")
        self.assertIsNone(signup(a,node("B", 1030, 100, 0))["value"])
        self.assertIsNone(signup(a,node("B", 1000, 99, 0, False))["value"])
        self.assertEqual(signup(node("A",1000,0,0), node("B",1001,0,0))["value"], "无样本")
