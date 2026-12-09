"""Offline Cloud Assistant failure and identity tests; no credentials or network."""
import base64,importlib.util,json,os,tempfile,unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock
spec=importlib.util.spec_from_file_location('cloud_node',Path(__file__).with_name('singer-cloud-node.py'))
cloud=importlib.util.module_from_spec(spec);spec.loader.exec_module(cloud)
class Unknown(RuntimeError):pass
class CloudNodeTest(unittest.TestCase):
 def setUp(self):
  self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup)
  self.root=Path(self.tmp.name);self.journals=self.root/'journals'
  self.release=SimpleNamespace(owner='a'*40,commit='b'*40,sha='c'*64,path=self.root/'plan.json',nodes={'B':{'instance':'i-reviewed'}},safe=Mock())
  self.receipt=dict(node='B',owner=self.release.owner,commit=self.release.commit,phase='resume_intake')
  self.source="ACTION='resume_intake'\nINTAKE_CLOSED_AT=1\n"
 def reply(self,code=0,output=None,status='Success',instance='i-reviewed'):
  text=json.dumps(self.receipt) if output is None else output
  return {'Invocation':{'InvocationResults':{'InvocationResult':[{'InstanceId':instance,'InvocationStatus':status,'ExitCode':code,'Output':base64.b64encode(text.encode()).decode()}]}}}
 def transport(self,rpc):return cloud.CloudNodeTransport(self.release,uncertain_type=Unknown,rpc=rpc,journal_dir=self.journals)
 def records(self):return [json.loads(p.read_text()) for p in self.journals.glob('invoke-*.json')]
 def test_success_persists_id_and_matching_receipt(self):
  rpc=Mock(side_effect=[{'InvokeId':'t-reviewed'},self.reply(output='diagnostic line\n'+json.dumps(self.receipt))])
  self.assertEqual(self.transport(rpc).run_node('B',self.source,120),self.receipt)
  saved=self.records()[0];self.assertEqual(saved['InvokeId'],'t-reviewed');self.assertEqual(saved['status'],'RECEIPT_CONFIRMED')
  self.assertFalse(list(self.journals.glob('*.claim')))
  self.assertLessEqual(len(rpc.call_args_list[0].args[1]['CommandContent']),24576)
 def test_submission_loss_blocks_changed_source_and_parameters(self):
  rpc=Mock(side_effect=OSError('private network detail'));t=self.transport(rpc)
  with self.assertRaises(Unknown):t.run_node('B',self.source,120)
  with self.assertRaises(Unknown):t.run_node('B',self.source.replace('=1','=2'),120)
  self.assertEqual(rpc.call_count,1);self.assertEqual(self.records()[0]['status'],'SUBMISSION_STARTED')
 def test_poll_loss_keeps_id_and_direct_poll_recovers_without_resubmit(self):
  rpc=Mock(side_effect=[{'InvokeId':'t-reviewed'},OSError('poll lost')]);t=self.transport(rpc)
  with self.assertRaises(Unknown):t.run_node('B',self.source,120)
  saved=next(self.journals.glob('invoke-*.json'));self.assertEqual(json.loads(saved.read_text())['InvokeId'],'t-reviewed')
  t.rpc=Mock(return_value=self.reply());self.assertEqual(t.poll(saved,1),self.receipt)
  self.assertEqual(t.rpc.call_args.args[0],'DescribeInvocationResults')
 def test_window_check_failure_after_submission_preserves_pending(self):
  self.release.safe.side_effect=[None,RuntimeError('Git remote unavailable')]
  rpc=Mock(return_value={'InvokeId':'t-reviewed'});t=self.transport(rpc)
  with self.assertRaises(Unknown):t.run_node('B',self.source,120)
  self.assertEqual(rpc.call_count,1);self.assertEqual(rpc.call_args.args[0],'RunCommand')
  self.assertEqual(self.records()[0]['status'],'SUBMITTED')
  self.assertEqual(self.records()[0]['InvokeId'],'t-reviewed')
  self.assertEqual(len(list(self.journals.glob('*.claim'))),1)
  self.release.safe.side_effect=None
  with self.assertRaises(Unknown):t.run_node('B',self.source,120)
  self.assertEqual(rpc.call_count,1)
 def test_wrong_instance_missing_instance_and_wrong_receipt_are_unknown(self):
  for instance,receipt in [('i-wrong',self.receipt),(None,self.receipt),('i-reviewed',dict(self.receipt,owner='d'*40))]:
   with self.subTest(instance=instance,receipt=receipt):
    folder=self.root/('journal-'+os.urandom(4).hex())
    t=cloud.CloudNodeTransport(self.release,uncertain_type=Unknown,rpc=Mock(side_effect=[{'InvokeId':'t'},self.reply(instance=instance,output=json.dumps(receipt))]),journal_dir=folder)
    with self.assertRaises(Unknown):t.run_node('B',self.source,120)
    self.assertNotEqual(json.loads(next(folder.glob('invoke-*.json')).read_text())['status'],'RECEIPT_CONFIRMED')
 def test_timeout_nonzero_is_unknown_but_safe_assertion_is_known(self):
  for text,known in [('subprocess.TimeoutExpired: command timed out',False),('RuntimeError: Candidate health failed',True)]:
   with self.subTest(known=known):
    folder=self.root/('journal-'+os.urandom(4).hex());rpc=Mock(side_effect=[{'InvokeId':'t'},self.reply(code=1,output=text,status='Failed')])
    t=cloud.CloudNodeTransport(self.release,uncertain_type=Unknown,rpc=rpc,journal_dir=folder)
    if known:
     with self.assertRaisesRegex(RuntimeError,'Candidate health failed'):t.run_node('B',self.source,120)
     self.assertEqual(json.loads(next(folder.glob('invoke-*.json')).read_text())['status'],'KNOWN_FAILED')
    else:
     with self.assertRaises(Unknown):t.run_node('B',self.source,120)
     self.assertNotEqual(json.loads(next(folder.glob('invoke-*.json')).read_text())['status'],'KNOWN_FAILED')
 def test_oversize_command_never_submits(self):
  rpc=Mock();t=self.transport(rpc)
  text="PAYLOAD="+repr(base64.b64encode(os.urandom(40000)).decode())
  with self.assertRaisesRegex(RuntimeError,'24 KiB'):t.run_node('B',text,120)
  rpc.assert_not_called()
 def test_foreign_journal_cannot_be_polled(self):
  rpc=Mock();t=self.transport(rpc);path=self.journals/'invoke-foreign.json';path.write_text(json.dumps({'owner':'d'*40}))
  with self.assertRaises(RuntimeError):t.poll(path,1)
  rpc.assert_not_called()
if __name__=='__main__':unittest.main()
