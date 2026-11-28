"""Persistent-connection HTTP comparison on the two dedicated test instances, never ports 8080/5173."""
import argparse, base64, concurrent.futures, hashlib, http.client, json, math, pathlib, secrets, statistics, subprocess, threading, time, urllib.request, uuid
parser=argparse.ArgumentParser();parser.add_argument('--runtime',default='D:/it_ai/qf-observability-isolation');parser.add_argument('--enabled-port',type=int,choices=[18081,18082],default=18081);parser.add_argument('--requests',type=int,default=1000);parser.add_argument('--concurrency',type=int,default=8);args=parser.parse_args()
if not 100<=args.requests<=5000 or not 1<=args.concurrency<=16:raise SystemExit('Unsafe load arguments')
runtime=pathlib.Path(args.runtime).resolve()
if runtime.drive.upper()!='D:':raise SystemExit('Isolated D drive runtime required')
root=pathlib.Path(__file__).resolve().parents[1]
compose=['docker','compose','--env-file',str(runtime/'.env'),'-f',str(root/'observability/isolation/compose.yml')]
def fixture_sql(sql):
    # The compose project and the database are fixed isolated fixtures; never use caller-supplied SQL endpoints.
    command=compose+['exec','-T','business-db','sh','-c','MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot qf_observability_isolation']
    subprocess.run(command,input=sql.encode(),stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True)
users=[];statements=[]
for _ in range(max(32,math.ceil((args.requests*3+1000)/140))):
    creator=str(uuid.uuid4());session=base64.urlsafe_b64encode(secrets.token_bytes(32)).decode().rstrip('=');grant=str(uuid.uuid4())+str(uuid.uuid4());subject=str(uuid.uuid4())
    digest=lambda value:hashlib.sha256(value.encode()).hexdigest()
    statements.append(f"INSERT INTO creator(id,created_at) VALUES ('{creator}',CURRENT_TIMESTAMP);")
    statements.append(f"INSERT INTO creator_session(token_hash,creator_id,expires_at) VALUES ('{digest(session)}','{creator}',TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP));")
    statements.append(f"INSERT INTO diagnostic_authorization(subject_id,creator_id,token_hash,expires_at) VALUES ('{subject}','{creator}','{digest(grant)}',TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP));")
    users.append({'creator':creator,'session':session,'grant':grant,'subject':subject})
fixture_sql('\n'.join(statements))
thread=threading.local()
def invoke(port,enabled,index):
    key='connection'+str(port)
    if not hasattr(thread,key):setattr(thread,key,http.client.HTTPConnection('127.0.0.1',port,timeout=15))
    user=users[index%len(users)];connection=getattr(thread,key);headers={'Cookie':'QF_SESSION='+user['session']}
    if enabled:headers['X-QF-Diagnostic-Consent']=user['grant']
    started=time.perf_counter_ns();connection.request('GET','/api/app/works',headers=headers);response=connection.getresponse();response.read();elapsed=(time.perf_counter_ns()-started)/1e6
    if response.status!=200:raise RuntimeError('Fixture workload failed with '+str(response.status))
    if bool(response.getheader('X-QF-Trace-Id'))!=enabled:raise RuntimeError('Baseline/diagnostic instance configuration mismatch')
    return elapsed
def batch(pool,port,count,enabled):
    start=time.monotonic();latencies=list(pool.map(lambda index:invoke(port,enabled,index),range(count)));elapsed=time.monotonic()-start;latencies.sort()
    return {'p50Ms':statistics.median(latencies),'p95Ms':latencies[int(.95*(len(latencies)-1))],'p99Ms':latencies[int(.99*(len(latencies)-1))],'requestsPerSecond':count/elapsed,'elapsedSeconds':elapsed}
disabled=18082 if args.enabled_port==18081 else 18081;report={'startedAt':time.strftime('%Y-%m-%dT%H:%M:%SZ',time.gmtime()),'sourceCommit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip(),'enabledPort':args.enabled_port,'concurrency':args.concurrency,'requestsPerBlock':args.requests,'rounds':[]}
with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as pool:
    batch(pool,disabled,1000,False);batch(pool,args.enabled_port,1000,True)
    for iteration in range(3):
        order=[False,True] if iteration%2==0 else [True,False];row={}
        for enabled in order:row['enabled' if enabled else 'disabled']=batch(pool,args.enabled_port if enabled else disabled,args.requests,enabled)
        for key in ['p95Ms','p99Ms']:row[key+'Increase']=row['enabled'][key]/row['disabled'][key]-1
        row['throughputDecrease']=1-row['enabled']['requestsPerSecond']/row['disabled']['requestsPerSecond'];report['rounds'].append(row);print(json.dumps(row),flush=True)
report['meetsInitialBudget']=all(row['p95MsIncrease']<=.05 and row['p99MsIncrease']<=.05 and row['throughputDecrease']<=.05 for row in report['rounds'])
expected=1000+args.requests*3;collected=0;deadline=time.monotonic()+90
while time.monotonic()<deadline:
    body={'size':0,'track_total_hits':True,'query':{'bool':{'filter':[{'terms':{'span.attributes.qf@diagnostic@subject':[u['subject'] for u in users]}},{'term':{'kind':'SPAN_KIND_SERVER'}}]}}}
    try:
        request=urllib.request.Request('http://127.0.0.1:19210/otel-v1-apm-span*/_search',data=json.dumps(body).encode(),headers={'Content-Type':'application/json'})
        response=json.load(urllib.request.urlopen(request,timeout=5))
        if response.get('timed_out') or response.get('_shards',{}).get('failed',0):raise RuntimeError('Incomplete search')
        collected=response['hits']['total']['value']
        if collected==expected:break
    except (OSError,ValueError,KeyError,RuntimeError):pass
    time.sleep(.5)
report.update({'expectedCollectedRequests':expected,'collectedRequests':collected,'deliveryConfirmed':collected==expected})
report['meetsInitialBudget']=report['meetsInitialBudget'] and report['deliveryConfirmed']
fixture_sql("UPDATE diagnostic_authorization SET revoked_at=CURRENT_TIMESTAMP,purge_after=TIMESTAMPADD(HOUR,25,CURRENT_TIMESTAMP) WHERE creator_id IN ("+','.join("'"+u['creator']+"'" for u in users)+');')
target=runtime/'benchmark.json';target.write_text(json.dumps(report,indent=2));print('Initial budget passed:',report['meetsInitialBudget'],'Report:',target,flush=True)
