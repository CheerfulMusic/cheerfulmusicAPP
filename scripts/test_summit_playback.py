"""Independent gates for durable confirmation and client playback."""
import importlib.util
from datetime import datetime, timedelta, timezone
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("summit_playback", Path(__file__).with_name("check-summit-playback.py"))
playback = importlib.util.module_from_spec(spec)
spec.loader.exec_module(playback)
START = datetime(2026, 12, 2, tzinfo=timezone.utc)


def sample(delay):
    orders, plays = [], []
    for slot in range(3):
        for number in range(1000):
            submitted = START + timedelta(minutes=5 * slot, milliseconds=290 * number)
            accepted = submitted + timedelta(seconds=delay)
            key = f"{slot}-{number}"
            orders.append(dict(request_id=key, creator_id=key, order_id=key,
                               submitted_at=submitted.isoformat(), accepted_at=accepted.isoformat()))
            plays.append(dict(order_id=key, creator_id=key, played_at=(accepted + timedelta(seconds=1)).isoformat(),
                              http_status="206", bytes_received="1024", content_type="audio/wav"))
    return orders, plays


class SummitWindowTest(unittest.TestCase):
    def check(self, orders, plays):
        return playback.measure(orders, plays, START, START + timedelta(minutes=23))

    def test_slow_receipts_are_visible_even_if_everyone_can_play(self):
        orders, plays = sample(3)
        result = self.check(orders, plays)
        self.assertTrue(result["playback_target_met"])
        self.assertFalse(result["admission_target_met"])
        self.assertEqual([3, 3, 3], [w["receipt_p99_seconds"] for w in result["windows"]])

    def test_no_playback_does_not_hide_successful_admission(self):
        orders, _ = sample(.5)
        result = self.check(orders, [])
        self.assertFalse(result["playback_target_met"])
        self.assertTrue(result["admission_target_met"])

    def test_in_progress_window_is_not_final_even_after_thousandth_receipt(self):
        orders, _ = sample(.5)
        result = playback.measure(orders[:1000], [], START, START + timedelta(seconds=299))
        self.assertEqual(1000, result["windows"][0]["creators_with_timely_receipt"])
        self.assertFalse(result["windows"][0]["admission_passed"])

    def test_missing_confirmations_and_replays_stay_in_the_correct_denominator(self):
        orders, plays = sample(.5)
        for row in orders[:11]:
            row.update(accepted_at="", order_id="")
        result = self.check(orders + [orders[500]], plays[11:] + [plays[500]])
        window = result["windows"][0]
        self.assertEqual((1000, 11, 989), (window["requests"], window["missing_receipts"], window["distinct_playable_orders"]))
        self.assertIsNone(window["receipt_p99_seconds"])
        self.assertFalse(result["admission_target_met"])
        self.assertFalse(result["playback_target_met"])


if __name__ == "__main__":
    unittest.main()
