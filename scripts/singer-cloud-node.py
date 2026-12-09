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
TERMINAL={'Success','Failed','Finished','Terminated','Error','Stopped','TimedOut'}

class SignedRpc:
    def __init__(self):self.auth=None
    def __call__(self,action,query):
        if self.auth is None:
            provider=Path(os.environ.get('QF_CLOUD_CREDENTIAL_PROVIDER') or Path(__file__).resolve().parent.parent/'.secrets/release-cloud-provider.py')
            try:
                result=subprocess.run([sys.executable,'-X','utf8','-B',str(provider),'provider'],
                    capture_output=True,encoding='utf-8',timeout=20,check=True,
                    **({'creationflags':subprocess.CREATE_NO_WINDOW} if os.name=='nt' else {}))
                auth=json.loads(result.stdout)
                if not all(isinstance(auth.get(k),str) and auth[k].strip() for k in ('access_key_id','access_key_secret')):
                    raise ValueError('Invalid provider response')
            except (OSError,subprocess.SubprocessError,ValueError,AttributeError):
                raise RuntimeError('Configure a valid private QF_CLOUD_CREDENTIAL_PROVIDER') from None
            self.auth=auth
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
            with urllib.request.urlopen(req,timeout=15,context=ssl.create_default_context()) as response:return json.load(response)
        except urllib.error.HTTPError as error:
            try:code=json.load(error).get('Code','unknown')
            except Exception:code='unparsed'
            raise RuntimeError(action+' HTTP '+str(error.code)+' '+str(code)) from None


# Match the existing Windows fixture's native DACL check. Local administrators
# are trusted just as root is on POSIX; Python 3.13 mkdir(0o700) grants them access.
WINDOWS_JOURNAL_ACL = r"""
$ErrorActionPreference = 'Stop'
try {
    $current = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    $allowed = @($current, 'S-1-5-18', 'S-1-5-32-544')
    $acl = Get-Acl -LiteralPath $env:QF_CLOUD_JOURNAL_PATH
    $owner = $acl.GetOwner([Security.Principal.SecurityIdentifier]).Value
    if ($owner -notin $allowed) { exit 3 }
    $sd = [Security.AccessControl.RawSecurityDescriptor]::new($acl.GetSecurityDescriptorBinaryForm(), 0)
    if ($null -eq $sd.DiscretionaryAcl) { exit 3 }
    $currentCanAccess = $false
    foreach ($ace in $sd.DiscretionaryAcl) {
        if ($ace.AceType -eq [Security.AccessControl.AceType]::AccessDenied) { continue }
        $sid = $ace.SecurityIdentifier.Value
        # CPython 3.13 mkdir(0o700) grants OWNER RIGHTS (OW), not a literal user SID.
        if ($ace.AceType -ne [Security.AccessControl.AceType]::AccessAllowed -or
            ($sid -notin $allowed -and $sid -ne 'S-1-3-4')) { exit 3 }
        if (($sid -eq $current -or ($sid -eq 'S-1-3-4' -and $owner -eq $current)) -and $ace.AccessMask -ne 0 -and
            -not $ace.AceFlags.HasFlag([Security.AccessControl.AceFlags]::InheritOnly)) {
            $currentCanAccess = $true
        }
    }
    if (-not $currentCanAccess) { exit 3 }
} catch { exit 4 }
exit 0
"""


def require_private_journal(path):
    error='Cloud invocation journal permissions are unsafe'
    if path.is_symlink() or not path.is_dir():raise RuntimeError(error)
    if os.name!='nt':
        if path.stat().st_mode & 0o077:raise RuntimeError(error)
        return
    if path.resolve()!=path.absolute():raise RuntimeError(error)
    executable=Path(os.environ.get('SystemRoot','C:/Windows'))/'System32/WindowsPowerShell/v1.0/powershell.exe'
    encoded=base64.b64encode(WINDOWS_JOURNAL_ACL.encode('utf-16-le')).decode('ascii')
    # A PowerShell 7 parent can otherwise load incompatible modules in Windows PowerShell 5.1.
    environment={k:v for k,v in os.environ.items() if k.upper()!='PSMODULEPATH'}
    environment['QF_CLOUD_JOURNAL_PATH']=str(path.absolute())
    try:
        result=subprocess.run([str(executable),'-NoProfile','-NonInteractive','-EncodedCommand',encoded],
            env=environment,stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=20,creationflags=subprocess.CREATE_NO_WINDOW)
    except (OSError,subprocess.SubprocessError):raise RuntimeError(error) from None
    if result.returncode:raise RuntimeError(error)


