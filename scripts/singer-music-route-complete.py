"""Complete an owned routing window after the new worker and A drain are confirmed."""
import argparse,importlib.util,json
from pathlib import Path
s=importlib.util.spec_from_file_location('music_route_release',Path(__file__).with_name('singer-music-route-release.py'))
module=importlib.util.module_from_spec(s);s.loader.exec_module(module)

def complete(release,owner):
    release.prepared_binding(owner);release.owner=owner;release.safe()
    module.need(release.git('hash-object','--no-filters',str(Path(__file__).resolve()))==release.git('rev-parse',release.operator+':scripts/'+Path(__file__).name),'Tracked completion operator differs')
    module.need(release.position()==(0,100),'Completion requires confirmed A drain and healthy B')
    for node in release.nodes:
        observed=release.node(node,'pre')
        module.need(observed.get('intakeHeld') is True,'Completion requires held intake on both nodes')
        module.need(all(observed['api'][k]==release.pins[node]['api'][k] for k in ('pid','invocation','source','jar','jarSha')),'Completion requires unchanged baseline APIs')
    proof=release.node('B','prove_worker')
    module.need(proof.get('expected')=='candidate' and proof.get('routingProfileActive') is True
                and proof.get('worker',{}).get('source')==release.commit
                and proof.get('worker',{}).get('jarSha')==release.art['jarSha'],'Completion requires the verified candidate worker')
    release.note('reconciled worker proof',proof)
    attempted=[]
    try:
        attempted.append('A')
        release.note('API A',release.node('A','api'));release.note('site A',release.node('A','site'))
        release.route('warm','A',(1,100));release.route('swap','A',(100,0))
        attempted.append('B')
        release.note('API B',release.node('B','api'));release.note('site B',release.node('B','site'))
        release.route('restore','B',(100,100))
        release.note('candidate A/B proofs',{n:release.node(n,'prove') for n in release.nodes})
        release.public();release.note('worker final proof',release.node('B','prove_worker'))
        for node in release.nodes:release.note('resume paid intake '+node,release.node(node,'resume_intake'))
        for node in release.nodes:release.note('candidate readiness '+node,release.node(node,'pre'))
        module.need(release.position()==(100,100),'ALB changed before completion')
        release.note('music-routing-live',{})
    except Exception as error:
        release.note('completion interrupted',{'kind':type(error).__name__})
        if isinstance(error,(module.transport.subprocess.TimeoutExpired,module.transport.UncertainOperation)):raise
        for node in release.nodes:release.node(node,'hold_intake')
        release.intake_closed_at=module.time.time()
        release.drain_watermark();release.node('B','drain_worker');release.node('B','rollback_worker');release.node('B','prove_worker')
        release.recover(attempted)
        for node in release.nodes:release.node(node,'resume_intake');release.node(node,'pre')
        module.need(release.position()==(100,100),'Rollback baseline not confirmed')
        release.mutex.release(release.repo,owner)
        return False
    release.mutex.release(release.repo,owner);release.owner=None;release.safe()
    return True

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--plan',required=True,type=Path);parser.add_argument('--plan-sha256',required=True);parser.add_argument('--owner',required=True)
    args=parser.parse_args();release=module.Release(args.plan,args.plan_sha256);release.attach_cloud_transport()
    raise SystemExit(0 if complete(release,args.owner) else 2)
if __name__=='__main__':main()
