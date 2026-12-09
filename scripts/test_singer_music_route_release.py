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
spec=importlib.util.spec_from_file_location('music_route_operator',Path(__file__).with_name('singer-music-route-release.py'))
operator=importlib.util.module_from_spec(spec);spec.loader.exec_module(operator)

class Window:
    def __init__(self):self.retained=False
    def __enter__(self):return 'a'*40
    def __exit__(self,kind,value,trace):self.retained=kind is not None;return False

class MusicRoutingReleaseTest(unittest.TestCase):
    def harness(self,fail=None):
        r=object.__new__(operator.Release);r.nodes={'A':{},'B':{}};r.owner=None
        r.repo=Path('.');r.commit='a'*40;r.worker_attempted=False
        w=Window();r.mutex=Mock();r.mutex.window.return_value=w;events=[]
        r.safe=Mock();r.preview=Mock();r.position=Mock(return_value=(100,100));r.note=Mock();r.upload=Mock();r.public=Mock()
        r.route=Mock(side_effect=lambda action,node,target:events.append(('route',action,node)))
        r.recover=Mock(side_effect=lambda attempted:events.append(('recover',tuple(attempted))))
        def node(name,action):
            events.append((name,action))
            if action=='worker':self.assertTrue(r.worker_attempted)
            if fail:fail(name,action)
            return {'stage':'/private/stage','primaryGtid':'12345678-1234-1234-1234-123456789abc:1-42','verifiedAt':1}
        r.node=Mock(side_effect=node)
        return r,events,w

    def test_worker_then_apis_are_rolled_while_intake_is_held(self):
        r,e,w=self.harness();self.assertTrue(r.publish())
        self.assertEqual([c.args[0] for c in r.upload.call_args_list],['A','B'])
        self.assertLess(e.index(('B','prepare_worker')),e.index(('A','hold_intake')))
        self.assertLess(e.index(('B','hold_intake')),e.index(('A','drain_watermark')))
        self.assertLess(e.index(('B','prove_worker')),e.index(('A','api')))
        self.assertLess(e.index(('A','api')),e.index(('B','api')))
        self.assertLess(e.index(('B','prove')),e.index(('A','resume_intake')))
        self.assertLess(e.index(('B','resume_intake')),e.index(('A','pre')))
        self.assertEqual([item for item in e if item[0]=='route'],
            [('route','drain','A'),('route','warm','A'),('route','swap','A'),('route','restore','B')])
        r.public.assert_called_once();self.assertFalse(w.retained)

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

    def prepared_harness(self,fail=None):
        r,e,w=self.harness(fail)
        r.prepared_binding=Mock();r.check_prepared=Mock()
        return r,e,w

    def test_resume_reuses_prepared_artifacts_and_reholds_with_fresh_drain(self):
        r,e,w=self.prepared_harness();r.intake_closed_at=0
        self.assertTrue(r.publish('b'*40))
        r.mutex.window.assert_not_called();r.upload.assert_not_called()
        r.mutex.release.assert_called_once_with(r.repo,'b'*40)
        r.prepared_binding.assert_called_once_with('b'*40);r.check_prepared.assert_called_once()
        self.assertFalse(any(action in ('init','prepare','prepare_worker') for node,action in (item for item in e if len(item)==2 and item[0] in ('A','B'))))
        self.assertLess(e.index(('B','hold_intake')),e.index(('A','drain_watermark')))
        self.assertGreater(r.intake_closed_at,0)

    def test_resume_unknown_never_releases_existing_owner(self):
        def fail(n,a):
            if a=='worker':raise operator.transport.UncertainOperation('unconfirmed')
        r,e,w=self.prepared_harness(fail)
        with self.assertRaises(operator.transport.UncertainOperation):r.publish('b'*40)
        r.mutex.release.assert_not_called();self.assertNotIn(('A','resume_intake'),e)

    def test_resume_known_failure_recovers_before_releasing_existing_owner(self):
        def fail(n,a):
            if a=='worker':raise RuntimeError('known failure')
        r,e,w=self.prepared_harness(fail)
        self.assertFalse(r.publish('b'*40))
        self.assertLess(e.index(('B','rollback_worker')),e.index(('A','resume_intake')))
        r.mutex.release.assert_called_once_with(r.repo,'b'*40)

    def test_prepared_binding_pins_original_plan_and_only_allows_transport_operator_revision(self):
        import json
        with tempfile.TemporaryDirectory() as folder:
            old=Path(folder)/'original.json';old.write_text(json.dumps(dict(commit='c'*40,operatorCommit='d'*40,jar={'sha256':'e'*64})))
            r=object.__new__(operator.Release);r.path=Path(folder)/'revised.json'
            r.plan=dict(json.loads(old.read_text()),operatorCommit='f'*40,nodeTransport='cloud-assistant',
                cloudNodeTransport={'path':'helper','sha256':'a'*64},
                resumePrepared={'owner':'b'*40,'plan':{'path':str(old),'sha256':operator.transport.digest(old)}})
            r.prepared_binding('b'*40)
            with self.assertRaises(RuntimeError):r.prepared_binding('a'*40)
            r.plan['commit']='a'*40
            with self.assertRaisesRegex(RuntimeError,'Prepared candidate'):r.prepared_binding('b'*40)

    def test_resume_baseline_or_lock_failure_prevents_any_mutation(self):
        r,e,w=self.prepared_harness();r.check_prepared.side_effect=RuntimeError('baseline changed')
        with self.assertRaises(RuntimeError):r.publish('b'*40)
        self.assertFalse(e);r.mutex.release.assert_not_called()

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
            jar.writestr('BOOT-INF/classes/release-commit.txt','a'*40+'\n')
            jar.writestr('BOOT-INF/lib/qf-infrastructure-fixture.jar',library.getvalue())
        return path

    def test_migration_line_endings_are_equivalent(self):
        with tempfile.TemporaryDirectory(prefix='kie-migration-eol-') as folder:
            unix=self.migration_fixture(folder,'unix.jar','\n')
            windows=self.migration_fixture(folder,'windows.jar','\r\n')
            first=operator.migrations(unix,'a'*40)
            second=operator.migrations(windows,'a'*40)
            self.assertEqual(len(first),91)
            self.assertEqual(first,second)

    def test_substantive_migration_change_is_rejected(self):
        with tempfile.TemporaryDirectory(prefix='kie-migration-content-') as folder:
            original=self.migration_fixture(folder,'original.jar','\r\n')
            changed=self.migration_fixture(folder,'changed.jar','\n',changed=True)
            with self.assertRaisesRegex(RuntimeError,'Worker migration resources changed'):
                operator.need(operator.migrations(original,'a'*40)==operator.migrations(changed,'a'*40),
                    'Worker migration resources changed')

    def test_candidate_scope_excludes_schema_payment_and_frontend_changes(self):
        self.assertEqual(operator.BASE,'cb908074c931eb5b9587fc55302831b4033a2c28')
        self.assertEqual(operator.API,operator.BASE)
        self.assertEqual(len(operator.CHANGES),9)
        self.assertFalse(any('/db/' in p or p.endswith('.sql') or '/payment/' in p or p.startswith('Qingfeng_AI_Music_VUE/')
            for p in operator.CHANGES))

    def test_api_failure_restores_worker_before_api_recovery(self):
        def fail(n,a):
            if (n,a)==('A','api'):raise RuntimeError('API failed')
        r,e,w=self.harness(fail);self.assertFalse(r.publish())
        self.assertLess(e.index(('B','rollback_worker')),e.index(('recover',('A',))))
        self.assertLess(e.index(('recover',('A',))),e.index(('A','resume_intake')))
        self.assertFalse(w.retained)

if __name__=='__main__':unittest.main()
