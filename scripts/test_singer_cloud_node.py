"""Offline Cloud Assistant failure and identity tests; no credentials or network."""
import base64,hashlib,hmac,importlib.util,io,json,lzma,os,tempfile,unittest,urllib.parse
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock,patch
spec=importlib.util.spec_from_file_location('cloud_node',Path(__file__).with_name('singer-cloud-node.py'))
cloud=importlib.util.module_from_spec(spec);spec.loader.exec_module(cloud)
class Unknown(RuntimeError):pass
class SignedRpcTest(unittest.TestCase):
 def test_runcommand_posts_signed_body_and_describe_remains_get(self):
  rpc=cloud.SignedRpc();rpc.auth={'access_key_id':'offline-id','access_key_secret':'offline-secret'}
  params={'RegionId':'us-east-1','CommandContent':'print("中文 + & ?")\n','ContentEncoding':'PlainText'}
  for action,post in [('RunCommand',True),('DescribeInvocationResults',False)]:
   with self.subTest(action=action),patch.object(cloud.urllib.request,'urlopen',return_value=io.BytesIO(b'{}')) as open_url,patch.object(cloud.ssl,'create_default_context',return_value=None):
    self.assertEqual(rpc(action,params),{})
    request=open_url.call_args.args[0];url=urllib.parse.urlsplit(request.full_url)
    encoded=urllib.parse.urlencode(sorted(params.items()),quote_via=urllib.parse.quote)
    body=encoded.encode('utf-8') if post else b''
    self.assertEqual(request.get_method(),'POST' if post else 'GET')
    self.assertEqual(request.data,body if post else None);self.assertEqual(url.query,'' if post else encoded)
    headers={key.lower():value for key,value in request.header_items()}
    self.assertEqual(headers.get('content-type'),'application/x-www-form-urlencoded' if post else None)
    self.assertEqual(headers['x-acs-content-sha256'],hashlib.sha256(body).hexdigest())
    authorization=headers.pop('authorization');names=';'.join(sorted(headers))
    canonical='\n'.join([request.get_method(),'/',url.query,''.join(key+':'+headers[key]+'\n' for key in sorted(headers)),names,hashlib.sha256(body).hexdigest()])
    signature=hmac.new(b'offline-secret',('ACS3-HMAC-SHA256\n'+hashlib.sha256(canonical.encode()).hexdigest()).encode(),hashlib.sha256).hexdigest()
    self.assertEqual(authorization,'ACS3-HMAC-SHA256 Credential=offline-id,SignedHeaders='+names+',Signature='+signature)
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
  query=rpc.call_args_list[0].args[1]
  self.assertEqual(query['ContentEncoding'],'PlainText')
  self.assertTrue(query['CommandContent'].startswith("python3 -B - <<'QF_CLOUD_NODE'\n"))
  self.assertLessEqual(len(query['CommandContent'].encode('utf-8')),24576)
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
 def test_plaintext_accepts_payload_that_outer_base64_would_reject(self):
  source="PAYLOAD="+repr(base64.b64encode(os.urandom(15000)).decode())
  rpc=Mock(side_effect=[{'InvokeId':'t-reviewed'},self.reply()])
  self.assertEqual(self.transport(rpc).run_node('B',source,120),self.receipt)
  command=rpc.call_args_list[0].args[1]['CommandContent']
  self.assertLessEqual(len(command.encode('utf-8')),24576)
  self.assertGreater(len(base64.b64encode(command.encode('utf-8'))),24576)
  compressed=command.split('base64.b85decode(',1)[1].split(')),',1)[0]
  import ast
  self.assertEqual(lzma.decompress(base64.b85decode(ast.literal_eval(compressed))).decode(),source)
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
