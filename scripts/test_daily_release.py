"""Verify the daily release pins its candidate to the pulled origin/main commit.

Uses disposable local Git repositories only. No network, production host, database or
release artifacts are touched. The database fixture module is stubbed because this test
exercises only the pure Git candidate-selection and remote-recheck helpers.
"""
import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import types
import unittest

SCRIPT = Path(__file__).with_name("daily-release.py")

# daily-release.py imports daily_fixtures (which needs pymysql). These helpers do not
# use it, so provide a no-op stub when the real dependency is unavailable.
if "daily_fixtures" not in sys.modules:
    stub = types.ModuleType("daily_fixtures")
    stub.cohort = lambda *args, **kwargs: None
    sys.modules["daily_fixtures"] = stub

SPEC = importlib.util.spec_from_file_location("daily_release", SCRIPT)
release = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(release)


def git(cwd, *args, check=True):
    result = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True, encoding="utf-8")
    if check and result.returncode:
        raise AssertionError(f"git {args} failed: {result.stderr}")
    return result.stdout.strip()


class DailyReleaseCandidateTest(unittest.TestCase):
    def setUp(self):
        self.temp = self.enterContext(tempfile.TemporaryDirectory())
        self.origin = Path(self.temp) / "origin.git"
        subprocess.run(["git", "init", "--bare", "-b", "main", str(self.origin)],
                       check=True, capture_output=True)
        self.local = Path(self.temp) / "local"
        self.local.mkdir()
        git(self.local, "init", "-b", "main")
        git(self.local, "config", "user.email", "release@example.test")
        git(self.local, "config", "user.name", "Release Test")
        self.commit(self.local, "seed.txt", "seed")
        git(self.local, "remote", "add", "origin", str(self.origin))
        git(self.local, "push", "-u", "origin", "main")
        self.seed = git(self.local, "rev-parse", "HEAD")

    def commit(self, cwd, name, message):
        (cwd / name).write_text(message, encoding="utf-8")
        git(cwd, "add", name)
        git(cwd, "commit", "-m", message)
        return git(cwd, "rev-parse", "HEAD")

    def clone_second(self):
        second = Path(self.temp) / "second"
        subprocess.run(["git", "clone", str(self.origin), str(second)],
                       check=True, capture_output=True)
        git(second, "config", "user.email", "other@example.test")
        git(second, "config", "user.name", "Other Test")
        return second

    def test_candidate_is_pulled_remote_when_local_is_ahead(self):
        ahead1 = self.commit(self.local, "a1.txt", "local ahead 1")
        ahead2 = self.commit(self.local, "a2.txt", "local ahead 2")
        local_before = git(self.local, "rev-parse", "refs/heads/main")
        self.assertNotEqual(ahead2, self.seed)

        candidate = release.pulled_remote_main(self.local)

        # The local commits must never become the release candidate.
        self.assertEqual(candidate, self.seed)
        self.assertNotEqual(candidate, ahead1)
        self.assertNotEqual(candidate, ahead2)
        # The developer branch stays exactly as it was.
        self.assertEqual(git(self.local, "rev-parse", "refs/heads/main"), local_before)

    def test_candidate_is_pulled_remote_when_local_is_behind(self):
        second = self.clone_second()
        remote_tip = self.commit(second, "remote.txt", "remote advance")
        git(second, "push", "origin", "main")

        candidate = release.pulled_remote_main(self.local)

        self.assertEqual(candidate, remote_tip)
        self.assertEqual(git(self.local, "rev-parse", "refs/heads/main"), self.seed)

    def test_candidate_is_pulled_remote_when_branches_diverged(self):
        local_head = self.commit(self.local, "local.txt", "local only")
        second = self.clone_second()
        remote_tip = self.commit(second, "remote.txt", "remote only")
        git(second, "push", "origin", "main")

        candidate = release.pulled_remote_main(self.local)

        self.assertEqual(candidate, remote_tip)
        self.assertNotEqual(candidate, local_head)
        # No synthetic merge commit is produced: rev-list --parents prints the commit
        # itself plus its parents, so a single-parent commit yields exactly 2 hashes.
        parents = git(self.local, "rev-list", "--parents", "-n", "1", candidate).split()
        self.assertEqual(len(parents), 2)
        self.assertEqual(git(self.local, "rev-parse", "refs/heads/main"), local_head)

    def test_remote_advance_during_verification_stops_and_requires_new_candidate(self):
        candidate = release.pulled_remote_main(self.local)
        release.verify_remote(self.local, candidate, "after upload")  # unchanged: no error

        second = self.clone_second()
        self.commit(second, "later.txt", "later remote advance")
        git(second, "push", "origin", "main")

        with self.assertRaisesRegex(RuntimeError, "retry with the new candidate"):
            release.verify_remote(self.local, candidate, "after upload")

        new_candidate = release.pulled_remote_main(self.local)
        self.assertNotEqual(new_candidate, candidate)
        release.verify_remote(self.local, new_candidate, "after upload")

    def test_release_has_no_merge_or_push_and_server_script_comes_from_candidate(self):
        source = SCRIPT.read_text(encoding="utf-8")
        self.assertNotIn("def merged_commit", source)
        self.assertNotIn("def sync_and_push", source)
        self.assertNotIn('output("git", "push"', source)
        self.assertIn('repo/"scripts/daily-server-release.py"', source)
        self.assertNotIn('SCRIPTS/"daily-server-release.py"', source)


if __name__ == "__main__":
    unittest.main()
