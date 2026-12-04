#!/usr/bin/env python3
"""Read-only independent scorer for qf-summit-b-load-output-contract-v1."""
import argparse,csv,datetime as dt,json,sys
from pathlib import Path
UTC=dt.timezone.utc

def time(s):
    if not s: return None
    x=dt.datetime.fromisoformat(s.replace('Z','+00:00'))
    if x.tzinfo is None or x.utcoffset() is None: raise ValueError('timestamp must include an explicit timezone')
    return x.astimezone(UTC)
def rows(p):
    with Path(p).open(encoding='utf-8-sig',newline='') as f:return list(csv.DictReader(f))
def score(w,o,p,r):
    start=time(w['startUtc']); duration=int(w['windowSeconds']); wins=w['windows']; endobs=time(w['observationEnd'])
    if len(wins)!=3 or duration!=300 or w.get('preheatExcluded') is not True: raise ValueError('fixed-three-window contract mismatch')
    bounds=[]
    for i,x in enumerate(wins):
        a,b=time(x['start']),time(x['end'])
        if a!=start+dt.timedelta(seconds=300*i) or b!=a+dt.timedelta(seconds=300): raise ValueError('windows not fixed contiguous 300s')
        bounds.append((a,b))
    if endobs < bounds[-1][1]+dt.timedelta(seconds=480): raise ValueError('tail shorter than 480s')
    order_by={}
    for x in o:
        k=x.get('request_id','')
        if not k or k in order_by: raise ValueError('missing/duplicate planned request_id')
        order_by[k]=x
    plays_by={}
    duplicates=[]
    for x in p:
        k=x.get('request_id','')
        if not k or k in plays_by: duplicates.append(k); continue
        plays_by[k]=x
    if duplicates: raise ValueError('duplicate first-play rows')
    indices = [int(x["index"]) for x in r]
    if len(indices) != len(set(indices)) or any(index < 0 for index in indices):
        raise ValueError("missing or duplicate read observations")
    result=[]
    for i,(a,b) in enumerate(bounds):
        selected=[]
        for req,play in plays_by.items():
            order=order_by.get(req)
            if order is None: raise ValueError('play without planned request')
            if play.get('cohort')!=order.get('cohort') or play.get('creator_id')!=order.get('creator_id'):
                raise ValueError('play creator/cohort does not match planned order')
            if order.get('cohort')!='formal': continue
            t=time(play.get('played_at',''))
            if t and t>endobs: raise ValueError('play occurs after observationEnd')
            if t and a<=t<b and float(play.get('media_time') or 0)>=0.025 and int(play.get('http_status') or 0)==206 and play.get('sha256') and int(play.get('bytes_received') or 0)>0:
                selected.append((req,order.get('creator_id',''),play))
        reqs=[x[0] for x in selected]; creators=[x[1] for x in selected]
        if len(set(reqs))!=len(reqs) or len(set(creators))!=len(creators): raise ValueError('duplicate formal request/creator within window')
        eligible=selected
        scheduled_rows=[x for x in r if x.get('window')==str(i)]
        read_rows=[x for x in r if (time(x.get('started_at','')) is not None and a<=time(x['started_at'])<b)]
        started=read_rows
        successes=[x for x in started if x.get('error','')=='' and 200<=int(x.get('status') or 0)<300]
        dropped=[x for x in scheduled_rows if x.get('error')=='CLIENT_BACKLOG_DROPPED']
        unknown=[x for x in scheduled_rows if not x.get('started_at') and x.get('error')!='CLIENT_BACKLOG_DROPPED']
        result.append({'window':i,'startUtc':a.isoformat(),'endUtc':b.isoformat(),'formalUniqueFirstPlays':len(eligible),'formalCandidatesInWindow':len(selected),'clockThresholdPass':len(eligible)>=1000,'distinctCreators':len(set(x[1] for x in eligible)),'readsScheduledByOriginalWindow':len(scheduled_rows),'readsActuallyStartedInWindow':len(started),'reads2xxActuallyStartedInWindow':len(successes),'actualSuccessfulReadsPerSecond':round(len(successes)/300,3),'strict500ReadsPass':len(successes)>=150000,'readErrorsOrNon2xx':len(started)-len(successes),'clientBacklogDroppedByScheduledWindow':len(dropped),'notDispatchedOrUnknownByScheduledWindow':len(unknown)})
    preheat=sum(1 for x in o if x.get('cohort')=='preheat'); formal=sum(1 for x in o if x.get('cohort')=='formal')
    missing=[x.get('request_id') for x in o if x.get('cohort')=='formal' and (not x.get('played_at') or x.get('state')!='PLAYED')]
    late=[]
    for x in o:
        if x.get('cohort')!='formal' or not x.get('played_at'): continue
        t=time(x['played_at'])
        if t and t>=bounds[-1][1]:late.append(x.get('request_id'))
    return {'format':'qf-c-independent-capacity-score-v1','status':'SCORE_ONLY_NOT_ACCEPTANCE','scenario':w.get('scenario'),'startUtc':start.isoformat(),'observationEnd':endobs.isoformat(),'plannedFormal':formal,'plannedPreheatExcluded':preheat,'playRows':len(p),'unknownFormalOrUnplayed':len(missing),'lateFormalAfterWindows':len(late),'windows':result,'strictEveryWindowAtLeast500':all(row['strict500ReadsPass'] for row in result),'evidenceNotMutated':True,'dbOrSupplierClaims':False}
