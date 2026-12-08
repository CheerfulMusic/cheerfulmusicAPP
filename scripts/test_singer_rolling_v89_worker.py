"""Offline rollout ordering proofs; never contacts production."""
import ast
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0,str(Path(__file__).resolve().parent))
spec=importlib.util.spec_from_file_location('rolling_worker_operator',Path(__file__).with_name('singer-rolling-v89.py'))
rolling=importlib.util.module_from_spec(spec)
spec.loader.exec_module(rolling)

class Window:
    def __init__(self):self.retained=False
    def __enter__(self):return 'a'*40
    def __exit__(self,kind,value,trace):self.retained=kind is not None;return False

class WorkerRolloutTest(unittest.TestCase):
    def harness(self,worker=True,fail=None):
        release=object.__new__(rolling.Release)
        release.worker_rollout=worker
        release.worker_attempted=False
        release.nodes={'A':{},'B':{}}
        release.repo=Path('.')
        release.commit='b'*40
        release.owner=None
        window=Window()
        release.mutex=Mock()
        release.mutex.window.return_value=window
        events=[]
        for name in ('preview','safe','policy','public'):
            setattr(release,name,Mock())
        release.backup=Mock(return_value={})
        release.position=Mock(return_value=(100,100))
        release.upload=Mock()
        release.note=Mock()
        release.route=Mock()
        release.recover=Mock(side_effect=lambda attempted:events.append(('recover',tuple(attempted))))
        def node(name,action):
            events.append((name,action))
            if action=='worker':self.assertTrue(release.worker_attempted)
            if fail:fail(name,action)
            return {'stage':'/private/stage','primaryGtid':'12345678-1234-1234-1234-123456789abc:1-42','verifiedAt':rolling.time.time()}
        release.node=Mock(side_effect=node)
        return release,events,window

    def test_worker_is_staged_and_attempt_recorded_before_switch(self):
        release,events,window=self.harness()
        self.assertTrue(release.publish())
        self.assertLess(events.index(('B','prepare_worker')),events.index(('A','hold_intake')))
        self.assertLess(events.index(('B','hold_intake')),events.index(('A','drain_watermark')))
        self.assertLess(events.index(('A','drain_watermark')),events.index(('B','drain_worker')))
        self.assertEqual(release.primary_watermark,'12345678-1234-1234-1234-123456789abc:1-42')
        self.assertLess(events.index(('B','prove_worker')),events.index(('A','api')))
        self.assertLess(events.index(('B','prove')),events.index(('A','resume_intake')))
        self.assertGreater(release.intake_closed_at,0)
        self.assertIn('verifiedAt',release.primary_drain)
        self.assertFalse(window.retained)

    def test_primary_drain_receipt_and_intake_time_are_passed_to_node_packet(self):
        release=object.__new__(rolling.Release)
        release.safe=Mock()
        release.nodes={'B':{'privateIp':'10.0.0.2'}}
        release.commit='b'*40;release.owner='a'*40
        release.art={};release.pins={'B':{}};release.worker_rollout=True
        release.plan={'siteProgram':{},'nodeProgram':{}}
        release.primary_watermark='12345678-1234-1234-1234-123456789abc:1-42'
        release.primary_drain={'primaryGtid':release.primary_watermark,'verifiedAt':12345}
        release.intake_closed_at=12200
        release.run_node=Mock(return_value={'node':'B','phase':'drain_worker','commit':release.commit,'owner':release.owner})
        packet=Mock();packet.read_text.return_value=''
        with patch.object(rolling,'checked',return_value=packet):release.node('B','drain_worker')
        tree=ast.parse(release.run_node.call_args.args[1])
        params={n.targets[0].id:ast.literal_eval(n.value) for n in tree.body if isinstance(n,ast.Assign)}
        self.assertEqual(params['PRIMARY_DRAIN'],release.primary_drain)
        self.assertEqual(params['INTAKE_CLOSED_AT'],12200)
        self.assertEqual(params['PRIMARY_WATERMARK'],release.primary_watermark)

    def test_invalid_primary_watermark_prevents_worker_mutation(self):
        release,events,_=self.harness()
        original=release.node.side_effect
        def node(name,action):
            result=original(name,action)
            if action=='drain_watermark':result['primaryGtid']='invalid'
            return result
        release.node.side_effect=node
        self.assertFalse(release.publish())
        self.assertNotIn(('B','worker'),events)
        self.assertNotIn(('B','drain_worker'),events)
        self.assertFalse(release.worker_attempted)

    def test_legacy_api_only_rollout_never_touches_worker_or_intake(self):
        release,events,_=self.harness(False)
        self.assertTrue(release.publish())
        self.assertFalse(any(action in ('worker','prepare_worker','hold_intake','resume_intake','prove_worker') for _,action in events))
        self.assertFalse(release.worker_attempted)

    def test_known_worker_failure_rolls_back_under_hold_before_resume(self):
        def fail(node,action):
            if action=='worker':raise RuntimeError('known failed activation')
        release,events,window=self.harness(fail=fail)
        self.assertFalse(release.publish())
        self.assertIn(('recover',()),events)
        self.assertLess(events.index(('B','rollback_worker')),events.index(('recover',())))
        self.assertLess(events.index(('B','rollback_worker')),events.index(('B','prove_worker')))
        self.assertLess(events.index(('B','prove_worker')),events.index(('A','resume_intake')))
        self.assertFalse(window.retained)

    def test_failed_worker_identity_is_restored_before_api_rollback(self):
        for broken_identity in ('pid-zero','old-pid-with-candidate-marker'):
            with self.subTest(identity=broken_identity):
                state={'broken':False,'restored':False}
                def fail(node,action):
                    if (node,action)==('A','api'):
                        state['broken']=True
                        raise RuntimeError(broken_identity)
                    if action=='rollback_worker':state['restored']=True
                    if action=='prove_worker' and state['broken']:
                        self.assertTrue(state['restored'])
                release,events,window=self.harness(fail=fail)
                def recover(attempted):
                    self.assertTrue(state['restored'],'API rollback observed an unrestored worker')
                    events.append(('recover',tuple(attempted)))
                release.recover.side_effect=recover
                self.assertFalse(release.publish())
                self.assertLess(events.index(('B','rollback_worker')),events.index(('recover',('A',))))
                self.assertFalse(window.retained)

    def test_failed_worker_restore_keeps_lock_and_hold_without_api_recovery(self):
        def fail(node,action):
            if action in ('worker','rollback_worker'):raise RuntimeError('worker unavailable')
        release,events,window=self.harness(fail=fail)
        with self.assertRaisesRegex(RuntimeError,'worker unavailable'):release.publish()
        release.recover.assert_not_called()
        self.assertTrue(window.retained)
        self.assertNotIn(('A','resume_intake'),events)
        self.assertNotIn(('B','resume_intake'),events)

    def test_unknown_worker_switch_keeps_lock_and_intake_hold(self):
        def fail(node,action):
            if action=='worker':raise rolling.UncertainOperation('unconfirmed worker switch')
        release,events,window=self.harness(fail=fail)
        with self.assertRaises(rolling.UncertainOperation):release.publish()
        self.assertTrue(window.retained)
        release.recover.assert_not_called()
        self.assertNotIn(('B','rollback_worker'),events)
        self.assertNotIn(('A','resume_intake'),events)

    def test_failed_first_hold_is_released_even_before_worker_attempt(self):
        def fail(node,action):
            if (node,action)==('A','hold_intake'):raise RuntimeError('hold committed but acknowledgement failed')
        release,events,_=self.harness(fail=fail)
        self.assertFalse(release.publish())
        self.assertFalse(release.worker_attempted)
        self.assertIn(('A','resume_intake'),events)
        self.assertNotIn(('B','rollback_worker'),events)

if __name__=='__main__':unittest.main()
