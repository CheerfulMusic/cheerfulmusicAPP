"""Regression tests: named check() gates in daily-server-release.py.

daily-server-release.py previously enforced 27 release gates with `assert`.
Under `python3 -O` / `python3 -OO` the optimizer removes assertions, so a
release run in optimized mode would silently skip digest, baseline and
restore-history checks and still switch the version.

The gates are now named `check()` calls that raise `ReleaseCheckFailed`
(a `RuntimeError` subclass) in every interpreter mode.

These tests load the REAL script and, with external commands stubbed, prove:
  * a failed source-commit / baseline / digest gate stops deploy() and the
    running release is NOT switched (switch() never runs, policy untouched);
  * a failed restore-history / table-set gate stops restore() and the
    restore-verification receipt is NOT written;
  * check() still raises under -O / -OO while a bare `assert False` is
    compiled away -- the exact difference the fix relies on.

Run under all three interpreter modes; every suite must pass:
    python3 test_daily_server_release_checks.py
    python3 -O  test_daily_server_release_checks.py
    python3 -OO test_daily_server_release_checks.py
"""
import importlib.util
import re
import subprocess as _subprocess
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "daily-server-release.py"


def load_release():
    spec = importlib.util.spec_from_file_location("daily_server_release", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def sha(data):
    import hashlib
    return hashlib.sha256(data).hexdigest()


class _DirContext:
    """Replace tempfile.TemporaryDirectory: yield a pre-made dir, never delete."""

    def __init__(self, directory):
        self.directory = directory

    def __enter__(self):
        return self.directory

    def __exit__(self, *args):
        return False


class _FakeRun:
    """Any subprocess 'succeeds' with empty output."""

    def __init__(self, *args, **kwargs):
        self.stdout = b""
        self.returncode = 0


class _FakeProc:
    def __init__(self):
        self._alive = True

    def poll(self):
        return None if self._alive else 0

    def terminate(self):
        self._alive = False

    def wait(self, timeout=None):
        self._alive = False

    def __exit__(self, *a):
        return False


class _EmptyTar:
    def __enter__(self):
        return []

    def __exit__(self, *args):
        return False


class Base(unittest.TestCase):
    def setUp(self):
        import os
        base = Path(os.environ.get("QF_REL_TEST_TMP", str(HERE.parent / ".cache" / "rel-test-tmp")))
        base.mkdir(parents=True, exist_ok=True)
        import tempfile
        self.tmp = tempfile.TemporaryDirectory(dir=base)
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.release = load_release()
        self._switch_calls = []
        # The script targets python3.11 (digest() uses hashlib.file_digest, a
        # 3.11+ API). Under the 3.9 test runner stub digest() with an exactly
        # equivalent sha256-of-bytes implementation so the plan digests match.
        self.patch("digest", lambda p: sha(Path(p).read_bytes()))

    # -- shared helpers -------------------------------------------------
    def patch(self, name, value):
        p = mock.patch.object(self.release, name, value)
        p.start()
        self.addCleanup(p.stop)

    def switch_factory(self):
        def fake_switch(release):
            self._switch_calls.append(release)
            link = self.release.APP / "current"
            if link.is_symlink() or link.exists():
                link.unlink()
            link.symlink_to(release)

        return fake_switch

    def fake_sql(self, history_out=b"1\t1.0\tV1", tables_out=b"site_event\tworks"):
        def fake(query, socket=None):
            q = str(query)
            if "success=0" in q:
                return b"0"
            if "flyway_schema_history" in q:
                return history_out
            if "information_schema.tables" in q:
                return tables_out
            if "COUNT(*) FROM qingfeng_music.site_event" in q:
                return b"7"
            return b""
        return fake

    # -- deploy layout --------------------------------------------------
    def deploy_env(self, plan_overrides=None, before_src="base1"):
        rel = self.release
        app = self.root / "app"
        old = app / "releases" / "old_rel"
        old.mkdir(parents=True, exist_ok=True)
        (old / "app.jar").write_bytes(b"OLD-JAR")
        (old / "release-contract.json").write_text(json.dumps({
            "sourceCommit": before_src, "migrations": ["V1"], "moduleMigrations": {}
        }))
        (app / "current").symlink_to(old)
        stage = self.root / "relA"
        stage.mkdir(exist_ok=True)
        stage_jar = b"NEW-JAR"
        (stage / "app.jar").write_bytes(stage_jar)
        source = "a" * 40
        plan = {
            "sourceCommit": source,
            "baselineRelease": str(old),
            "baselineCommit": before_src,
            "baselineJarSha256": sha(b"OLD-JAR"),
            "jarSha256": sha(stage_jar),
        }
        contract_bytes = json.dumps({
            "sourceCommit": plan["sourceCommit"], "migrations": ["V1"], "moduleMigrations": {}
        }).encode()
        plan["contractSha256"] = sha(contract_bytes)
        (stage / "release-contract.json").write_bytes(contract_bytes)
        (stage / "source-commit.txt").write_text(source)
        if plan_overrides:
            plan.update(plan_overrides)
            if "sourceCommit" in plan_overrides and "contractSha256" not in plan_overrides:
                contract_bytes = json.dumps({
                    "sourceCommit": plan["sourceCommit"], "migrations": ["V1"], "moduleMigrations": {}
                }).encode()
                (stage / "release-contract.json").write_bytes(contract_bytes)
                plan["contractSha256"] = sha(contract_bytes)
        (stage / "plan.json").write_text(json.dumps(plan))
        policy = self.root / "policy" / "release-policy.json"
        policy.parent.mkdir(exist_ok=True)
        policy.write_text(json.dumps({"approved": {}}))

        # redirect the one absolute path deploy() touches that is not writable
        backups_root = self.root / "backups" / "qingfeng-music"
        backups_root.mkdir(parents=True, exist_ok=True)

        def path_factory(*args, **kwargs):
            if args and isinstance(args[0], str) and args[0] == "/var/backups/qingfeng-music":
                args = (str(backups_root),) + tuple(args[1:])
            return Path(*args, **kwargs)

        self.patch("APP", app)
        self.patch("POLICY", policy)
        self.patch("STAGE", stage)
        self.patch("SERVICE", "qingfeng-music")
        self.patch("LOCK", str(self.root / "release.lock"))
        self.patch("Path", path_factory)
        self.patch("run", _FakeRun)
        self.patch("sql", self.fake_sql())
        self.patch("verify_release", lambda release: None)
        self.patch("smoke", lambda target: {"analyticsAssets": 1, "anonymousApiResponses": {}})
        self.patch("wait_health", lambda: None)
        self.patch("switch", self.switch_factory())
        return stage, old, app / "releases" / "relA"

    def deploy_result_state(self, stage):
        return json.loads((stage / "result.json").read_text())["state"]

    def assert_no_switch(self, old, target, expected_state, stage):
        self.assertNotIn(target, self._switch_calls,
                         "switch() must NOT run when a gate check fails")
        self.assertEqual((self.release.APP / "current").resolve(), old.resolve(),
                         "current release must remain unchanged after a failed gate")
        # result.json is only written when the failing check ran inside the
        # try/except state machine; a check before the lock (source-commit
        # format) propagates without it. Assert state only when present.
        if (stage / "result.json").exists():
            self.assertEqual(self.deploy_result_state(stage), expected_state)


import json


class DeployGateTests(Base):
    def test_source_commit_malformed_blocks(self):
        stage, old, target = self.deploy_env({"sourceCommit": "zzz"})
        with self.assertRaises(self.release.ReleaseCheckFailed):
            self.release.deploy()
        self.assert_no_switch(old, target, "PRECHECK_FAILED", stage)

    def test_baseline_release_mismatch_blocks(self):
        stage, old, target = self.deploy_env({"baselineRelease": str(self.root / "nope")})
        with self.assertRaises(self.release.ReleaseCheckFailed):
            self.release.deploy()
        self.assert_no_switch(old, target, "PRECHECK_FAILED", stage)

    def test_baseline_commit_mismatch_blocks(self):
        stage, old, target = self.deploy_env({"baselineCommit": "other"})
        with self.assertRaises(self.release.ReleaseCheckFailed):
            self.release.deploy()
        self.assert_no_switch(old, target, "PRECHECK_FAILED", stage)

    def test_jar_digest_mismatch_blocks(self):
        stage, old, target = self.deploy_env({"baselineJarSha256": "f" * 64})
        with self.assertRaises(self.release.ReleaseCheckFailed):
            self.release.deploy()
        self.assert_no_switch(old, target, "PRECHECK_FAILED", stage)

    def test_happy_path_switches(self):
        stage, old, target = self.deploy_env()

        def fake_run(*cmd, **kwargs):
            result = _FakeRun(*cmd, **kwargs)
            command = str(cmd[0])
            if command == "tar" and len(cmd) > 2:
                Path(cmd[2]).write_bytes(b"x")
            if command == "mysqldump" and kwargs.get("stdout") is not None:
                kwargs["stdout"].write(b"D" * 100000 + b"Dump completed ok")
            if command == "unshare":
                Path(cmd[-1]).joinpath("restore-verification.json").write_text(json.dumps({
                    "isolatedSocket": True, "tables": 2, "migrationHistoryMatches": True,
                    "restoredSiteEvents": 7, "databaseUuidDiffers": True,
                }, sort_keys=True))
            return result

        with mock.patch.object(self.release, "run", fake_run), \
             mock.patch.object(self.release, "tarfile",
                               SimpleNamespace(open=lambda path: _EmptyTar())), \
             mock.patch.object(self.release.shutil, "disk_usage",
                               return_value=SimpleNamespace(free=10 * 1024 ** 3)):
            self.release.deploy()
        self.assertIn(target, self._switch_calls, "version switch should occur on success")
        self.assertIn("COMPLETE", self.deploy_result_state(stage))
        self.assertTrue(target.exists(), "target release dir should be created on success")
        self.assertEqual((self.release.APP / "current").resolve(), target)


class RestoreGateTests(Base):
    """restore(): a failed history / table-set gate must stop and withhold the receipt."""

    def _prep(self):
        rel = self.release
        backup = self.root / "backup"
        backup.mkdir(exist_ok=True)
        (backup / "database-defaults.tsv").write_text("utf8mb4\tutf8mb4_0900_ai_ci")
        (backup / "database-uuid.sha256").write_text("old-uuid")
        (backup / "flyway-history.tsv").write_bytes(b"1\t1.0\tV1")
        (backup / "tables.tsv").write_bytes(b"site_event\tworks")
        (backup / "database.sql").write_bytes(b"X" * 120000)
        (backup / "restore.log").touch()
        ns = self.root / "ns"
        ns.mkdir(exist_ok=True)
        ns_self = ns / "self-net"
        ns_init = ns / "init-net"
        ns_self.symlink_to("nsA-target")
        ns_init.symlink_to("nsB-target")
        scratch = self.root / "scratch"
        scratch.mkdir(exist_ok=True)
        (scratch / "mysql.sock").touch()
        return backup, ns_self, ns_init, scratch

    def _patch_restore_env(self, backup, ns_self, ns_init, scratch, history_out, tables_out):
        rel = self.release

        def path_factory(*args, **kwargs):
            redir = {"/proc/self/ns/net": str(ns_self), "/proc/1/ns/net": str(ns_init)}
            if args and isinstance(args[0], str) and args[0] in redir:
                args = (redir[args[0]],) + tuple(args[1:])
            return Path(*args, **kwargs)

        def fake_sql(query, socket=None):
            q = str(query)
            if "@@datadir" in q:
                return "\t".join([str(scratch), "1", "new-uuid"]).encode()
            if "flyway_schema_history" in q:
                return history_out
            if "information_schema.tables" in q:
                return tables_out
            if "COUNT(*) FROM qingfeng_music.site_event" in q:
                return b"7"
            return b""

        self.patch("Path", path_factory)
        self.patch("pwd", SimpleNamespace(getpwnam=lambda n: SimpleNamespace(pw_uid=0, pw_gid=0)))
        self.patch("run", _FakeRun)
        self.patch("subprocess", SimpleNamespace(
            Popen=lambda *a, **k: _FakeProc(),
            CalledProcessError=_subprocess.CalledProcessError))
        self.patch("tempfile", SimpleNamespace(
            TemporaryDirectory=lambda *a, **k: _DirContext(str(scratch))))
        self.patch("sql", fake_sql)

    def test_restore_history_mismatch_blocks_and_withholds_receipt(self):
        backup, ns_self, ns_init, scratch = self._prep()
        self._patch_restore_env(backup, ns_self, ns_init, scratch,
                                history_out=b"1\t2.0\tWRONG",
                                tables_out=(backup / "tables.tsv").read_bytes())
        with mock.patch("os.chown", lambda *a, **k: None), \
             mock.patch("os.listdir", lambda p: []):
            with self.assertRaises(self.release.ReleaseCheckFailed):
                self.release.restore(backup)
        self.assertFalse((backup / "restore-verification.json").exists(),
                         "restore receipt must not be written when history check fails")

    def test_restore_table_set_mismatch_blocks(self):
        backup, ns_self, ns_init, scratch = self._prep()
        self._patch_restore_env(backup, ns_self, ns_init, scratch,
                                history_out=(backup / "flyway-history.tsv").read_bytes(),
                                tables_out=b"site_event")
        with mock.patch("os.chown", lambda *a, **k: None), \
             mock.patch("os.listdir", lambda p: []):
            with self.assertRaises(self.release.ReleaseCheckFailed):
                self.release.restore(backup)
        self.assertFalse((backup / "restore-verification.json").exists())

    def test_restore_success_writes_receipt(self):
        backup, ns_self, ns_init, scratch = self._prep()
        self._patch_restore_env(backup, ns_self, ns_init, scratch,
                                history_out=(backup / "flyway-history.tsv").read_bytes(),
                                tables_out=(backup / "tables.tsv").read_bytes())
        with mock.patch("os.chown", lambda *a, **k: None), \
             mock.patch("os.listdir", lambda p: []):
            self.release.restore(backup)
        receipt = json.loads((backup / "restore-verification.json").read_text())
        self.assertTrue(receipt["migrationHistoryMatches"])
        self.assertEqual(receipt["restoredSiteEvents"], 7)


class CheckSemanticsTests(Base):
    @classmethod
    def setUpClass(cls):
        cls.rel = load_release()

    def test_check_raises_on_false(self):
        with self.assertRaises(self.rel.ReleaseCheckFailed):
            self.rel.check("sentinel", False)

    def test_check_passes_on_true(self):
        self.rel.check("ok", True)

    def test_check_name_in_message(self):
        with self.assertRaises(self.rel.ReleaseCheckFailed) as cm:
            self.rel.check("my-named-check", False)
        self.assertIn("my-named-check", str(cm.exception))

    def test_check_detail_in_message(self):
        with self.assertRaises(self.rel.ReleaseCheckFailed) as cm:
            self.rel.check("with-detail", False, "extra context")
        self.assertIn("with-detail", str(cm.exception))
        self.assertIn("extra context", str(cm.exception))

    def test_release_check_failed_is_exception_subclass(self):
        self.assertTrue(issubclass(self.rel.ReleaseCheckFailed, Exception))
        self.assertTrue(issubclass(self.rel.ReleaseCheckFailed, RuntimeError))

    def test_catchable_by_bare_except_exception(self):
        with self.assertRaises(Exception) as cm:
            self.rel.check("catch-test", False)
        self.assertIsInstance(cm.exception, self.rel.ReleaseCheckFailed)

    def test_assert_vs_check_under_optimizer(self):
        if sys.flags.optimize > 0:
            try:
                assert False
            except AssertionError:
                self.fail("assert not compiled out; run with -O or -OO")
            with self.assertRaises(self.rel.ReleaseCheckFailed):
                self.rel.check("still-active", False)
        else:
            with self.assertRaises(AssertionError):
                assert False
            with self.assertRaises(self.rel.ReleaseCheckFailed):
                self.rel.check("normal-mode-check", False)


class NoAssertInScriptTests(Base):
    @classmethod
    def setUpClass(cls):
        cls.text = SCRIPT.read_text()

    def test_no_assert_statements(self):
        offenders = [f"line {i}: {l.lstrip()[:80]}"
                     for i, l in enumerate(self.text.splitlines(), 1)
                     if l.lstrip().startswith("assert ") or l.lstrip().startswith("assert(")]
        self.assertEqual(offenders, [],
                         "assert statements remain in " + SCRIPT.name + ":\n" + "\n".join(offenders))

    def test_check_helper_present(self):
        self.assertIn("def check(", self.text)
        self.assertIn("class ReleaseCheckFailed", self.text)

    def test_check_call_count(self):
        names = re.findall(r"\bcheck\(\s*'([a-z0-9-]+)'", self.text)
        self.assertEqual(len(names), 27, "expected 27 named check() calls, got %d" % len(names))
        self.assertEqual(len(set(names)), 27, "duplicate check names found")


if __name__ == "__main__":
    unittest.main(verbosity=2)
