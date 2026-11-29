"""Steady, paired HTTP comparisons on owned test instances; verifies every expected span."""
import argparse, base64, concurrent.futures, hashlib, http.client, json, math, pathlib, secrets, statistics, subprocess, threading, time, urllib.request, uuid

parser=argparse.ArgumentParser()
parser.add_argument('--runtime',default='D:/it_ai/qf-observability-isolation')
parser.add_argument('--enabled-port',type=int,choices=[18081,18082],default=18081)
parser.add_argument('--concurrency',type=int,default=8)
parser.add_argument('--warmup-seconds',type=int,default=20)
parser.add_argument('--block-seconds',type=int,default=10)
parser.add_argument('--mode',choices=['both','full','anonymous'],default='both')
parser.add_argument('--report-name',default='benchmark-audit.json')
args=parser.parse_args()
if not 1<=args.concurrency<=16 or not 10<=args.warmup_seconds<=60 or not 10<=args.block_seconds<=30:raise SystemExit('Bounded steady test arguments required')
if pathlib.Path(args.report_name).name!=args.report_name or not args.report_name.endswith('.json'):raise SystemExit('Report must be a local JSON filename')
runtime=pathlib.Path(args.runtime).resolve()
if runtime.drive.upper()!='D:':raise SystemExit('Isolated D drive runtime required')
root=pathlib.Path(__file__).resolve().parents[1]
compose=['docker','compose','--env-file',str(runtime/'.env'),'-f',str(root/'observability/isolation/compose.yml')]
report={'result':'FAIL','startedAt':time.strftime('%Y-%m-%dT%H:%M:%SZ',time.gmtime()),'sourceCommit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=root,text=True).strip(),
        'enabledPort':args.enabled_port,'concurrency':args.concurrency,'warmupSeconds':args.warmup_seconds,'blockSeconds':args.block_seconds,'modes':{},'budget':.05}
target=runtime/args.report_name
users=[];connections=[];thread=threading.local();sequence=0;expected=0

def save():target.write_text(json.dumps(report,indent=2),encoding='utf-8')
def fixture_sql(sql):
    # Fixed compose identity, port and database. No caller-provided business endpoints.
    command=compose+['exec','-T','business-db','sh','-c','MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot qf_observability_isolation']
    subprocess.run(command,input=sql.encode(),stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True)
def raw_counts():
    body={'size':0,'track_total_hits':True,'query':{'terms':{'span.attributes.qf@diagnostic@subject':[u['subject'] for u in users]}},
          'aggs':{'requests':{'filter':{'term':{'kind':'SPAN_KIND_SERVER'}}}}}
    request=urllib.request.Request('http://127.0.0.1:19210/otel-v1-apm-span*/_search',data=json.dumps(body).encode(),headers={'Content-Type':'application/json'})
    data=json.load(urllib.request.urlopen(request,timeout=8))
    if data.get('timed_out') or data.get('_shards',{}).get('failed',0):raise RuntimeError('Incomplete search')
    return data['aggregations']['requests']['doc_count'],data['hits']['total']['value']
def drain(seconds=120):
    # Empty /works has six required spans: HTTP, controller, service, mapper, connection, SQL.
    # Verify both roots and steps; dropping children cannot make the performance gate pass.
    deadline=time.monotonic()+seconds;last=(0,0)
    while time.monotonic()<deadline:
        last=raw_counts()
        if last==(expected,expected*6):return last
        if last[0]>expected or last[1]>expected*6:raise RuntimeError('Unexpected spans: workload contract or privacy boundary changed')
        time.sleep(.5)
    raise RuntimeError('Expected request roots and all six steps were not delivered')
def invoke(port,full,index):
    key='connection'+str(port)
    if not hasattr(thread,key):
        connection=http.client.HTTPConnection('127.0.0.1',port,timeout=15)
        setattr(thread,key,connection);connections.append(connection)
    connection=getattr(thread,key);user=users[index%len(users)]
    headers={'Cookie':'QF_SESSION='+user['session']}
    if full:headers['X-QF-Diagnostic-Consent']=user['grant']
    started=time.perf_counter_ns();connection.request('GET','/api/app/works',headers=headers)
    response=connection.getresponse();response.read();elapsed=(time.perf_counter_ns()-started)/1e6
    if response.status!=200:raise RuntimeError('Isolated workload returned HTTP '+str(response.status))
    if bool(response.getheader('X-QF-Trace-Id'))!=full:raise RuntimeError('Baseline/diagnostic authorization mismatch')
    return elapsed
