"""Journaled Cloud Assistant transport for a digest-bound release controller."""
import ast
import base64
import datetime
import hashlib
import hmac
import json
import lzma
import os
from pathlib import Path
import re
import ssl
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

HOST='ecs.us-east-1.aliyuncs.com'
PROVIDER=Path('/Users/itit/Documents/Codex/2026-12-02/https-github-com-cheerfulmusic-cheerfulmusicapp-git/work/aliyun-wb/operate.py')
TERMINAL={'Success','Failed','Finished','Terminated','Error','Stopped','TimedOut'}

class SignedRpc:
    def __init__(self):self.auth=None
    def __call__(self,action,query):
        if self.auth is None:
            self.auth=json.loads(subprocess.check_output([sys.executable,str(PROVIDER),'provider']))
        encode=lambda values:urllib.parse.urlencode(sorted(values.items()),quote_via=urllib.parse.quote)
        sha=lambda value:hashlib.sha256(value).hexdigest()
        post=action=='RunCommand';body=encode(query).encode('utf-8') if post else b'';query_text='' if post else encode(query)
        headers={'host':HOST,'x-acs-date':datetime.datetime.now(datetime.timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ'),
            'x-acs-action':action,'x-acs-version':'2014-05-26','x-acs-signature-nonce':str(uuid.uuid4()),'x-acs-content-sha256':sha(body)}
        if post:headers['content-type']='application/x-www-form-urlencoded'
        names=';'.join(sorted(headers));text=''.join(k+':'+headers[k]+'\n' for k in sorted(headers))
        canonical='\n'.join(['POST' if post else 'GET','/',query_text,text,names,sha(body)])
        signature=hmac.new(self.auth['access_key_secret'].encode(),('ACS3-HMAC-SHA256\n'+sha(canonical.encode())).encode(),hashlib.sha256).hexdigest()
        headers['Authorization']='ACS3-HMAC-SHA256 Credential='+self.auth['access_key_id']+',SignedHeaders='+names+',Signature='+signature
        req=urllib.request.Request('https://'+HOST+'/?'+query_text,data=body if post else None,headers=headers)
        try:
            with urllib.request.urlopen(req,timeout=15,context=ssl.create_default_context(cafile='/etc/ssl/cert.pem')) as response:return json.load(response)
        except urllib.error.HTTPError as error:
            try:code=json.load(error).get('Code','unknown')
            except Exception:code='unparsed'
            raise RuntimeError(action+' HTTP '+str(error.code)+' '+str(code)) from None

class CloudNodeTransport:
    def __init__(self,release,*,uncertain_type,rpc=None,journal_dir=None):
        self.release=release;self.uncertain=uncertain_type;self.rpc=rpc if rpc is not None else SignedRpc()
        self.directory=Path(journal_dir) if journal_dir is not None else release.path.parent/'cloud-invocations'
        self.directory.mkdir(mode=0o700,parents=True,exist_ok=True)
        if self.directory.is_symlink() or self.directory.stat().st_mode & 0o077:
            raise RuntimeError('Cloud invocation journal permissions are unsafe')
    def save(self,path,record):
        tmp=path.with_name(path.name+'.'+uuid.uuid4().hex+'.pending')
        try:
            with os.fdopen(os.open(str(tmp),os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),'w') as out:
                json.dump(record,out,sort_keys=True);out.flush();os.fsync(out.fileno())
            os.replace(tmp,path)
        except OSError:
            raise self.uncertain('Cloud journal could not be persisted; preserve the release window') from None
    def binding(self,node,source):
        release=self.release
        if node not in release.nodes or not re.fullmatch('[a-f0-9]{40}',release.owner or ''):
            raise RuntimeError('Cloud command requires an owned production window')
        action=None
        for item in ast.parse(source).body:
            if isinstance(item,ast.Assign) and any(isinstance(t,ast.Name) and t.id=='ACTION' for t in item.targets):
                action=ast.literal_eval(item.value)
        return dict(owner=release.owner,node=node,instance=release.nodes[node]['instance'],candidate=release.commit,
            action=action,planSha256=release.sha,sourceSha256=hashlib.sha256(source.encode()).hexdigest())
    def run_node(self,node,source,seconds):
        self.release.safe()
        binding=self.binding(node,source)
        compressed=base64.b85encode(lzma.compress(source.encode(),preset=9)).decode('ascii')
        command="python3 -B - <<'QF_CLOUD_NODE'\nimport base64,lzma\nexec(compile(lzma.decompress(base64.b85decode("+repr(compressed)+")),\"release-node.py\",\"exec\"))\nQF_CLOUD_NODE\n"
        content=command
        if len(content.encode('utf-8'))>24576:raise RuntimeError('Cloud command exceeds 24 KiB UTF-8 boundary')
        if not 1<=seconds<=600:raise RuntimeError('Cloud command timeout is outside release bounds')
        for old in self.directory.glob('invoke-*.json'):
            previous=json.loads(old.read_text())
            if all(previous.get(k)==binding[k] for k in ('owner','node','candidate')) and previous.get('status') not in ('RECEIPT_CONFIRMED','KNOWN_FAILED'):
                raise self.uncertain('An existing Cloud invocation is unresolved; inspect '+old.name)
        ident=uuid.uuid4().hex;path=self.directory/('invoke-'+ident+'.json')
        record=dict(binding,status='SUBMISSION_STARTED',commandName='release-node-'+ident[:20],commandSha256=hashlib.sha256(command.encode()).hexdigest())
        claim=self.directory/('pending-'+hashlib.sha256((binding['owner']+binding['node']+binding['candidate']).encode()).hexdigest()+'.claim')
        try:
            with os.fdopen(os.open(str(claim),os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),'w') as out:
                out.write(path.name);out.flush();os.fsync(out.fileno())
        except FileExistsError:raise self.uncertain('A Cloud node command is already pending; reconcile its journal') from None
        record['claim']=claim.name
        self.save(path,record)
        try:
            reply=self.rpc('RunCommand',{'RegionId':'us-east-1','InstanceId.1':binding['instance'],'Type':'RunShellScript',
                'CommandContent':content,'ContentEncoding':'PlainText','KeepCommand':'false','Timeout':str(seconds),'Name':record['commandName']})
            invocation=reply['InvokeId']
            if not isinstance(invocation,str) or not invocation:raise ValueError('Missing invocation')
            record.update(InvokeId=invocation,status='SUBMITTED');self.save(path,record)
        except Exception:
            raise self.uncertain('Cloud command submission unconfirmed; inspect '+path.name) from None
        return self.poll(path,seconds+30)
    def poll(self,path,seconds=630):
        path=Path(path)
        if path.resolve().parent!=self.directory.resolve() or path.is_symlink():raise RuntimeError('Untrusted invocation journal path')
        record=json.loads(path.read_text());release=self.release
        if (record.get('owner')!=release.owner or record.get('planSha256')!=release.sha
                or record.get('candidate')!=release.commit or record.get('node') not in release.nodes
                or record.get('instance')!=release.nodes[record['node']]['instance'] or not record.get('InvokeId')):
            raise RuntimeError('Cloud invocation does not match the reviewed window')
        until=time.monotonic()+seconds
        while time.monotonic()<until:
            try:release.safe()
            except Exception:raise self.uncertain('Cloud window verification unavailable during polling; inspect '+path.name) from None
            try:reply=self.rpc('DescribeInvocationResults',{'RegionId':'us-east-1','InvokeId':record['InvokeId'],'ContentEncoding':'Base64'})
            except Exception:raise self.uncertain('Cloud result unconfirmed; poll '+path.name) from None
            try:
                rows=reply.get('Invocation',{}).get('InvocationResults',{}).get('InvocationResult',[])
                if not isinstance(rows,list) or any(not isinstance(row,dict) for row in rows):raise ValueError('Malformed result')
            except Exception:raise self.uncertain('Cloud result structure is unconfirmed; inspect '+path.name) from None
            for row in rows:
                if row.get('InstanceId')!=record['instance']:raise self.uncertain('Cloud invocation instance mismatch')
                state=row.get('InvocationStatus');record.update(remoteStatus=state,exitCode=row.get('ExitCode'));self.save(path,record)
                if state not in TERMINAL:continue
                if state in ('Terminated','Error','Stopped','TimedOut'):
                    raise self.uncertain('Cloud command ended without a proven receipt; inspect '+path.name)
                try:output=base64.b64decode(row.get('Output',''),validate=True).decode()
                except Exception:raise self.uncertain('Cloud output cannot be decoded; inspect '+path.name) from None
                if row.get('ExitCode')!=0:
                    safe=[line for line in output.splitlines() if re.fullmatch(r'(?:RuntimeError|ValueError|AssertionError): [ A-Za-z0-9._-]{1,160}',line)]
                    if not safe:raise self.uncertain('Cloud nonzero exit is not a proven failure; inspect '+path.name)
                    record.update(status='KNOWN_FAILED',safeError=safe[-1]);self.save(path,record);self.release_claim(path,record)
                    raise RuntimeError(record['node']+' operation failed '+safe[-1])
                receipt=None
                for line in reversed(output.strip().splitlines()):
                    try:doc=json.loads(line)
                    except ValueError:continue
                    if isinstance(doc,dict):receipt=doc;break
                if receipt is None:raise self.uncertain('Cloud success lacks a valid node receipt; inspect '+path.name)
                if any(receipt.get(k)!=v for k,v in {'node':record['node'],'owner':record['owner'],'commit':record['candidate']}.items()):
                    raise self.uncertain('Cloud node receipt identity mismatch; inspect '+path.name)
                if record.get('action') is not None and receipt.get('phase')!=record['action']:
                    raise self.uncertain('Cloud node receipt action mismatch; inspect '+path.name)
                record.update(status='RECEIPT_CONFIRMED',receipt=receipt);self.save(path,record);self.release_claim(path,record)
                return receipt
            time.sleep(2)
        raise self.uncertain('Cloud result timed out; poll '+path.name)

    def release_claim(self,path,record):
        name=record.get('claim','')
        if not name or Path(name).name!=name:raise self.uncertain('Cloud pending claim metadata differs')
        claim=self.directory/name
        if claim.is_symlink() or claim.read_text()!=path.name:raise self.uncertain('Cloud pending claim ownership differs')
        claim.unlink()
