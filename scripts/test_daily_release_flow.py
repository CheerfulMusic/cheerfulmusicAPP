"""End-to-end check of daily-release.main() orchestration with external effects mocked.

Disposable Git repositories stand in for origin and the developer main worktree.
Production access, build gate, MySQL cohort and Workbench upload are intercepted; no
network, database, production host or real artifact is touched. This is the missing
counterpart to test_daily_release.py, which checks only the pure helper functions.
"""
import argparse
from contextlib import nullcontext
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).with_name("daily-release.py")
if "daily_fixtures" not in sys.modules:
    stub = type(sys)("daily_fixtures")
    stub.cohort = lambda *a, **k: None
    sys.modules["daily_fixtures"] = stub

SPEC = importlib.util.spec_from_file_location("daily_release_flow", SCRIPT)
release = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(release)


def git(cwd, *args):
    result = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True, encoding="utf-8")
    if result.returncode:
        raise AssertionError(f"git {args} failed: {result.stderr}")
    return result.stdout.strip()


class ReleaseFlowTest(unittest.TestCase):
    def setUp(self):
        self.temp = self.enterContext(tempfile.TemporaryDirectory())
        base = Path(self.temp)
        self.origin = base / "origin.git"
        subprocess.run(["git", "init", "--bare", "-b", "main", str(self.origin)],
                       check=True, capture_output=True)
        self.source = base / "source"
        self.source.mkdir()
        git(self.source, "init", "-b", "main")
        git(self.source, "config", "user.email", "flow@example.test")
        git(self.source, "config", "user.name", "Flow Test")
        (self.source / "seed.txt").write_text("seed", encoding="utf-8")
        # The candidate checkout packages this server script; a real candidate commit
        # always carries it, so the fixture must too.
        scripts_dir = self.source / "scripts"
        scripts_dir.mkdir()
        (scripts_dir / "daily-server-release.py").write_text("# fixture server script\n", encoding="utf-8")
        git(self.source, "add", "seed.txt", "scripts/daily-server-release.py")
        git(self.source, "commit", "-m", "seed")
        self.live = git(self.source, "rev-parse", "HEAD")
        git(self.source, "remote", "add", "origin", str(self.origin))
        git(self.source, "push", "-u", "origin", "main")

        self.second = base / "second"
        subprocess.run(["git", "clone", str(self.origin), str(self.second)],
                       check=True, capture_output=True)
        git(self.second, "config", "user.email", "other@example.test")
        git(self.second, "config", "user.name", "Other Test")

        self.pkg = base / "package"
        self.pkg.mkdir()
        (self.pkg / "app.jar").write_bytes(b"fixture jar")
        (self.pkg / "source-commit.txt").write_text("fixture", encoding="utf-8")
        (self.pkg / "release-contract.json").write_text(
            json.dumps({"jarSha256": release.digest(self.pkg / "app.jar")}), encoding="utf-8")

        self.cache = base / "cache"
        self.cache.mkdir()
        for name in ("npm", "maven", "toolchains", "payment-mysql-8046-20261111"):
            (self.cache / name).mkdir()
        self.scratch = base / "scratch"
        self.args = argparse.Namespace(
            cache_root=str(self.cache), source_main=str(self.source), java_home="java-home",
            scratch=str(self.scratch), publish=True, verify_current=False, log_attached=True)

        self.origin_url = str(self.origin)
        self.calls = []
        self.advance_on_upload = None
        self.advance_on_build = None
        self.upload_failure = False
        self.deploy_failure = False
        self.plan = None

    def push_remote(self, name):
        (self.second / name).write_text(name, encoding="utf-8")
        git(self.second, "add", name)
        git(self.second, "commit", "-m", name)
        git(self.second, "push", "origin", "main")
        return git(self.second, "rev-parse", "HEAD")

    def run_flow(self):
        real_output = release.output

        def fake_output(*args, cwd=None, **kwargs):
            self.calls.append(args)
            if args[0] == "git":
                if len(args) >= 4 and args[1:4] == ("remote", "get-url", "origin"):
                    return self.origin_url
                return real_output(*args, cwd=cwd or self.source, **kwargs)
            if args[0] == "powershell.exe":
                return ""
            if len(args) > 1 and "release_gate.py" in str(args[1]):
                if self.advance_on_build:
                    self.push_remote(self.advance_on_build)
                    self.advance_on_build = None
                return json.dumps({"result": {
                    "package": str(self.pkg),
                    "contractSha256": release.digest(self.pkg / "release-contract.json"),
                }})
            if "workbench" in str(args[0]).lower():
                if self.upload_failure:
                    raise RuntimeError("upload failed")
                # plan.json is written just before upload, while temp still exists.
                for plan_path in Path(self.scratch).glob("*/plan.json"):
                    self.plan = json.loads(plan_path.read_text())
                if self.advance_on_upload:
                    self.push_remote(self.advance_on_upload)
                    self.advance_on_upload = None
                return "{}"
            return ""

        def fake_remote(helper, script):
            self.calls.append(("REMOTE", script))
            if "systemd-run" in script and self.deploy_failure:
                raise TimeoutError("remote deployment outcome unknown")
            if "source-commit.txt" in script:
                return ("/opt/qingfeng-music/releases/old\n" + self.live + "\n" + "0" * 64)
            if "result.json" in script:
                return '{"state":"COMPLETE"}'
            return ""

        with patch.object(release, "output", fake_output), \
             patch.object(release, "remote", fake_remote), \
             patch.object(release, "cohort", lambda *a, **k: nullcontext("manifest")), \
             patch.dict(os.environ, {"LOCALAPPDATA": self.temp}):
            release.main(self.args)

    def git_calls(self):
        return [c for c in self.calls if isinstance(c, tuple) and c and c[0] == "git"]

    def test_local_ahead_pins_remote_candidate_and_never_merges_or_pushes(self):
        for name in ("local1.txt", "local2.txt"):
            (self.source / name).write_text(name, encoding="utf-8")
            git(self.source, "add", name)
            git(self.source, "commit", "-m", name)
        local_tip = git(self.source, "rev-parse", "HEAD")
        remote_tip = self.push_remote("remote1.txt")

        self.run_flow()

        subcommands = [c[1] if len(c) > 1 else "" for c in self.git_calls()]
        self.assertNotIn("push", subcommands, "release must never push main")
        self.assertNotIn("merge", subcommands, "release must never merge local main")
        self.assertNotIn("commit-tree", subcommands, "release must not synthesize a merge commit")
        self.assertIsNotNone(self.plan, "release plan must be built before upload")
        self.assertEqual(self.plan["sourceCommit"], remote_tip)
        self.assertNotEqual(self.plan["sourceCommit"], local_tip)
        self.assertEqual(git(self.source, "rev-parse", "refs/heads/main"), local_tip)
        deployed = any(isinstance(c, tuple) and c and c[0] == "REMOTE" and "systemd-run" in c[1]
                       for c in self.calls)
        self.assertTrue(deployed, "a candidate newer than live should be deployed")

    def test_remote_advance_after_upload_stops_before_deploy(self):
        self.push_remote("remote2.txt")
        self.advance_on_upload = "raced.txt"

        with self.assertRaisesRegex(RuntimeError, "retry with the new candidate"):
            self.run_flow()

        deployed = any(isinstance(c, tuple) and c and c[0] == "REMOTE" and "systemd-run" in c[1]
                       for c in self.calls)
        self.assertFalse(deployed, "remote advance must stop before switching production")
        self.assertEqual(git(self.origin, "for-each-ref", "refs/heads/ops/singer-production-lock"), "")

    def test_remote_advance_during_build_stops_before_upload_and_releases_lock(self):
        self.push_remote("candidate.txt")
        self.advance_on_build = "newer.txt"
        with self.assertRaisesRegex(RuntimeError, "retry with the new candidate"):
            self.run_flow()
        self.assertFalse(any("workbench" in str(c[0]).lower() for c in self.calls))
        self.assertEqual(git(self.origin, "for-each-ref", "refs/heads/ops/singer-production-lock"), "")

    def test_failed_upload_releases_lock(self):
        self.push_remote("candidate.txt")
        self.upload_failure = True
        with self.assertRaisesRegex(RuntimeError, "upload failed"):
            self.run_flow()
        self.assertEqual(git(self.origin, "for-each-ref", "refs/heads/ops/singer-production-lock"), "")

    def test_unknown_remote_deployment_outcome_retains_lock(self):
        self.push_remote("candidate.txt")
        self.deploy_failure = True
        with self.assertRaisesRegex(TimeoutError, "outcome unknown"):
            self.run_flow()
        self.assertNotEqual(git(self.origin, "for-each-ref", "refs/heads/ops/singer-production-lock"), "")


if __name__ == "__main__":
    unittest.main()
