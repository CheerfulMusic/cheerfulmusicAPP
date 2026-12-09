"""Digest-bound same-schema music routing rollout for both APIs and the B worker."""
from contextlib import contextmanager
import argparse
import importlib.util
import io
import json
from pathlib import Path
import re
from threading import Lock
import time
import zipfile
import release_gate as gate

spec=importlib.util.spec_from_file_location('music_route_transport',Path(__file__).with_name('singer-rolling-v89.py'))
transport=importlib.util.module_from_spec(spec)
spec.loader.exec_module(transport)
need=transport.need
checked=transport.checked
BASE='cb908074c931eb5b9587fc55302831b4033a2c28'
API=BASE
CHANGES={
 'Qingfeng_AI_Music/deploy/kie-three-ace-fallback.properties.example',
 'Qingfeng_AI_Music/qf-business/src/main/java/com/qingfeng/music/generation/application/ExecutionRepository.java',
 'Qingfeng_AI_Music/qf-business/src/main/java/com/qingfeng/music/generation/application/GenerationWorker.java',
 'Qingfeng_AI_Music/qf-business/src/main/java/com/qingfeng/music/generation/application/MusicAccounts.java',
 'Qingfeng_AI_Music/qf-infrastructure/src/main/java/com/qingfeng/music/infrastructure/persistence/generation/ExecutionMapper.java',
 'Qingfeng_AI_Music/qf-infrastructure/src/main/java/com/qingfeng/music/infrastructure/persistence/generation/MyBatisExecutionRepository.java',
 'Qingfeng_AI_Music/qf-server/src/test/java/com/qingfeng/music/server/GenerationFirstDispatchMySqlTest.java',
 'Qingfeng_AI_Music/qf-server/src/test/java/com/qingfeng/music/server/GenerationFirstDispatchTest.java',
 'Qingfeng_AI_Music/qf-server/src/test/java/com/qingfeng/music/server/config/MusicFailoverProfileIntegrationTest.java',
}

def migrations(path,commit):
    with zipfile.ZipFile(path) as jar:
        need(jar.read('BOOT-INF/classes/release-commit.txt').decode().strip()==commit,'Worker artifact source differs')
        library,=[n for n in jar.namelist() if n.startswith('BOOT-INF/lib/qf-infrastructure-') and n.endswith('.jar')]
        with zipfile.ZipFile(io.BytesIO(jar.read(library))) as infra:
            return {n:gate.normalized_migration_sha(infra.read(n)) for n in infra.namelist() if re.fullmatch(r'db/migration/[^/]+\.sql',n)}

