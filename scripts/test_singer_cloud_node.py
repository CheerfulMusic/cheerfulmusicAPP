"""Offline Cloud Assistant failure and identity tests; no credentials or network."""
import ast,contextlib,base64,hashlib,hmac,importlib.util,io,json,lzma,os,tempfile,unittest,urllib.parse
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
   with self.subTest(action=action),patch.object(cloud.urllib.request,'urlopen',return_value=io.BytesIO(b'{}')) as open_url,patch.object(cloud.ssl,'create_default_context',return_value=None) as tls_context:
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
    tls_context.assert_called_once_with()

 def test_private_provider_accepts_utf8_path_and_hides_failed_output(self):
  with tempfile.TemporaryDirectory() as directory:
   provider=Path(directory)/'凭据 程序.py'
   provider.write_text("import json\nprint(json.dumps({'access_key_id':'offline-id','access_key_secret':'offline-secret'}))\n",encoding='utf-8')
   with patch.dict(os.environ,{'QF_CLOUD_CREDENTIAL_PROVIDER':str(provider)}),patch.object(cloud.urllib.request,'urlopen',return_value=io.BytesIO(b'{}')):
    rpc=cloud.SignedRpc();self.assertEqual(rpc('DescribeInvocationResults',{}),{})
    self.assertEqual(rpc.auth['access_key_id'],'offline-id')
   provider.write_text("import sys\nprint('private-key-from-provider',file=sys.stderr)\nraise SystemExit(2)\n",encoding='utf-8')
   with patch.dict(os.environ,{'QF_CLOUD_CREDENTIAL_PROVIDER':str(provider)}),patch.object(cloud.urllib.request,'urlopen') as request:
    with self.assertRaisesRegex(RuntimeError,'QF_CLOUD_CREDENTIAL_PROVIDER') as caught:cloud.SignedRpc()('DescribeInvocationResults',{})
    self.assertNotIn('private-key-from-provider',str(caught.exception));request.assert_not_called()

 def test_default_tls_context_still_checks_hostname_and_certificate(self):
  context=cloud.ssl.create_default_context()
  self.assertTrue(context.check_hostname)
  self.assertEqual(context.verify_mode,cloud.ssl.CERT_REQUIRED)

