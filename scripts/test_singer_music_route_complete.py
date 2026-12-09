import importlib.util,unittest,sys
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock
sys.path.insert(0,str(Path(__file__).resolve().parent))
s=importlib.util.spec_from_file_location('complete',Path(__file__).with_name('singer-music-route-complete.py'));m=importlib.util.module_from_spec(s);s.loader.exec_module(m)
class CompleteTest(unittest.TestCase):
 def release(self,fail=None,held=True,worker_candidate=True):
  api=dict(pid=1,invocation='known',source='old',jar='/fixed.jar',jarSha='sha')
  def node(n,action):
   if action=='pre':return dict(api=api,intakeHeld=held)
   if action=='api' and n=='A' and fail:raise fail
   if action=='prove_worker':return dict(expected='candidate' if worker_candidate else 'baseline',routingProfileActive=worker_candidate,worker=dict(source='new',jarSha='newsha'))
   return {}
  return SimpleNamespace(prepared_binding=Mock(),safe=Mock(),git=Mock(return_value='blob'),operator='op',commit='new',art={'jarSha':'newsha'},position=Mock(side_effect=[(0,100),(100,100)]),nodes={'A':{},'B':{}},pins={n:{'api':api} for n in 'AB'},node=Mock(side_effect=node),note=Mock(),route=Mock(),public=Mock(),mutex=SimpleNamespace(release=Mock()),repo=Path('/fixed'),recover=Mock(),drain_watermark=Mock())
 def test_success_releases_only_after_readiness_and_resumes(self):
  r=self.release();self.assertTrue(m.complete(r,'a'*40));r.mutex.release.assert_called_once_with(r.repo,'a'*40)
  calls=[c.args for c in r.node.call_args_list]
  self.assertLess(calls.index(('A','api')),calls.index(('B','api')))
  self.assertGreater(calls.index(('A','resume_intake')),calls.index(('B','prove_worker'),3))
  self.assertEqual(calls[-2:],[('A','pre'),('B','pre')]);r.recover.assert_not_called()
 def test_unknown_preserves_mutex_and_does_not_rollback(self):
  r=self.release(m.module.transport.UncertainOperation('lost'))
  with self.assertRaises(m.module.transport.UncertainOperation):m.complete(r,'a'*40)
  r.mutex.release.assert_not_called();r.recover.assert_not_called()
  self.assertFalse(any(c.args[1]=='resume_intake' for c in r.node.call_args_list))
 def test_unheld_intake_stops_before_mutation(self):
  r=self.release(held=False)
  with self.assertRaisesRegex(RuntimeError,'held intake'):m.complete(r,'a'*40)
  r.route.assert_not_called();r.mutex.release.assert_not_called()
  self.assertFalse(any(c.args[1]=='api' for c in r.node.call_args_list))
 def test_baseline_worker_checkpoint_cannot_release_or_mutate_api(self):
  r=self.release(worker_candidate=False)
  with self.assertRaisesRegex(RuntimeError,'candidate worker'):m.complete(r,'a'*40)
  r.route.assert_not_called();r.mutex.release.assert_not_called()
  self.assertFalse(any(c.args[1]=='api' for c in r.node.call_args_list))
 def test_known_failure_restores_worker_before_apis(self):
  r=self.release(RuntimeError('health failed'));events=[]
  original=r.node.side_effect
  def node(n,action):events.append(action);return original(n,action)
  r.node.side_effect=node;r.recover.side_effect=lambda attempted:events.append('api-recovery')
  self.assertFalse(m.complete(r,'a'*40))
  self.assertLess(events.index('rollback_worker'),events.index('api-recovery'))
  r.mutex.release.assert_called_once();r.drain_watermark.assert_called_once()
if __name__=='__main__':unittest.main()