class Release(transport.Release):
    def __init__(self,path,sha):
        need(transport.digest(path)==sha,'Use the exact reviewed release plan SHA-256')
        self.path=path;self.sha=sha;self.plan=json.loads(path.read_bytes());p=self.plan
        self.repo=Path(p['repo']).resolve(strict=True);self.owner=None
        self.base=p['productionCommit'];self.commit=p['commit'];self.operator=p['operatorCommit'];self.nodes=p['nodes']
        self.worker_rollout=True;self.worker_attempted=False;self.started=time.monotonic();self.refs_lock=Lock()
        self.transfer_owner=None;self.mutex=transport.mutex;self.log=path.with_name('live-events.jsonl')
        need(p['windowScope']=='us-music-route-api-a-b-worker-no-schema' and p['schemaVersion']==91
             and p['requiresExclusiveDdl'] is False and self.base==BASE and re.fullmatch(transport.ID,self.commit) and self.commit!=BASE,'Unapproved music routing scope')
        need(list(self.nodes)==['A','B'] and len({n['instance'] for n in self.nodes.values()})==2,'Unexpected node topology')
        need(all(re.fullmatch(r'i-[a-z0-9]+',n['instance']) and transport.ipaddress.ip_address(n['privateIp']).is_private
                 for n in self.nodes.values()),'Invalid node identity')
        need(re.fullmatch(transport.ID,self.operator),'Invalid operator commit')
        self.pins={n['node']:n for n in json.loads(checked(p['baseline']).read_bytes())['nodes']}
        need(set(self.pins)=={'A','B'} and all(n['api']['source']==API and n['health']=='UP'
             and re.fullmatch(transport.DIGEST,n['api']['jarSha']) for n in self.pins.values()),'API baseline unknown')
        worker=self.pins['B']['worker']
        need(worker['source']==BASE and re.fullmatch(transport.DIGEST,worker['jarSha'])
             and type(worker['pid']) is int and worker['pid']>1 and re.fullmatch(r'[a-f0-9]{32}',worker['invocation']),
             'Worker baseline unknown')
        for key in ('jar','previousJar','previousWorkerJar','web','nodeProgram','siteProgram','workbench','alb','verificationReceipt'):
            checked(p[key])
        need(worker['jarSha']==p['previousWorkerJar']['sha256'],'Worker rollback artifact differs')
        need(self.git('remote','get-url','origin').lower()==p['origin'].lower(),'Unexpected remote repository')
        need(self.git('rev-parse','HEAD')==self.commit,'Candidate checkout moved')
        self.git('merge-base','--is-ancestor',BASE,self.commit)
        changed=set(self.git('diff','--name-only',BASE,self.commit).splitlines())
        need(bool(changed) and changed<=CHANGES and sorted(changed)==sorted(p['reviewedChanges']),'Candidate scope differs')
        need(self.verification(),'Release evidence incomplete')
        for source in (Path(__file__).resolve(),Path(transport.__file__).resolve(),Path(transport.mutex.__file__).resolve(),Path(gate.__file__).resolve()):
            need(self.git('hash-object','--no-filters',str(source))==self.git('rev-parse',self.operator+':scripts/'+source.name),
                 'Tracked operator differs')
        before=migrations(checked(p['previousWorkerJar']),BASE)
        need(len(before)==91 and before==migrations(checked(p['jar']),self.commit),'Worker migration resources changed')
        need(all(n['api']['jarSha']==p['previousJar']['sha256'] for n in self.pins.values()),'API rollback artifact differs')
        need(before==migrations(checked(p['previousJar']),BASE),'API migration resources differ')
        self.art=dict(jarSha=p['jar']['sha256'],siteSha=p['web']['sha256'],indexSha=p['frontendIndexSha'],brandSha=p['staticFiles'])

    def attach_cloud_transport(self):
        if self.plan.get('nodeTransport')!='cloud-assistant':return
        source=checked(self.plan['cloudNodeTransport'])
        need(source.name=='singer-cloud-node.py','Unexpected Cloud Assistant helper')
        need(self.git('hash-object','--no-filters',str(source))==self.git('rev-parse',self.operator+':scripts/'+source.name),
             'Tracked cloud transport differs')
        spec=importlib.util.spec_from_file_location('music_route_cloud_node',source)
        module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
        self.cloud_transport=module.CloudNodeTransport(self,uncertain_type=transport.UncertainOperation)
        self.run_node=self.cloud_transport.run_node

    def prepared_binding(self,owner):
        binding=self.plan.get('resumePrepared',{})
        need(re.fullmatch(transport.ID,owner or '') and binding.get('owner')==owner,'Prepared window owner differs')
        old_path=checked(binding['plan'])
        need(old_path.resolve()!=self.path.resolve(),'Original prepared plan must remain immutable')
        old=json.loads(old_path.read_bytes())
        allowed={'operatorCommit','nodeTransport','cloudNodeTransport','resumePrepared'}
        need({k:v for k,v in self.plan.items() if k not in allowed}=={k:v for k,v in old.items() if k not in allowed},
             'Prepared candidate, baseline or packet changed')
        need(self.plan.get('nodeTransport')=='cloud-assistant','Prepared recovery requires verified cloud transport')
        return old

    def check_prepared(self):
        need(self.position()==(100,100),'Prepared baseline ALB differs')
        for node in self.nodes:
            observed=self.node(node,'pre')
            for role in ('api','worker') if node=='B' else ('api',):
                need(all(observed[role][k]==self.pins[node][role][k] for k in ('pid','invocation','source','jar','jarSha')),
                     node+' prepared baseline process changed')
            params=dict(NODE=node,OWNER=self.owner,CANDIDATE=self.commit,ART=self.art,PIN=self.pins[node])
            source='\n'.join(k+'='+repr(v) for k,v in params.items())+'\n'+PREPARED_PROOF
            result=self.run_node(node,source,60)
            need(all(result.get(k)==v for k,v in dict(node=node,owner=self.owner,commit=self.commit,
                 phase='resume-prepared-proof',prepared=True).items()),'Prepared artifacts not independently confirmed')

    @contextmanager
    def prepared_window(self,owner):
        self.owner=owner;self.safe()
        try:yield owner
        except BaseException:raise
        else:self.mutex.release(self.repo,owner)

    def preview(self):
        self.safe()
        need(self.position()==(100,100),'ALB baseline differs')
        return {node:self.node(node,'pre') for node in self.nodes}

    def publish(self,prepared_owner=None):
        if prepared_owner is None:self.preview()
        else:
            self.prepared_binding(prepared_owner)
            self.owner=prepared_owner;self.safe();self.check_prepared()
        window=self.mutex.window(self.repo,self.commit,'music-routing-api-ab-worker-v91') if prepared_owner is None else self.prepared_window(prepared_owner)
        with window as token:
            self.owner=token;held=[];attempted=[];self.worker_attempted=False
            try:
                self.safe();need(self.position()==(100,100),'ALB changed while acquiring lock')
                if prepared_owner is None:
                    for node in self.nodes:
                        initialized=self.node(node,'init')
                        self.upload(node,initialized['stage'])
                        self.note('runtime snapshot '+node,self.node(node,'prepare'))
                    self.note('worker backup',self.node('B','prepare_worker'))
                for node in self.nodes:
                    held.append(node);self.note('hold paid intake '+node,self.node(node,'hold_intake'))
                self.intake_closed_at=time.time()
                self.note('primary drain',self.drain_watermark())
                self.note('worker drained',self.node('B','drain_worker'))
                self.worker_attempted=True
                self.note('worker candidate',self.node('B','worker'))
                self.note('worker proof',self.node('B','prove_worker'))
                self.route('drain','A',(0,100));attempted.append('A')
                self.note('API A',self.node('A','api'));self.note('site A',self.node('A','site'))
                self.route('warm','A',(1,100));self.route('swap','A',(100,0))
                attempted.append('B')
                self.note('API B',self.node('B','api'));self.note('site B',self.node('B','site'))
                self.route('restore','B',(100,100))
                self.note('candidate A/B proofs',{n:self.node(n,'prove') for n in self.nodes})
                self.public();self.note('worker final proof',self.node('B','prove_worker'))
                for node in held:self.note('resume paid intake '+node,self.node(node,'resume_intake'))
                held=[]
                for node in self.nodes:self.note('candidate readiness '+node,self.node(node,'pre'))
                need(self.position()==(100,100),'ALB changed during music routing release')
                self.note('music-routing-live',{})
            except Exception as error:
                self.note('release interrupted',{'kind':type(error).__name__})
                if isinstance(error,(transport.subprocess.TimeoutExpired,transport.UncertainOperation)):raise
                if self.worker_attempted:
                    for node in self.nodes:
                        if node not in held:held.append(node)
                        self.node(node,'hold_intake')
                    self.intake_closed_at=time.time()
                    self.note('rollback primary drain',self.drain_watermark())
                    self.node('B','drain_worker');self.node('B','rollback_worker');self.node('B','prove_worker')
                self.recover(attempted)
                for node in held:self.node(node,'resume_intake')
                for node in self.nodes:self.node(node,'pre')
                need(self.position()==(100,100),'ALB baseline not restored')
                return False
        self.owner=None;self.safe();return True

