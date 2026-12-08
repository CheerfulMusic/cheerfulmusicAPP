"""Digest-bound, locked US API and frontend rolling release on unchanged V89."""
import argparse,ast,base64,hashlib,ipaddress,json,os,re,subprocess,sys,tarfile,time,zipfile,zlib
from threading import Lock
from datetime import datetime,timezone

import release_mutex as mutex
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import build_opener,ProxyHandler,Request

MAIN='refs/heads/main'
ID=r'[a-f0-9]{40}'
DIGEST=r'[a-f0-9]{64}'

class UncertainOperation(RuntimeError):
    pass

def need(ok,message):
    if not ok:raise RuntimeError(message)

def digest(path):
    sha=hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda:stream.read(1024*1024),b''):sha.update(block)
    return sha.hexdigest()

def checked(item):
    path=Path(item['path']).resolve(strict=True)
    need(re.fullmatch(DIGEST,item['sha256']) and digest(path)==item['sha256'],'Release input digest changed: '+path.name)
    return path

def command(args,cwd=None,seconds=40):
    proc=subprocess.run(args,cwd=cwd,capture_output=True,text=True,timeout=seconds)
    if proc.returncode:
        raise RuntimeError('Command failed: '+Path(args[0]).name)
    return proc.stdout

def json_output(text):
    for line in reversed(text.strip().splitlines()):
        try:
            doc=json.loads(line)
            if isinstance(doc,dict):return doc
        except ValueError:continue
    raise RuntimeError('No signed-transport receipt')

