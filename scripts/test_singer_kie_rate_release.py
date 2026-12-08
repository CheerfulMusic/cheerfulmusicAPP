"""Offline proofs for worker-only KIE rollout ordering."""
import importlib.util
import io
import tempfile
import zipfile
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock
sys.path.insert(0,str(Path(__file__).resolve().parent))
spec=importlib.util.spec_from_file_location('kie_rate_operator',Path(__file__).with_name('singer-kie-rate-release.py'))
operator=importlib.util.module_from_spec(spec);spec.loader.exec_module(operator)

class Window:
    def __init__(self):self.retained=False
    def __enter__(self):return 'a'*40
    def __exit__(self,kind,value,trace):self.retained=kind is not None;return False

class KieWorkerTest(unittest.TestCase):
    def harness(self,fail=None):
        r=object.__new__(operator.Release);r.nodes={'A':{},'B':{}};r.owner=None
        r.repo=Path('.');r.commit=operator.CANDIDATE;r.worker_attempted=False
        w=Window();r.mutex=Mock();r.mutex.window.return_value=w;events=[]
        r.safe=Mock();r.preview=Mock();r.position=Mock(return_value=(100,100));r.note=Mock();r.upload=Mock()
        def node(name,action):
            events.append((name,action))
            if action=='worker':self.assertTrue(r.worker_attempted)
            if fail:fail(name,action)
            return {'stage':'/private/stage','primaryGtid':'12345678-1234-1234-1234-123456789abc:1-42','verifiedAt':1}
        r.node=Mock(side_effect=node)
        return r,events,w

    def test_only_worker_changes_and_api_is_proved_after_resume(self):
        r,e,w=self.harness();self.assertTrue(r.publish())
        r.upload.assert_called_once_with('B','/private/stage')
        self.assertLess(e.index(('B','prepare')),e.index(('A','hold_intake')))
        self.assertNotIn(('B','prepare_worker'),e)
        self.assertLess(e.index(('B','hold_intake')),e.index(('A','drain_watermark')))
        self.assertLess(e.index(('A','drain_watermark')),e.index(('B','worker')))
        self.assertLess(e.index(('B','prove_worker')),e.index(('A','resume_intake')))
        self.assertLess(e.index(('B','resume_intake')),e.index(('A','pre')))
        self.assertFalse(any(action in ('api','site','rollback') for _,action in e))
        self.assertFalse(w.retained)

    def test_known_worker_failure_restores_before_resuming(self):
        def fail(n,a):
            if a=='worker':raise RuntimeError('known failed switch')
        r,e,w=self.harness(fail);self.assertFalse(r.publish())
        self.assertLess(e.index(('B','rollback_worker')),e.index(('B','prove_worker')))
        self.assertLess(e.index(('B','prove_worker')),e.index(('A','resume_intake')))
        self.assertFalse(w.retained)

    def test_unknown_switch_preserves_lock_and_intake_hold(self):
        def fail(n,a):
            if a=='worker':raise operator.transport.UncertainOperation('switch unconfirmed')
        r,e,w=self.harness(fail)
        with self.assertRaises(operator.transport.UncertainOperation):r.publish()
        self.assertTrue(w.retained);self.assertNotIn(('B','rollback_worker'),e);self.assertNotIn(('A','resume_intake'),e)

    def test_failed_worker_restore_retains_lock(self):
        def fail(n,a):
            if a in ('worker','rollback_worker'):raise RuntimeError('worker unavailable')
        r,e,w=self.harness(fail)
        with self.assertRaises(RuntimeError):r.publish()
        self.assertTrue(w.retained);self.assertNotIn(('A','resume_intake'),e)

    def test_partial_hold_is_released_without_worker_change(self):
        def fail(n,a):
            if (n,a)==('A','hold_intake'):raise RuntimeError('hold acknowledgement failed')
        r,e,w=self.harness(fail);self.assertFalse(r.publish())
        self.assertFalse(r.worker_attempted);self.assertIn(('A','resume_intake'),e);self.assertNotIn(('B','rollback_worker'),e)
        self.assertFalse(w.retained)

    @staticmethod
    def migration_fixture(folder,name,newline,changed=False):
        library=io.BytesIO()
        with zipfile.ZipFile(library,'w') as nested:
            for version in range(1,92):
                sql='CREATE TABLE example_'+str(version)+' (id BIGINT);\n'
                if changed and version==87:sql='CREATE TABLE example_87 (id VARCHAR(64));\n'
                nested.writestr('db/migration/V'+str(version)+'__fixture.sql',sql.replace('\n',newline).encode())
        path=Path(folder)/name
        with zipfile.ZipFile(path,'w') as jar:
            jar.writestr('BOOT-INF/classes/release-commit.txt',operator.CANDIDATE+'\n')
            jar.writestr('BOOT-INF/lib/qf-infrastructure-fixture.jar',library.getvalue())
        return path

    def test_migration_line_endings_are_equivalent(self):
        with tempfile.TemporaryDirectory(prefix='kie-migration-eol-') as folder:
            unix=self.migration_fixture(folder,'unix.jar','\n')
            windows=self.migration_fixture(folder,'windows.jar','\r\n')
            first=operator.migrations(unix,operator.CANDIDATE)
            second=operator.migrations(windows,operator.CANDIDATE)
            self.assertEqual(len(first),91)
            self.assertEqual(first,second)

    def test_substantive_migration_change_is_rejected(self):
        with tempfile.TemporaryDirectory(prefix='kie-migration-content-') as folder:
            original=self.migration_fixture(folder,'original.jar','\r\n')
            changed=self.migration_fixture(folder,'changed.jar','\n',changed=True)
            with self.assertRaisesRegex(RuntimeError,'Worker migration resources changed'):
                operator.need(operator.migrations(original,operator.CANDIDATE)==operator.migrations(changed,operator.CANDIDATE),
                    'Worker migration resources changed')

    def test_source_scope_is_six_non_schema_files(self):
        self.assertEqual(operator.BASE,'5f6902a9d450c704a74a8c830d00e0ef48b9635f')
        self.assertEqual(operator.API,operator.BASE)
        self.assertEqual(len(operator.CHANGES),6)
        self.assertFalse(any('/db/' in p or p.endswith('.sql') for p in operator.CHANGES))
        self.assertEqual(operator.CANDIDATE,'10c033ee1c021f7b9d226520c19fb742e3d3fec5')

if __name__=='__main__':unittest.main()