PREPARED_PROOF = r"""
from pathlib import Path
import hashlib,json,stat
stage=Path('/data/qf-release-staging')/CANDIDATE/('google-link-'+OWNER)
def checked_file(path):
    path=Path(path); info=path.lstat()
    assert info.st_uid==0 and stat.S_ISREG(info.st_mode) and path.resolve()==path,'Unsafe prepared artifact'
    return path
def sha(path):
    h=hashlib.sha256()
    with checked_file(path).open('rb') as stream:
        for chunk in iter(lambda:stream.read(1048576),b''):h.update(chunk)
    return h.hexdigest()
def doc(path):return json.loads(checked_file(path).read_bytes())
def receipt(action):
    result=doc(stage/('result-'+action+'.json'))
    assert all(result.get(k)==v for k,v in dict(node=NODE,owner=OWNER,commit=CANDIDATE,phase=action).items()),'Prepared receipt identity changed'
    assert result.get('candidateJarSha')==ART['jarSha'],'Prepared candidate differs'
    return result
def state(name,override):
    value=doc(stage/name)
    assert not Path(value['drop']).exists(),'Prepared override already installed'
    assert sha(stage/override)==value.get('candidateDropSha',value.get('dropSha')),'Prepared override changed'
    for path,wanted in value['baselineFiles'].items():
        assert sha(path)==wanted,'Live prepared input changed'
        assert sha(stage/'backup/configuration'/Path(path).relative_to('/'))==wanted,'Prepared backup changed'
    return value
assert stage.is_dir() and stage.resolve()==stage and stage.stat().st_uid==0 and not(stage.stat().st_mode&0o077),'Unsafe prepared stage'
api=receipt('prepare')
assert api.get('prepared') is True and api.get('previousJarSha')==PIN['api']['jarSha'],'API preparation differs'
prepared=state('prepared.json','candidate-api.conf')
website=Path('/var/www')/('qf-singer-us-site-'+CANDIDATE[:12]+'-google-link')
assert api.get('servedIndexSha')==prepared['servedIndexSha']==sha(website/'served/index.html'),'Prepared served index changed'
assert sha(website/'site/index.html')==ART['indexSha'],'Prepared source index changed'
assert sha(stage/'app.jar')==ART['jarSha'] and sha(stage/'site.tar.gz')==ART['siteSha'],'Prepared artifacts changed'
application=Path('/data/qf-singer-formal-app-v1')/('US-google-link-'+CANDIDATE[:12])/'app.jar'
assert sha(application)==ART['jarSha'],'Installed prepared candidate changed'
assert sha(stage/'backup/app.jar')==PIN['api']['jarSha'],'API rollback artifact changed'
if NODE=='B':
    worker=receipt('prepare_worker')
    assert worker.get('workerPrepared') is True and worker.get('previousJarSha')==PIN['worker']['jarSha'],'Worker preparation differs'
    state('worker-prepared.json','candidate-worker.conf')
    marker=stage/'worker-state.json'
    if marker.exists():assert doc(marker)['expected']=='baseline','Worker no longer in prepared baseline'
    assert sha(stage/'backup/worker-app.jar')==PIN['worker']['jarSha'],'Worker rollback artifact changed'
print(json.dumps(dict(node=NODE,owner=OWNER,commit=CANDIDATE,phase='resume-prepared-proof',prepared=True)))
"""

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('operation',choices=('preflight','publish','resume-prepared'))
    parser.add_argument('--plan',required=True,type=Path);parser.add_argument('--plan-sha256',required=True)
    parser.add_argument('--owner')
    args=parser.parse_args();release=Release(args.plan,args.plan_sha256)
    need((args.operation=='resume-prepared')==bool(args.owner),'Use --owner only for resume-prepared')
    release.attach_cloud_transport()
    if args.operation=='preflight':print(json.dumps(release.preview(),sort_keys=True))
    else:raise SystemExit(0 if release.publish(args.owner) else 2)

if __name__=='__main__':main()