def selftest():
    s=dt.datetime(2026,1,1,tzinfo=UTC)
    w={'startUtc':s.isoformat(),'windowSeconds':300,'preheatExcluded':True,'observationEnd':(s+dt.timedelta(seconds=1380)).isoformat(),'windows':[{'start':(s+dt.timedelta(seconds=300*i)).isoformat(),'end':(s+dt.timedelta(seconds=300*(i+1))).isoformat()} for i in range(3)],'scenario':'application-ceiling'}
    orders=[{'request_id':'p','creator_id':'u','cohort':'preheat','played_at':s.isoformat(),'state':'PLAYED'},{'request_id':'f','creator_id':'u2','cohort':'formal','played_at':(s+dt.timedelta(seconds=1)).isoformat(),'state':'PLAYED'}]
    plays=[{'request_id':'p','creator_id':'u','cohort':'preheat','played_at':s.isoformat(),'http_status':'206','media_time':'0.03','sha256':'a','bytes_received':'10'},{'request_id':'f','creator_id':'u2','cohort':'formal','played_at':(s+dt.timedelta(seconds=1)).isoformat(),'http_status':'206','media_time':'0.025','sha256':'b','bytes_received':'10'}]
    reads=[{'index':'0','window':'0','scheduled_at':s.isoformat(),'started_at':(s+dt.timedelta(seconds=301)).isoformat(),'status':'200','error':''},{'index':'1','window':'0','scheduled_at':s.isoformat(),'started_at':'','status':'0','error':'CLIENT_BACKLOG_DROPPED'},{'index':'2','window':'0','scheduled_at':s.isoformat(),'started_at':'','status':'0','error':'ReadTimeout'}]
    x=score(w,orders,plays,reads)
    assert x['plannedPreheatExcluded']==1 and x['windows'][0]['formalUniqueFirstPlays']==1 and x['windows'][0]['reads2xxActuallyStartedInWindow']==0 and x['windows'][1]['reads2xxActuallyStartedInWindow']==1 and x['windows'][0]['clientBacklogDroppedByScheduledWindow']==1 and x['windows'][0]['notDispatchedOrUnknownByScheduledWindow']==1 and x['status']=='SCORE_ONLY_NOT_ACCEPTANCE'
    plus8='2026-01-01T08:00:00+08:00'
    z='2026-01-01T00:00:00Z'
    assert time(plus8)==time(z)==s
    offset_window=json.loads(json.dumps(w))
    offset_window['startUtc']=plus8
    offset_score=score(offset_window,orders,plays,reads)
    assert offset_score['startUtc']==s.isoformat() and offset_score['windows'][0]['startUtc']==s.isoformat()
    try: time('2026-01-01T00:00:00')
    except ValueError: pass
    else: raise AssertionError('naive timestamp must be rejected')
    print('SELF_TEST_PASS cross-window dispatch/preheat/drop/unknown/timezone-offset-equivalence/naive-rejection; does not imply load pass')
def main():
    ap=argparse.ArgumentParser();ap.add_argument('--self-test',action='store_true');ap.add_argument('--require-read-rate',action='store_true');ap.add_argument('--input',type=Path);ap.add_argument('--output',type=Path);a=ap.parse_args()
    if a.self_test:selftest();return 0
    if not a.input or not a.output:ap.error('--input and --output required')
    d=a.input; report=score(json.loads((d/'windows.json').read_text(encoding='utf-8-sig')),rows(d/'orders.csv'),rows(d/'plays.csv'),rows(d/'reads.csv'))
    a.output.parent.mkdir(parents=True,exist_ok=True)
    with a.output.open('x',encoding='utf-8',newline='') as f:json.dump(report,f,ensure_ascii=False,indent=2);f.write('\n')
    print(json.dumps({'status':report['status'],'output':str(a.output),'windows':report['windows']},ensure_ascii=False));return int(a.require_read_rate and not report['strictEveryWindowAtLeast500'])
if __name__=='__main__':
    try:sys.exit(main())
    except Exception as e:print('SCORE_INPUT_INVALID:',type(e).__name__,str(e),file=sys.stderr);sys.exit(2)