class Release:
    def __init__(self,path,sha):
        need(digest(path)==sha,'Use the exact reviewed release plan SHA-256')
        self.path=path;self.sha=sha;self.plan=json.loads(path.read_bytes())
        p=self.plan;self.commit=p['commit'];self.repo=Path(p['repo']).resolve(strict=True);self.owner=None
        self.base=p['productionCommit'];self.operator=p['operatorCommit'];self.nodes=p['nodes']
        self.worker_rollout=p.get('windowScope')=='us-api-a-b-worker-unchanged-v89'
        self.worker_attempted=False
        self.started=time.monotonic()
        self.transfer_owner=p.get('reuseVerifiedTransferOwner')
        need(self.transfer_owner is None or re.fullmatch(ID,self.transfer_owner),'Invalid prior transfer owner')
        self.refs_lock=Lock()
        need(set(self.nodes)=={'A','B'} and list(self.nodes)==['A','B']
             and len({row['instance'] for row in self.nodes.values()})==2
             and all(re.fullmatch(r'i-[a-z0-9]+',row['instance']) and ipaddress.ip_address(row['privateIp']).is_private
                     for row in self.nodes.values()),'Unexpected release topology')
        need(all(re.fullmatch(ID,sha) for sha in (self.commit,self.base,self.operator)) and self.commit!=self.base
             and p['windowScope'] in ('us-api-a-b-unchanged-v89','us-api-a-b-worker-unchanged-v89') and p['schemaVersion']==89
             and p['requiresExclusiveDdl'] is False,'Incompatible approved release scope')
        self.pins={row['node']:row for row in json.loads(checked(p['baseline']).read_bytes())['nodes']}
        need(set(self.pins)==set(self.nodes) and all(row['api']['source']==self.base and row['health']=='UP' for row in self.pins.values()),
             'Previous A/B API baseline unknown')
        if self.worker_rollout:
            worker=self.pins['B'].get('worker',{})
            need(re.fullmatch(ID,str(worker.get('source',''))) and re.fullmatch(DIGEST,str(worker.get('jarSha','')))
                 and type(worker.get('pid')) is int and worker['pid']>1
                 and re.fullmatch(r'[a-f0-9]{32}',str(worker.get('invocation',''))),'Previous B worker baseline unknown')
            checked(p['previousWorkerJar'])
            need(worker['jarSha']==p['previousWorkerJar']['sha256'],'Previous B worker JAR digest differs')
        for key in ('jar','previousJar','web','nodeProgram','siteProgram','workbench','alb',
                    'verificationReceipt','policyReadProgram','policyLibrary','verifiedDatabaseBackup'):
            checked(p[key])
        need(self.git('remote','get-url','origin').lower()==p['origin'].lower(),'Unexpected remote repository')
        need(self.git('rev-parse','HEAD')==self.commit,'Artifact source checkout moved')
        self.git('merge-base','--is-ancestor',self.base,self.commit)
        changes=self.git('diff','--name-only',self.base,self.commit).splitlines()
        need(sorted(changes)==sorted(p['reviewedChanges']) and not any('/db/' in name.lower() or name.lower().endswith('.sql') for name in changes),
             'Candidate differs from the approved source scope or changes the schema')
        need(self.verification(),'Release evidence incomplete')
        for path in (Path(__file__).resolve(),Path(mutex.__file__).resolve()):
            recorded=self.git('rev-parse',self.operator+':scripts/'+path.name)
            need(self.git('hash-object','--no-filters',str(path))==recorded,'Tracked release operator differs')
        self.backup()
        self.mutex=mutex
        self.log=self.path.with_name('live-events.jsonl')
        self.art=dict(jarSha=p['jar']['sha256'],siteSha=p['web']['sha256'],indexSha=p['frontendIndexSha'],brandSha=p['staticFiles'])
        need(re.fullmatch(DIGEST,self.art['indexSha'])
             and all(re.fullmatch(r'brand/[A-Za-z0-9_.-]+\.(?:js|css)',name) and re.fullmatch(DIGEST,digest)
                     for name,digest in self.art['brandSha'].items()),'Invalid frontend evidence')
        previous=checked(p['previousJar'])
        need(all(row['api']['jarSha']==p['previousJar']['sha256'] for row in self.pins.values()),'Previous application JAR digest differs')
        def migrations(path,commit):
            import io
            with zipfile.ZipFile(path) as jar:
                need(jar.read('BOOT-INF/classes/release-commit.txt').decode().strip()==commit,'Artifact source differs')
                library,=[n for n in jar.namelist() if n.startswith('BOOT-INF/lib/qf-infrastructure-') and n.endswith('.jar')]
                with zipfile.ZipFile(io.BytesIO(jar.read(library))) as infra:
                    return {name:infra.read(name) for name in infra.namelist() if re.fullmatch(r'db/migration/[^/]+\.sql',name)}
        before=migrations(previous,self.base)
        need(len(before)==89 and before==migrations(checked(p['jar']),self.commit),'Production V89 migrations differ')
        if self.worker_rollout:
            need(before==migrations(checked(p['previousWorkerJar']),self.pins['B']['worker']['source']),
                 'Previous worker V89 migrations differ')
        with tarfile.open(checked(p['web'])) as archive:
            for name,wanted in {'index.html':self.art['indexSha'],**p['staticFiles']}.items():
                need(hashlib.sha256(archive.extractfile(name).read()).hexdigest()==wanted,'Approved frontend asset differs')

    def backup(self):
        snapshot=json.loads(checked(self.plan['verifiedDatabaseBackup']).read_bytes())
        completed=datetime.fromisoformat(snapshot['completedAt'].replace('Z','+00:00'))
        since=datetime.fromisoformat(self.plan['acceptedBackupSince'].replace('Z','+00:00'))
        need(snapshot['stage']=='ISOLATED_RESTORE_PASS' and snapshot['allRowValuesExact'] is True
             and snapshot['productionSocketAccess'] is False and snapshot['isolatedShutdown']=='clean'
             and since<=completed<=datetime.now(timezone.utc)
             and all(re.fullmatch(DIGEST,snapshot[k]) for k in ('manifestSha256','cipherSha256')),
             'Approved isolated database snapshot is incomplete or too old')
        return snapshot

    def verification(self):
        p=self.plan
        acceptance=json.loads(checked(p['verificationReceipt']).read_bytes())
        keys=dict(sourceCommit=self.commit,jarSha256=p['jar']['sha256'],frontendIndexSha256=p['frontendIndexSha'])
        return all(acceptance.get(k)==v for k,v in keys.items()) and all(acceptance.get(k)=='PASS' for k in ('backendTargeted','frontendTargeted','npmBuild','manualLocalAcceptance'))

    def git(self,*args):
        return command(['git',*args],self.repo,45).strip()

    def safe(self):
        with self.refs_lock:
            self.check_refs()

    def check_refs(self):
        need(digest(self.path)==self.sha,'Reviewed plan changed')
        refs={name:commit for commit,name in (line.split() for line in self.git('ls-remote','--refs','origin',MAIN,mutex.LOCK).splitlines())}
        need(refs.get(mutex.LOCK)==self.owner,'Shared production lock ownership changed')
        remote=refs.get(MAIN,'')
        need(re.fullmatch(ID,remote),'Cannot resolve remote main')
        if remote!=getattr(self,'main',None):
            if self.git('rev-parse','origin/main')!=remote:
                self.git('fetch','--no-tags','origin','+'+MAIN+':refs/remotes/origin/main')
            need(self.git('rev-parse','origin/main')==remote,'Main moved during readback')
            for commit in (self.base,self.commit,self.operator):
                self.git('merge-base','--is-ancestor',commit,remote)
            self.main=remote

    def note(self,event,detail):
        with self.log.open('a') as output:
            output.write(json.dumps(dict(event=event,commit=self.commit,operatorCommit=self.operator,owner=self.owner,details=detail,
                                         utc=datetime.now(timezone.utc).isoformat(),elapsedSeconds=round(time.monotonic()-self.started,3)),sort_keys=True)+'\n')
            output.flush();os.fsync(output.fileno())
        print(event,flush=True)

    def wb(self,node,action,*args,seconds=120):
        tool=checked(self.plan['workbench'])
        host=self.nodes[node]['instance']
        raw=command([str(tool),action,'-r','us-east-1','-i',host,'-o','json','--profile',self.plan['profile'],*args],seconds=seconds+12)
        return json.loads(raw) if raw.strip() else {}

    def run_node(self,node,source,seconds):
        compressed=base64.b64encode(zlib.compress(source.encode(),9)).decode()
        launch='import base64,zlib\nexec(compile(zlib.decompress(base64.b64decode('+repr(compressed)+')),"release-node.py","exec"))'
        result=self.wb(node,'exec','--timeout',str(seconds),'-c',"python3 -B - <<'QF_GOOGLE_LINK'\n"+launch+"\nQF_GOOGLE_LINK\n",seconds=seconds)
        if result.get('exit_code')!=0:
            safe='; '.join(line for line in (result.get('stdout','')+'\n'+result.get('stderr','')).splitlines()
                           if re.fullmatch(r'(?:RuntimeError|ValueError|AssertionError): [ A-Za-z0-9._-]{1,160}',line))
            raise RuntimeError(node+' operation failed'+(' '+safe if safe else ''))
        return json_output(result['stdout'])

    def node(self,node,action):
        self.safe()
        params=dict(NODE=node,NODE_ADDRESS=self.nodes[node]['privateIp'],CANDIDATE=self.commit,OWNER=self.owner or '0'*40,
                    ACTION=action,ART=self.art,PIN=self.pins[node],WORKER_ROLLOUT=self.worker_rollout,
                    CAPACITY=self.plan.get('lyricsCapacity',{}),BYTEPLUS_CIPHER=self.plan.get('encryptedBytePlus',{}).get(node,''),
                    PRIMARY_WATERMARK=getattr(self,'primary_watermark',''),
                    PRIMARY_DRAIN=getattr(self,'primary_drain',{}),INTAKE_CLOSED_AT=getattr(self,'intake_closed_at',0))
        source='\n'.join(k+'='+repr(v) for k,v in params.items())+'\n'
        source+='import re\n'+checked(self.plan['siteProgram']).read_text()+'\n'+checked(self.plan['nodeProgram']).read_text()
        try:
            receipt=self.run_node(node,source,600 if action in ('prepare_worker','drain_watermark','drain_worker','worker','rollback_worker')
                                  else 250 if action in ('api','rollback','prepare') else 110)
        except (RuntimeError,subprocess.TimeoutExpired) as failure:
            raw=str(failure)
            unconfirmed=isinstance(failure,subprocess.TimeoutExpired) or raw.startswith(('No signed-transport receipt','Command failed: workbench')) or raw.endswith(' operation failed')
            if not unconfirmed or action in ('pre','init'):raise
            location='/data/qf-release-staging/'+self.commit+'/google-link-'+self.owner+'/result-'+action+'.json'
            followup='import pathlib\np=pathlib.Path('+repr(location)+')\nif p.is_file(): print(p.read_text())'
            try:
                receipt=self.run_node(node,followup,15)
            except (RuntimeError,subprocess.TimeoutExpired):
                raise UncertainOperation(node+' '+action+' transport outcome unconfirmed; preserve the lock') from failure
        need(all(receipt[k]==v for k,v in dict(node=node,phase=action,commit=self.commit,owner=params['OWNER']).items()),
             'Wrong remote authorization receipt')
        return receipt

    def position(self):
        if self.owner is not None:self.safe()
        status=command([sys.executable,'-B',str(checked(self.plan['alb'])),'status'],seconds=60)
        state=re.search(r'^members (.+?) unhealthy (.+?) unused-at-zero ',status,re.M)
        need(state,'Missing ALB authoritative readback')
        members,faulted=map(ast.literal_eval,state.groups())
        need(set(members)==set(self.nodes) and all(status=='Available' for weight,status in members.values())
             and any(value[0]==100 for value in members.values())
             and not any(members[node][0] for node in faulted),'No positively healthy full-weight peer')
        return tuple(members[n][0] for n in self.nodes)

    def route(self,action,node,target):
        self.safe()
        alb=checked(self.plan['alb'])
        command([sys.executable,'-B',str(alb),'dry-'+action,node],seconds=175)
        try:
            command([sys.executable,'-B',str(alb),action,node],seconds=175)
        except (RuntimeError,subprocess.TimeoutExpired) as error:
            try:
                actual=self.position()
            except (RuntimeError,subprocess.TimeoutExpired):
                raise UncertainOperation('ALB operation and readback unconfirmed; preserve the lock') from error
            if actual!=target:
                raise UncertainOperation('ALB mutation did not confirm the expected weights; preserve the lock') from error
        try:
            actual=self.position()
        except (RuntimeError,subprocess.TimeoutExpired) as error:
            raise UncertainOperation('ALB readback failed after mutation; preserve the lock') from error
        if actual!=target:
            raise UncertainOperation('ALB weights not confirmed; preserve the lock')
        self.note('ALB '+action+' '+node,list(target))

    def policy(self):
        lib=checked(self.plan['policyLibrary']).read_text().rsplit('if __name__ ==',1)[0]
        script=checked(self.plan['policyReadProgram']).read_text()
        values={n:self.run_node(n,"import os\nos.environ['QF_NODE']="+repr(n)+'\n'+lib+'\n'+script,45) for n in self.nodes}
        for row in values.values():
            self.validate_policy(row)
        need(values['A']['runtimeRollout']==values['B']['runtimeRollout'],'Read-only Redis policy differs across production nodes')
        return values

    def validate_policy(self,row):
        policy=row['runtimeRollout']
        expected=self.plan['registrationPolicy']
        need(all(policy[k]==expected[k] for k in ('percent','state','revision','allowlistCount'))
             and row['approvedGmailInEffectiveRolloutAllowlist'] is True,'Approved registration policy changed')

    def transfer_ready(self,node,stage,name,wanted,prior=None):
        params=dict(STAGE=stage,NAME=name,DIGEST=wanted,PRIOR=prior)
        script="""import hashlib,json,os,stat
from pathlib import Path

def exact(path):
    info=path.lstat()
    assert info.st_uid==0 and stat.S_ISREG(info.st_mode) and path.resolve()==path
    value=hashlib.sha256()
    with path.open('rb') as body:
        for block in iter(lambda:body.read(1024*1024),b''):
            value.update(block)
    return value.hexdigest()==DIGEST

stage=Path(STAGE)
assert stage.is_dir() and stage.resolve()==stage and not (stage.stat().st_mode & 0o077)
target=stage/NAME
if not target.exists() and PRIOR:
    before=stage.parent/('google-link-'+PRIOR)/NAME
    if before.exists() and exact(before):
        os.link(str(before),str(target))
if target.exists():
    assert exact(target)
print(json.dumps({'verified':target.exists()}))
"""
        return self.run_node(node,'\n'.join(k+'='+repr(v) for k,v in params.items())+'\n'+script,30)['verified']

    def upload(self,node,stage):
        self.safe()
        for plan_key,name in (('jar','app.jar'),('web','site.tar.gz')):
            pin=self.plan[plan_key]
            path=checked(pin)
            if self.transfer_ready(node,stage,name,pin['sha256'],self.transfer_owner):
                self.note('retained artifact '+node,dict(name=name,sha256=pin['sha256']))
                continue
            self.safe()
            tool=checked(self.plan['workbench'])
            args=[str(tool),'upload','-r','us-east-1','-i',self.nodes[node]['instance'],'-o','json',
                  '--profile',self.plan['profile'],str(path),stage+'/'+name]
            transfer_error=None
            try:
                command(args,seconds=370)
            except (RuntimeError,subprocess.TimeoutExpired) as problem:
                transfer_error=problem
            try:
                confirmed=self.transfer_ready(node,stage,name,pin['sha256'])
            except (RuntimeError,subprocess.TimeoutExpired) as problem:
                raise UncertainOperation(node+' '+name+' could not be reconciled; preserve the lock') from problem
            if not confirmed:
                raise UncertainOperation(node+' '+name+' has no verified remote digest; preserve the lock') from transfer_error
            self.note('verified artifact '+node,dict(name=name,sha256=pin['sha256']))

    def public(self):
        self.safe()
        client=build_opener(ProxyHandler({}))
        site='https://cheerfulmusic.com'
        routes={'/account':200,'/api/public/auth/google/status':200,'/api/public/auth/logto/status':200,'/api/app/credits':401}
        routes.update({f'/{name}':200 for name in self.art['brandSha']})
        status={}
        etag=''
        with tarfile.open(checked(self.plan['web'])) as bundle:
            markup=bundle.extractfile('index.html').read().decode()
            match=re.search(r'<script[^>]+type="module"[^>]+src="(/assets/[^"]+)"',markup)
            need(match,'Approved frontend has no modern JS entry')
            pinned_asset=match[1]
        for suffix,target in {**routes,pinned_asset:200}.items():
            try:
                with client.open(Request(site+suffix,headers={'Cache-Control':'no-cache'}),timeout=14) as reply:
                    status[suffix]=reply.status
                    if suffix=='/account':
                        need(pinned_asset in reply.read().decode(),'Public frontend entry is still old')
                    elif suffix==pinned_asset:
                        etag=hashlib.sha256(reply.read()).hexdigest()
                    elif suffix[1:] in self.art['brandSha']:
                        need(hashlib.sha256(reply.read()).hexdigest()==self.art['brandSha'][suffix[1:]],'Public static asset differs')
            except HTTPError as exc:
                status[suffix]=exc.code
            need(status[suffix]==target or suffix=='/api/app/credits' and status[suffix]==403,'Public read-only verification failed')
        with tarfile.open(checked(self.plan['web'])) as bundle:
            need(etag==hashlib.sha256(bundle.extractfile(pinned_asset[1:]).read()).hexdigest(),'Public modern JS differs from release artifact')
        self.note('public-login-read-only',status)

    def preview(self):
        self.safe()
        need(self.position()==(100,100),'Current ALB weights differ')
        result={n:self.node(n,'pre') for n in self.nodes}
        snapshot=self.policy()
        return {n:dict(source=result[n]['api']['source'],schemaVersion=result[n]['schemaVersion'],
                       googleExplicitlyAdmitted=snapshot[n]['approvedGmailInEffectiveRolloutAllowlist']) for n in self.nodes}

    def recover(self,attempted):
        for n in reversed(attempted):
            peer='B' if n=='A' else 'A'
            index=('A','B').index(n);pos=self.position()
            if pos[1-index]!=100:
                need(pos[index]==100,'Rollback needs a healthy full-weight peer')
                self.node(peer,'pre')
                self.route('restore',peer,(100,100))
                pos=(100,100)
            if pos[index] not in (0,100):
                self.route('restore',n,(100,100));pos=(100,100)
            if pos[index]!=0:
                self.route('drain',n,(0,100) if n=='A' else (100,0))
            self.note('application rollback '+n,self.node(n,'rollback'))
            self.route('restore',n,(100,100))
        for index,node in enumerate(self.nodes):
            if self.position()[index]!=100:
                self.node(node,'pre')
                self.route('restore',node,(100,100))
        need(self.position()==(100,100),'Rollback did not recover the full healthy ALB baseline')
        self.note('rollback-and-health-confirmed',[100,100])

    def drain_watermark(self):
        receipt=self.node('A','drain_watermark')
        value=receipt.get('primaryGtid','')
        need(isinstance(value,str) and re.fullmatch(r'[0-9a-fA-F:,-]{36,16000}',value),
             'Primary drain watermark unavailable')
        self.primary_watermark=value
        self.primary_drain=receipt
        return receipt

    def publish(self):
        self.preview()
        with self.mutex.window(self.repo,self.commit,'same-schema-us-ab-v89') as token:
            self.owner=token
            self.note('lock acquired',{})
            attempted=[]
            held=[]
            self.worker_attempted=False
            try:
                self.safe()
                need(self.position()==(100,100),'ALB changed while acquiring lock')
                self.note('verified isolated V89 backup reused',self.backup())
                for node in self.nodes:
                    initialized=self.node(node,'init')
                    self.upload(node,initialized['stage'])
                    self.note('runtime snapshot '+node,self.node(node,'prepare'))
                self.policy()
                if self.worker_rollout:
                    self.note('worker snapshot',self.node('B','prepare_worker'))
                    for node in self.nodes:
                        # Record before mutation, including failures after a committed hold.
                        held.append(node)
                        self.note('hold paid intake '+node,self.node(node,'hold_intake'))
                    self.intake_closed_at=time.time()
                    self.note('primary drain watermark',self.drain_watermark())
                    self.note('worker drained',self.node('B','drain_worker'))
                    self.worker_attempted=True
                    self.note('worker candidate',self.node('B','worker'))
                    self.note('worker candidate verified',self.node('B','prove_worker'))
                self.route('drain','A',(0,100))
                attempted.append('A')
                self.note('API A',self.node('A','api'))
                self.note('frontend A',self.node('A','site'))
                self.route('warm','A',(1,100))
                self.route('swap','A',(100,0))
                attempted.append('B')
                self.note('API B',self.node('B','api'))
                self.note('frontend B',self.node('B','site'))
                self.route('restore','B',(100,100))
                self.note('physical A/B candidate',{node:self.node(node,'prove') for node in self.nodes})
                self.policy()
                self.public()
                if self.worker_rollout:
                    self.note('worker final proof',self.node('B','prove_worker'))
                    for node in held:
                        self.note('resume paid intake '+node,self.node(node,'resume_intake'))
                    held=[]
                self.note('candidate-live',list(self.position()))
            except Exception as problem:
                self.note('release interrupted',dict(kind=type(problem).__name__,safeSummary=str(problem)[:180]))
                # If a remote call timed out, the lock remains until the remote job is reconciled.
                if isinstance(problem,(subprocess.TimeoutExpired,UncertainOperation)):
                    raise
                # If resume partially succeeded, restore the hold before any rollback.
                if self.worker_rollout and self.worker_attempted:
                    for node in self.nodes:
                        if node not in held:held.append(node)
                        self.node(node,'hold_intake')
                    self.intake_closed_at=time.time()
                if self.worker_rollout and self.worker_attempted:
                    self.note('rollback drain watermark',self.drain_watermark())
                    self.note('worker rollback drain',self.node('B','drain_worker'))
                    self.note('worker rollback',self.node('B','rollback_worker'))
                    self.note('worker baseline verified',self.node('B','prove_worker'))
                # API baseline checks also inspect the worker; restore it first.
                self.recover(attempted)
                for node in held:
                    self.note('resume baseline intake '+node,self.node(node,'resume_intake'))
                self.note('release reverted',type(problem).__name__)
                return False
        self.owner=None
        self.safe()
        return True

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    commands=parser.add_subparsers(dest='op',required=True)
    for mode in ('preflight','publish'):
        run=commands.add_parser(mode)
        run.add_argument('--plan',required=True,type=Path);run.add_argument('--plan-sha256',required=True)
    args=parser.parse_args()
    release=Release(args.plan,args.plan_sha256)
    if args.op=='preflight':
        print(json.dumps(release.preview(),sort_keys=True))
    else:
        raise SystemExit(0 if release.publish() else 2)

if __name__=='__main__':
    main()
