import unittest

from read_capacity import NS, instant, score


class FixedWindowReadScoreTest(unittest.TestCase):
    def setUp(self):
        self.start = instant("2026-12-05T02:00:00+08:00")
        self.manifest = {
            "run_id": "unit-test", "fixed_start_ns": self.start, "window_seconds": 1,
            "windows": 3, "send_rps": 2, "min_success_rps": 2, "api_ports": [18101, 18102],
        }

    def observations(self):
        for index in range(6):
            due = self.start + index * NS // 2
            yield {
                "index": str(index), "api": str(index % 2), "scheduled_at_ns": str(due),
                "started_at_ns": str(due), "finished_at_ns": str(due + NS // 10),
                "status": "200", "outcome": "ok",
            }

    def test_half_open_windows_and_exact_threshold(self):
        self.assertEqual(self.start, instant("2026-12-04T18:00:00Z"))
        result = score(self.manifest, self.observations())
        self.assertEqual([2, 2, 2], [w["success_by_actual_start"] for w in result["windows"]])
        self.assertTrue(result["strict_pass"])

    def test_nine_hundred_second_average_does_not_cover_a_window_miss(self):
        rows = list(self.observations())
        rows[3]["started_at_ns"] = str(self.start + 2 * NS)
        rows[3]["finished_at_ns"] = str(self.start + 2 * NS + 1)
        result = score(self.manifest, rows)
        self.assertEqual([2, 1, 3], [w["success_by_actual_start"] for w in result["windows"]])
        self.assertEqual([2, 2, 2], [w["success_by_schedule"] for w in result["windows"]])
        self.assertEqual(6, result["outcomes"]["ok"])
        self.assertFalse(result["strict_pass"])

    def test_drop_and_final_boundary_stay_out_of_success_counts(self):
        rows = list(self.observations())
        rows[-2].update(started_at_ns="", finished_at_ns="", status="", outcome="capacity_drop")
        rows[-1].update(started_at_ns=str(self.start + 3 * NS), finished_at_ns=str(self.start + 4 * NS))
        result = score(self.manifest, rows)
        self.assertEqual(1, result["successful_reads_outside_fixed_windows"])
        self.assertEqual(0, result["windows"][2]["success_by_actual_start"])
        self.assertTrue(result["complete"])
        self.assertFalse(result["strict_pass"])

    def test_missing_and_duplicate_observations_cannot_pass(self):
        rows = list(self.observations())
        self.assertFalse(score(self.manifest, rows[:-1])["complete"])
        with self.assertRaises(ValueError):
            score(self.manifest, rows + [rows[-1]])

    def test_clock_reversal_is_recorded_and_excluded(self):
        rows = list(self.observations())
        rows[2]["finished_at_ns"] = str(int(rows[2]["started_at_ns"]) - 588_000)
        result = score(self.manifest, rows)
        self.assertEqual(1, result["outcomes"]["clock_anomaly"])
        self.assertEqual(588_000, result["max_clock_reversal_ns"])
        self.assertFalse(result["strict_pass"])