class CloudNodeTransport:
    def __init__(self,release,*,uncertain_type,rpc=None,journal_dir=None):
        self.release=release;self.uncertain=uncertain_type;self.rpc=rpc if rpc is not None else SignedRpc()
        self.directory=Path(journal_dir) if journal_dir is not None else release.path.parent/'cloud-invocations'
        self.directory.mkdir(mode=0o700,parents=True,exist_ok=True)
        require_private_journal(self.directory)
    def save(self,path,record):
        tmp=path.with_name(path.name+'.'+uuid.uuid4().hex+'.pending')
        try:
            with os.fdopen(os.open(str(tmp),os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),'w',encoding='utf-8') as out:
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
    @staticmethod
    def command(source):
        compressed=base64.b85encode(lzma.compress(source.encode(),preset=9)).decode('ascii')
        return "python3 -B - <<'QF_CLOUD_NODE'\nimport base64,lzma\nexec(compile(lzma.decompress(base64.b85decode("+repr(compressed)+")),\"release-node.py\",\"exec\"))\nQF_CLOUD_NODE\n"
    def staged_node(self,node,source,seconds,binding):
        compressed=base64.b85encode(lzma.compress(source.encode(),preset=9)).decode('ascii')
        pieces=[compressed[i:i+9000] for i in range(0,len(compressed),9000)]
        digests=[hashlib.sha256(piece.encode('ascii')).hexdigest() for piece in pieces]
        stage='/data/qf-release-staging/'+binding['candidate']+'/google-link-'+binding['owner']
        # All filesystem work remains inside the existing root-only owner stage.
        common="""import os,stat,hashlib,json,tempfile,base64,lzma
from pathlib import Path
STAGE=Path(%r)
SOURCE_SHA=%r
PART_DIGESTS=%r
def private_dir(path,create=False):
    if create:
        try:path.mkdir(mode=0o700)
        except FileExistsError:pass
    info=path.lstat()
    assert stat.S_ISDIR(info.st_mode) and info.st_uid==0 and not info.st_mode & 0o077, 'Unsafe cloud packet directory'
    assert path.resolve()==path, 'Cloud packet path is redirected'
def read_part(path):
    fd=os.open(str(path),os.O_RDONLY|os.O_NOFOLLOW)
    with os.fdopen(fd,'rb') as stream:
        info=os.fstat(stream.fileno())
        assert stat.S_ISREG(info.st_mode) and info.st_uid==0 and not info.st_mode & 0o077, 'Unsafe cloud packet part'
        return stream.read()
assert os.geteuid()==0, 'Cloud packet staging requires root'
private_dir(STAGE)
PACKETS=STAGE/'cloud-packets'
private_dir(PACKETS,True)
PACKET=PACKETS/SOURCE_SHA
private_dir(PACKET,True)
"""%(stage,binding['sourceSha256'],digests)
        for index,piece in enumerate(pieces):
            writer="ACTION='cloud-stage'\n"+common+"""
INDEX=%r
PAYLOAD=%r
part=PACKET/('part'+str(INDEX))
expected=PART_DIGESTS[INDEX]
assert hashlib.sha256(PAYLOAD.encode('ascii')).hexdigest()==expected, 'Cloud part payload differs'
if part.exists() or part.is_symlink():
    assert hashlib.sha256(read_part(part)).hexdigest()==expected, 'Existing cloud part differs'
else:
    fd,temporary=tempfile.mkstemp(dir=str(PACKET),prefix='.part-')
    try:
        with os.fdopen(fd,'wb') as stream:
            stream.write(PAYLOAD.encode('ascii'));stream.flush();os.fsync(stream.fileno())
        os.replace(temporary,str(part))
    finally:
        if os.path.exists(temporary):os.unlink(temporary)
assert hashlib.sha256(read_part(part)).hexdigest()==expected, 'Cloud part write differs'
print(json.dumps(dict(node=%r,owner=%r,commit=%r,phase='cloud-stage',sourceSha256=SOURCE_SHA,part=INDEX)))
"""%(index,piece,node,binding['owner'],binding['candidate'])
            receipt=self.run_node(node,writer,60,_original_sha=binding['sourceSha256'])
            if receipt.get('sourceSha256')!=binding['sourceSha256'] or receipt.get('part')!=index:
                raise self.uncertain('Cloud staging receipt payload mismatch')
        stub=(('ACTION='+repr(binding['action'])+'\n') if binding['action'] is not None else '')+common+"""
parts=[read_part(PACKET/('part'+str(index))) for index in range(len(PART_DIGESTS))]
assert all(hashlib.sha256(piece).hexdigest()==digest for piece,digest in zip(parts,PART_DIGESTS)), 'Cloud part digest differs'
encoded=b''.join(parts)
assert hashlib.sha256(encoded).hexdigest()==%r, 'Cloud compressed payload differs'
source=lzma.decompress(base64.b85decode(encoded))
assert hashlib.sha256(source).hexdigest()==SOURCE_SHA, 'Cloud source digest differs'
exec(compile(source,'release-node.py','exec'))
"""%hashlib.sha256(compressed.encode('ascii')).hexdigest()
        return self.run_node(node,stub,seconds,_original_sha=binding['sourceSha256'])
    def run_node(self,node,source,seconds,*,_original_sha=None):
        self.release.safe()
        binding=self.binding(node,source)
        if not 1<=seconds<=600:raise RuntimeError('Cloud command timeout is outside release bounds')
        if _original_sha is not None:binding['originalSourceSha256']=_original_sha
        command=self.command(source);content=command
        if len(base64.b64encode(command.encode('utf-8')))>24576:
            if _original_sha is not None:raise RuntimeError('Cloud staging command exceeds 24 KiB encoded boundary')
            return self.staged_node(node,source,seconds,binding)
        for old in self.directory.glob('invoke-*.json'):
            previous=json.loads(old.read_text(encoding='utf-8'))
            if all(previous.get(k)==binding[k] for k in ('owner','node','candidate')) and previous.get('status') not in ('RECEIPT_CONFIRMED','KNOWN_FAILED'):
                raise self.uncertain('An existing Cloud invocation is unresolved; inspect '+old.name)
        ident=uuid.uuid4().hex;path=self.directory/('invoke-'+ident+'.json')
        record=dict(binding,status='SUBMISSION_STARTED',commandName='release-node-'+ident[:20],commandSha256=hashlib.sha256(command.encode()).hexdigest())
        claim=self.directory/('pending-'+hashlib.sha256((binding['owner']+binding['node']+binding['candidate']).encode()).hexdigest()+'.claim')
        try:
            with os.fdopen(os.open(str(claim),os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),'w',encoding='utf-8') as out:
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
        except Exception as error:
            record['submissionErrorType']=type(error).__name__[:80]
            code=re.fullmatch(r'RunCommand HTTP [0-9]{3} ([A-Za-z0-9._-]{1,160})',str(error))
            if code:record['submissionErrorCode']=code.group(1)
            self.save(path,record)
            raise self.uncertain('Cloud command submission unconfirmed; inspect '+path.name) from None
        return self.poll(path,seconds+30)
    def poll(self,path,seconds=630):
        path=Path(path)
        if path.resolve().parent!=self.directory.resolve() or path.is_symlink():raise RuntimeError('Untrusted invocation journal path')
        record=json.loads(path.read_text(encoding='utf-8'));release=self.release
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
        if claim.is_symlink() or claim.read_text(encoding='utf-8')!=path.name:raise self.uncertain('Cloud pending claim ownership differs')
        claim.unlink()