def block(pool,port,full,seconds):
    global sequence,expected
    began=time.monotonic();latencies=[]
    while time.monotonic()-began<seconds:
        begin=sequence;sequence+=256
        latencies.extend(pool.map(lambda index:invoke(port,full,index),range(begin,begin+256)))
        # Warmup can be twice as long as a measured block. Bound its total load by
        # duration too; the formal ten-second block retains the 60,000-request cap.
        if len(latencies)>6000*seconds:raise RuntimeError('Per-block load ceiling exceeded')
    elapsed=time.monotonic()-began;latencies.sort()
    if full:expected+=len(latencies)
    return {'requests':len(latencies),'p50Ms':statistics.median(latencies),'p95Ms':latencies[math.ceil(.95*len(latencies))-1],
            'p99Ms':latencies[math.ceil(.99*len(latencies))-1],'requestsPerSecond':len(latencies)/elapsed,'elapsedSeconds':elapsed}

try:
    statements=[]
    # Keep the real 180/min limiter. Distinct fixture users spread sustained load without changing it.
    for _ in range(1024):
        creator=str(uuid.uuid4());session=base64.urlsafe_b64encode(secrets.token_bytes(32)).decode().rstrip('=')
        grant=str(uuid.uuid4())+str(uuid.uuid4());subject=str(uuid.uuid4());digest=lambda value:hashlib.sha256(value.encode()).hexdigest()
        statements.extend([f"INSERT INTO creator(id,created_at) VALUES ('{creator}',CURRENT_TIMESTAMP);",
            f"INSERT INTO creator_session(token_hash,creator_id,expires_at) VALUES ('{digest(session)}','{creator}',TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP));",
            f"INSERT INTO diagnostic_authorization(subject_id,creator_id,token_hash,expires_at) VALUES ('{subject}','{creator}','{digest(grant)}',TIMESTAMPADD(HOUR,1,CURRENT_TIMESTAMP));"])
        users.append({'creator':creator,'session':session,'grant':grant,'subject':subject})
    fixture_sql('\n'.join(statements))
    manifests=sorted((runtime/'runs').glob('*/artifacts.json'))
    if manifests:report['artifacts']=json.loads(manifests[-1].read_text(encoding='utf-8'))
    disabled=18082 if args.enabled_port==18081 else 18081
    modes=['anonymous','full'] if args.mode=='both' else [args.mode]
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        # A single exact-shape request validates the instrumentation contract before saturation.
        invoke(args.enabled_port,True,sequence);sequence+=1;expected+=1;drain()
        for mode in modes:
            full=mode=='full';rows=[]
            report['modes'][mode]={'rounds':rows}
            block(pool,disabled,False,args.warmup_seconds);drain()
            block(pool,args.enabled_port,full,args.warmup_seconds);drain()
            for iteration in range(3):
                row={}
                for enabled in ([False,True] if iteration%2==0 else [True,False]):
                    drain()
                    row['enabled' if enabled else 'disabled']=block(pool,args.enabled_port if enabled else disabled,enabled and full,args.block_seconds)
                    drain()
                for key in ['p95Ms','p99Ms']:row[key+'Increase']=row['enabled'][key]/row['disabled'][key]-1
                row['throughputDecrease']=1-row['enabled']['requestsPerSecond']/row['disabled']['requestsPerSecond']
                rows.append(row);save();print(mode,json.dumps(row),flush=True)
            report['modes'][mode]['meetsBudget']=all(r['p95MsIncrease']<=.05 and r['p99MsIncrease']<=.05 and r['throughputDecrease']<=.05 for r in rows)
    roots,spans=drain()
    report.update({'result':'PASS','expectedCollectedRequests':expected,'collectedRequests':roots,'expectedCollectedSpans':expected*6,'collectedSpans':spans,
        'deliveryConfirmed':roots==expected and spans==expected*6,'meetsInitialBudget':all(r['meetsBudget'] for r in report['modes'].values())})
except BaseException as failure:
    report['failureType']=type(failure).__name__;raise
finally:
    for connection in connections:connection.close()
    try:
        if users:fixture_sql("UPDATE diagnostic_authorization SET revoked_at=CURRENT_TIMESTAMP(6),purge_after=TIMESTAMPADD(HOUR,25,CURRENT_TIMESTAMP(6)) WHERE creator_id IN ("+','.join("'"+u['creator']+"'" for u in users)+');')
    finally:save()
print('Initial budget passed:',report['meetsInitialBudget'],'Report:',target,flush=True)