class CloudNodeTest(unittest.TestCase):
 def setUp(self):
  self.tmp=tempfile.TemporaryDirectory();self.addCleanup(self.tmp.cleanup)
  self.root=Path(self.tmp.name).resolve();self.journals=self.root/'journals'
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
 def test_nonprivate_journal_is_rejected_before_any_cloud_call(self):
  public=self.root/'public';public.mkdir()
  if os.name=='nt':
   executable=Path(os.environ['SystemRoot'])/'System32/icacls.exe'
   cloud.subprocess.run([str(executable),str(public),'/grant','*S-1-1-0:(OI)(CI)(RX)'],check=True,capture_output=True)
  else:public.chmod(0o755)
  rpc=Mock()
  with self.assertRaisesRegex(RuntimeError,'permissions are unsafe'):
   cloud.CloudNodeTransport(self.release,uncertain_type=Unknown,rpc=rpc,journal_dir=public)
  rpc.assert_not_called()
 def test_redirected_journal_is_rejected_before_any_cloud_call(self):
  outside=self.root/'outside';outside.mkdir(mode=0o700)
  redirect=self.root/'redirect'
  if os.name=='nt':
   executable=Path(os.environ['SystemRoot'])/'System32/WindowsPowerShell/v1.0/powershell.exe'
   code="New-Item -ItemType Junction -Path $env:QF_TEST_JUNCTION -Target $env:QF_TEST_TARGET -ErrorAction Stop | Out-Null"
   cloud.subprocess.run([str(executable),'-NoProfile','-NonInteractive','-EncodedCommand',base64.b64encode(code.encode('utf-16-le')).decode('ascii')],
    check=True,capture_output=True,env=dict(os.environ,QF_TEST_JUNCTION=str(redirect),QF_TEST_TARGET=str(outside)))
  else:redirect.symlink_to(outside,target_is_directory=True)
  rpc=Mock()
  with self.assertRaisesRegex(RuntimeError,'permissions are unsafe'):
   cloud.CloudNodeTransport(self.release,uncertain_type=Unknown,rpc=rpc,journal_dir=redirect)
  rpc.assert_not_called()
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
 def decode_command(self,command):
  compressed=command.split('base64.b85decode(',1)[1].split(')),',1)[0]
  return lzma.decompress(base64.b85decode(ast.literal_eval(compressed))).decode()
 def staged_rpc(self,original):
  self.commands=[];self.executed=[]
  stage=self.root/'owner-stage';stage.mkdir(mode=0o700)
  self.stage=stage
  live='/data/qf-release-staging/'+self.release.commit+'/google-link-'+self.release.owner
  def rpc(action,query):
   if action=='RunCommand':
    self.assertLessEqual(len(base64.b64encode(query['CommandContent'].encode())),24576)
    source=self.decode_command(query['CommandContent']);self.commands.append(source)
    local=source.replace(repr(live),repr(str(stage)))
    # Emulate the server's root-owned filesystem in a temporary user directory.
    self.assertNotIn(live,local)
    local=local.replace('info.st_uid==0','info.st_uid==os.getuid()').replace('os.geteuid()==0','os.geteuid()==os.geteuid()')
    output=io.StringIO()
    with contextlib.redirect_stdout(output):exec(compile(local,'offline-cloud-node','exec'),{})
    self.executed.append(output.getvalue())
    return {'InvokeId':'t-'+str(len(self.commands))}
   return self.reply(output=self.executed[-1])
  return rpc
 def test_oversize_transport_keeps_exact_payload_order_and_receipts_on_every_platform(self):
  original="ACTION='resume_intake'\nPAYLOAD="+repr(base64.b64encode(os.urandom(21000)).decode())
  submitted=[];last=[]
  def rpc(action,query):
   if action!='RunCommand':return self.reply(output=json.dumps(last[-1]))
   self.assertLessEqual(len(base64.b64encode(query['CommandContent'].encode('utf-8'))),24576)
   source=self.decode_command(query['CommandContent']);values={}
   for item in ast.parse(source).body:
    if isinstance(item,ast.Assign) and len(item.targets)==1 and isinstance(item.targets[0],ast.Name):
     try:values[item.targets[0].id]=ast.literal_eval(item.value)
     except (ValueError,TypeError):pass
   submitted.append(values)
   receipt=dict(self.receipt,phase=values['ACTION'])
   if values['ACTION']=='cloud-stage':receipt.update(sourceSha256=values['SOURCE_SHA'],part=values['INDEX'])
   last.append(receipt);return {'InvokeId':'offline-'+str(len(submitted))}
  self.assertEqual(self.transport(rpc).run_node('B',original,120),self.receipt)
  self.assertGreaterEqual(len(submitted),3)
  self.assertTrue(all(row['ACTION']=='cloud-stage' for row in submitted[:-1]))
  self.assertEqual(submitted[-1]['ACTION'],'resume_intake')
  self.assertEqual([row['INDEX'] for row in submitted[:-1]],list(range(len(submitted)-1)))
  payload=''.join(row['PAYLOAD'] for row in submitted[:-1])
  self.assertEqual(lzma.decompress(base64.b85decode(payload)),original.encode('utf-8'))
  self.assertTrue(all(row['SOURCE_SHA']==hashlib.sha256(original.encode('utf-8')).hexdigest() for row in submitted))
  self.assertTrue(all(record['status']=='RECEIPT_CONFIRMED' for record in self.records()))
 @unittest.skipIf(os.name=='nt','Linux server ownership and O_NOFOLLOW; Windows journal DACL is checked separately')
 def test_oversize_stages_parts_then_verifies_and_executes_exact_source(self):
  original="ACTION='resume_intake'\nPAYLOAD="+repr(base64.b64encode(os.urandom(21000)).decode())+"\nprint("+repr(json.dumps(self.receipt))+")\n"
  rpc=Mock(side_effect=self.staged_rpc(original));t=self.transport(rpc)
  self.assertEqual(t.run_node('B',original,120),self.receipt)
  self.assertGreaterEqual(len(self.commands),3)
  self.assertTrue(all(source.startswith("ACTION='cloud-stage'") for source in self.commands[:-1]))
  self.assertIn("ACTION='resume_intake'",self.commands[-1])
  original_sha=hashlib.sha256(original.encode()).hexdigest()
  self.assertTrue(all(record['originalSourceSha256']==original_sha for record in self.records()))
  self.assertTrue(all(record['status']=='RECEIPT_CONFIRMED' for record in self.records()))
  self.assertEqual(len(list((self.stage/'cloud-packets'/original_sha).glob('part*'))),len(self.commands)-1)
  self.assertTrue(all('private_dir(STAGE)' in source and 'os.O_NOFOLLOW' in source for source in self.commands))
  # Reusing each exact part is harmless; modifying any part is detected before execution.
  callback=rpc.side_effect;stub=self.commands[-1]
  callback('RunCommand',dict(CommandContent=t.command(self.commands[0])))
  part=next((self.stage/'cloud-packets'/original_sha).glob('part*'));part.write_bytes(b'tampered')
  with self.assertRaises(AssertionError):callback('RunCommand',dict(CommandContent=t.command(stub)))
  part.unlink();part.symlink_to(self.root/'outside')
  with self.assertRaises(OSError):callback('RunCommand',dict(CommandContent=t.command(stub)))
 def test_staged_submission_loss_prevents_exec_and_parameter_resubmission(self):
  original='PAYLOAD='+repr(base64.b64encode(os.urandom(21000)).decode())
  rpc=Mock(side_effect=RuntimeError('RunCommand HTTP 403 CmdContent.ExceedLimit'));t=self.transport(rpc)
  with self.assertRaises(Unknown):t.run_node('B',original,120)
  saved=self.records()[0]
  self.assertEqual(saved['action'],'cloud-stage');self.assertEqual(saved['submissionErrorType'],'RuntimeError')
  self.assertEqual(saved['submissionErrorCode'],'CmdContent.ExceedLimit')
  with self.assertRaises(Unknown):t.run_node('B',original+'\nINTAKE_CLOSED_AT=99',120)
  self.assertEqual(rpc.call_count,1)
 def test_foreign_journal_cannot_be_polled(self):
  rpc=Mock();t=self.transport(rpc);path=self.journals/'invoke-foreign.json';path.write_text(json.dumps({'owner':'d'*40}))
  with self.assertRaises(RuntimeError):t.poll(path,1)
  rpc.assert_not_called()
if __name__=='__main__':unittest.main()
