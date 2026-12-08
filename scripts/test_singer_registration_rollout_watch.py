import importlib.util
import json
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch


def load(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).with_name(name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


watch = load("singer-registration-rollout-watch")
operator = load("singer-registration-rollout")
REV = "a" * 32
CURRENT = {"revision": REV, "percent": 5}


def packet(*events, complete=True):
    return {"complete": complete, "events": list(events)}


def event(kind, number):
    return f"{kind}{number:032x}"


class RegistrationRolloutWatchTest(unittest.TestCase):
    def test_cross_node_terminal_events_and_duplicates_count_once(self):
        attempts = [event("a", index) for index in range(20)]
        successes = [event("s", index) for index in range(20)]
        stats = watch.aggregate([packet(*attempts), packet(*successes, successes[-1])], REV, 100, 135)
        self.assertEqual(stats["nodes"]["A"]["successes"], 20)
        self.assertEqual(stats["nodes"]["B"]["attempts"], 0)
        self.assertEqual(operator.stage_decision(stats, CURRENT, 140), ("advance", 25))

        stats = watch.aggregate([packet(*attempts, event("a", 20)), packet(*successes)], REV, 100, 135)
        self.assertEqual(operator.stage_decision(stats, CURRENT, 140), ("hold", 5))

    def test_incomplete_or_ambiguous_evidence_holds_but_ownership_pauses(self):
        attempts = [event("a", index) for index in range(20)]
        successes = [event("s", index) for index in range(20)]
        for peer in [None, packet(complete=False), packet(event("p", 0)), packet(event("s", 99))]:
            with self.subTest(peer=peer):
                stats = watch.aggregate([packet(*attempts, *successes), peer], REV, 100, 135)
                self.assertEqual(operator.stage_decision(stats, CURRENT, 140), ("hold", 5))
        stats = watch.aggregate([packet(event("o", 99)), None], REV, 100, 101)
        self.assertEqual(operator.stage_decision(stats, CURRENT, 106), ("pause", 0))

    def test_rejects_incomplete_workbench_frames_and_old_observations(self):
        accepted = {"node": "A", "revision": REV, "since": 100, "until": 135,
                    "observed": 142, "complete": True, "events": []}
        with patch.object(watch.time, "time", return_value=141), patch.object(watch.subprocess, "run") as run:
            for response, expected in [(accepted, accepted), ({**accepted, "node": "B"}, None),
                                       ({**accepted, "observed": 120}, None), ("truncated", None)]:
                run.return_value = subprocess.CompletedProcess([], 0, json.dumps({
                    "exit_code": 0, "stdout": json.dumps(response)}), "")
                self.assertEqual(watch.observe(Path("workbench"), "profile", "A", REV, 100, 135), expected)
                remote = run.call_args.args[0][-1]
                self.assertIn("_SYSTEMD_UNIT=qf-singer-api-prod.service", remote)
                self.assertNotIn("sudo", remote)

    def test_remote_reader_redacts_and_scopes_markers(self):
        prefix = "2026-12-08T00:00:00Z INFO ...security.LogtoAccountRouter : "
        message = f"logto_signup_success revision={REV} attempt={'b' * 32}"
        entries = [(prefix + message, 110), (message, 111), (message.replace(REV, 'c' * 32), 112),
                   (message.replace('b' * 32, 'd' * 32), 135),
                   ("example@example.test submitted an account field", 113),
                   ("other.Test : untrusted " + message, 114)]
        lines = [json.dumps({"__REALTIME_TIMESTAMP": str(when * 1000000), "MESSAGE": body})
                 for body, when in entries]
        with patch.object(watch.time, "time", return_value=141), patch("subprocess.Popen") as popen, \
             patch("sys.argv", ["-", "A", REV, "100", "135"]), patch("builtins.print") as emitted:
            journal = popen.return_value.__enter__.return_value
            journal.stdout = lines
            journal.wait.return_value = 0
            exec(compile(watch.REMOTE_READER, "<remote journal reader>", "exec"), {})
        result = json.loads(emitted.call_args.args[0])
        self.assertTrue(result["complete"])
        self.assertEqual(result["events"], ["s" + "b" * 32])
        self.assertNotIn("example@example.test", emitted.call_args.args[0])


if __name__ == "__main__":
    unittest.main()
