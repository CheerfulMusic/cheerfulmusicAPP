"""End-to-end checks against the guarded local fixture, never the daily service or business database."""
import argparse, http.cookiejar, json, pathlib, subprocess, time, urllib.error, urllib.parse, urllib.request, uuid

ROOT=pathlib.Path(__file__).resolve().parents[1]
parser=argparse.ArgumentParser();parser.add_argument('--runtime',default='D:/it_ai/qf-observability-isolation');parser.add_argument('--restart',action='store_true');args=parser.parse_args()
runtime=pathlib.Path(args.runtime).resolve()
if runtime.drive.upper()!='D:':raise SystemExit('The isolated runtime must be on D drive')
settings=json.loads((runtime/'settings.json').read_text())
jar=http.cookiejar.CookieJar();jar.set_cookie(http.cookiejar.Cookie(0,'QF_SESSION',settings['session'],None,False,'127.0.0.1',False,False,'/',True,False,None,True,None,None,{}))
client=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
report={'result':'FAIL','checks':[],'startedAt':time.strftime('%Y-%m-%dT%H:%M:%SZ',time.gmtime())}
def check(name,condition):
    if not condition:raise AssertionError(name)
    report['checks'].append(name);print('PASS',name,flush=True)
def api(port,path,method='GET',token=None,csrf=None,expected=200,anonymous=False,quiet=False,extra_headers=None):
    assert port in (18081,18082)
    headers={'Content-Type':'application/json'}
    if token:headers['X-QF-Diagnostic-Consent']=token
    if csrf:headers['X-XSRF-TOKEN']=csrf
    if extra_headers:headers.update(extra_headers)
    request=urllib.request.Request(f'http://127.0.0.1:{port}'+path,headers=headers,method=method,data=b'{}' if method!='GET' else None)
    try:response=(urllib.request.urlopen(request,timeout=10) if anonymous else client.open(request,timeout=10))
    except urllib.error.HTTPError as error:response=error
    status=response.status;body=response.read().decode()
    if quiet:
        if status not in (expected if isinstance(expected,tuple) else (expected,)):raise AssertionError('Unexpected fixture API status '+str(status))
    else:check('HTTP '+method+' '+path.split('?')[0]+' '+str(expected),status==expected)
    return json.loads(body) if body else {},dict(response.headers)
def search(query):
    request=urllib.request.Request('http://127.0.0.1:19210/otel-v1-apm-span*/_search',data=json.dumps(query).encode(),headers={'Content-Type':'application/json'})
    return json.load(urllib.request.urlopen(request,timeout=10))
def wait_trace(trace,condition=None,request_span=''):
    until=time.monotonic()+60
    while time.monotonic()<until:
        path='/api/app/analytics/traces/'+trace+('?requestSpanId='+request_span if request_span else '')
        # The root may be indexed between two HTTP calls. Poll the actual API directly;
        # both not-yet-visible and just-arrived are valid states during this bounded wait.
        data,_=api(18081,path,expected=(200,404),quiet=True)
        if data.get('trace') and (condition is None or condition(data)):return data
        time.sleep(.5)
    raise AssertionError('Trace not stored within 60 seconds')

def settle_trace(trace,minimum):
    # A PIT is a snapshot. Wait for ingestion to settle before checking every page of this fixture.
    previous=-1;stable=0;until=time.monotonic()+60
    while time.monotonic()<until:
        count=search({'size':0,'query':{'term':{'traceId':trace}}})['hits']['total']['value']
        stable=stable+1 if count==previous and count>=minimum else 0;previous=count
        if stable>=3:return
        time.sleep(1)
    raise AssertionError('Fixture trace ingestion did not settle')

try:
    csrf=api(18081,'/api/public/csrf')[0]['token']
    api(18081,'/api/app/works',anonymous=True,expected=401)
    api(18081,'/api/app/analytics/trace-consent','POST',expected=403)
    grant=api(18081,'/api/app/analytics/trace-consent','POST',csrf=csrf)[0]['token']
    marker='PRIVATE_DIAGNOSTIC_FIXTURE_'+uuid.uuid4().hex
    forged_trace=uuid.uuid4().hex
    _,forged_headers=api(18081,'/api/app/observability-isolation/sql',quiet=True,extra_headers={
        'traceparent':'00-'+forged_trace+'-1234567890123456-01',
        'baggage':'qf.diagnostic.subject='+str(uuid.uuid4())+',qf.request.span_id=1234567890123456,qf.sql.id=forged.select'})
    check('network baggage cannot grant diagnostic authorization',not any(k.lower()=='x-qf-trace-id' for k in forged_headers))
    api(18081,'/api/public/csrf',method=marker,expected=400,quiet=True)
    traces=[]
    def correlation(headers):
        value=next((v for k,v in headers.items() if k.lower()=='x-qf-trace-id'),None)
        if value:traces.append(value)
        return value
    _,headers=api(18081,'/api/app/observability-isolation/sql?count=210&marker='+marker,token=grant)
    sql_trace=headers.get('X-QF-Trace-Id') or headers.get('X-Qf-Trace-Id') or next((v for k,v in headers.items() if k.lower()=='x-qf-trace-id'),None)
    check('correlation header',bool(sql_trace))
    traces.append(sql_trace)
    external,headers=api(18081,'/api/app/observability-isolation/external?marker='+marker,token=grant);external_trace=correlation(headers)
    check('local external-call fixture succeeded',external['status']==200)
    _,headers=api(18081,'/api/app/works',token=grant);works_trace=correlation(headers)
    _,headers=api(18081,'/api/app/observability-isolation/tasks','POST',token=grant,expected=403);rejected_trace=correlation(headers)
    check('authorized CSRF rejection is correlated',bool(rejected_trace))
    _,headers=api(18081,'/api/app/observability-isolation/sql?fail=true&marker='+marker,token=grant,expected=500);failed_trace=correlation(headers)
    task_data,headers=api(18081,'/api/app/observability-isolation/tasks','POST',token=grant,csrf=csrf)
    task_trace=next(v for k,v in headers.items() if k.lower()=='x-qf-trace-id')
    traces.append(task_trace)
    # 211 SQL calls + 211 acquisitions + controller, service and HTTP root.
    # A quiet partial batch is not evidence that ingestion has completed.
    wait_trace(sql_trace);settle_trace(sql_trace,425)
    first_detail=wait_trace(sql_trace);all_spans=list(first_detail['trace']['spans']);cursor=first_detail.get('nextSpanCursor');pages=1
    while cursor:
        more=api(18081,'/api/app/analytics/traces/'+sql_trace+'?spanCursor='+urllib.parse.quote(cursor,safe=''))[0];all_spans.extend(more['trace']['spans']);cursor=more.get('nextSpanCursor');pages+=1
    check('long SQL trace paginated without duplicate or truncated steps',pages>1 and len(all_spans)==len({s['id'] for s in all_spans}) and sum(s['kind']=='SQL' for s in all_spans)>=211)
    check('connection acquisition spans captured separately',any(s['kind']=='CONNECTION' for s in all_spans))
    check('stable SQL fingerprints present',any(len(s.get('sqlFingerprint',''))==64 for s in all_spans))
    work_spans=wait_trace(works_trace,lambda d:any('WorkService.list' in s['name'] for s in d['trace']['spans']) and any(s['kind']=='MAPPER' for s in d['trace']['spans']) and any(s['kind']=='SQL' for s in d['trace']['spans']))['trace']['spans']
    check('targeted business method boundary captured',any('WorkService.list' in s['name'] for s in work_spans))
    check('Mapper overhead is distinct from JDBC SQL timing',any(s['kind']=='MAPPER' for s in work_spans) and any(s['kind']=='SQL' for s in work_spans))
    check('external HTTP child captured',any(s['kind']=='SPAN_KIND_CLIENT' for s in wait_trace(external_trace,lambda d:any(s['kind']=='SPAN_KIND_CLIENT' for s in d['trace']['spans']))['trace']['spans']))
    check('security rejection status stored',wait_trace(rejected_trace)['trace']['status']==403)
    check('failed request status stored',wait_trace(failed_trace)['trace']['status']==500)
    shared=uuid.uuid4().hex
    parent={'traceparent':'00-'+shared+'-1234567890123456-00','tracestate':'private='+marker}
    for count in (1,2):api(18081,'/api/app/observability-isolation/sql?count='+str(count),token=grant,extra_headers=parent)
    traces.append(shared);settle_trace(shared,16)
    roots=search({'size':10,'query':{'bool':{'filter':[{'term':{'traceId':shared}},{'term':{'kind':'SPAN_KIND_SERVER'}}]}},'sort':[{'startTime':'asc'}]})['hits']['hits']
    check('one server span for each request sharing an incoming trace',len(roots)==2)
    for count,row in enumerate(roots,2):
        request_span=row['_source']['spanId']
        record=wait_trace(shared,lambda d:sum(s['kind']=='SQL' for s in d['trace']['spans'])==count,request_span)['trace']
        check('request root separates shared-trace SQL '+str(count),record['requestSpanId']==request_span and record['requestScopeConfirmed'] is True and sum(s['kind']=='SQL' for s in record['spans'])==count)
    for failed in (False,True):
        _,headers=api(18081,'/api/app/observability-isolation/async?fail='+str(failed).lower(),token=grant,expected=503 if failed else 200)
        async_trace=correlation(headers)
        record=wait_trace(async_trace,lambda d:any(s['name']=='probe.async' for s in d['trace']['spans']) and any(s['kind']=='SQL' for s in d['trace']['spans']))['trace']
        check('asynchronous final status and SQL retained '+str(failed),record['status']==(503 if failed else 200) and record['requestScopeConfirmed'] is True)
    api(18081,'/api/app/analytics/traces?from=not-a-date',expected=400)
    wait_trace(task_trace)
    if args.restart:
        with (runtime/('verification-restart-'+time.strftime('%Y%m%d-%H%M%S')+'.log')).open('w') as log:
            subprocess.run(['pwsh','-NoProfile','-File',str(ROOT/'scripts/start-observability-isolation.ps1'),'-Runtime',str(runtime)],cwd=ROOT,stdout=log,stderr=subprocess.STDOUT,check=True)
        check('both app instances restarted with persisted metadata',api(18082,'/api/app/analytics/trace-consent',token=grant)[0]['authorized'])
    api(18082,'/api/app/observability-isolation/tasks/'+task_data['id']+'/run','POST',csrf=csrf)
    until=time.monotonic()+60;detail=None
    while time.monotonic()<until:
        detail=api(18081,'/api/app/analytics/traces/'+task_trace,quiet=True)[0]
        # Parent and child batches can be indexed in either order. Wait for both
        # the worker and its durable metadata before evaluating the assertions.
        spans=detail['trace']['spans']
        if any(span['name']=='probe.worker' for span in spans) and any(span.get('attempt')==1 and span.get('queueUs',-1)>=0 for span in spans):break
        time.sleep(.5)
    check('cross-instance worker attached to submitting trace',any(span['name']=='probe.worker' and span.get('instanceId')=='b' for span in detail['trace']['spans']))
    check('real parent-child span hierarchy',any(span['parentId'] and span['kind']=='SQL' for span in detail['trace']['spans']))
    check('durable attempt and queue metadata',any(span.get('attempt')==1 and span.get('queueUs',-1)>=0 for span in detail['trace']['spans']))
    raw=search({'query':{'terms':{'traceId':traces}},'size':2000})
    encoded=json.dumps(raw)
    check('no bound value or raw URL leaked',marker not in encoded)
    check('no events or process command line leaked','process@command_line' not in encoded and all(not item['_source'].get('events') for item in raw['hits']['hits']))
    check('duplicate driver-native SQL instrumentation disabled',all(item['_source'].get('instrumentationScope.name')!='MySQL Connector/J' for item in raw['hits']['hits']))
    check('client trace state is absent from exported spans',marker not in encoded)
    check('diagnostic bearer token is absent from exported spans',grant not in encoded and 'http@request@header@x-qf-diagnostic-consent' not in encoded)
    check('forged network baggage produced no stored detail',search({'size':0,'query':{'term':{'traceId':forged_trace}}})['hits']['total']['value']==0)
    until=time.monotonic()+20
    while time.monotonic()<until:
        text=urllib.request.urlopen('http://127.0.0.1:18889/metrics',timeout=5).read().decode()
        if any(line.startswith('qingfeng_api_completed_total') and 'status="401"' in line for line in text.splitlines()):break
        time.sleep(1)
    check('anonymous security rejections included in aggregate metrics',any(line.startswith('qingfeng_api_completed_total') and 'status="401"' in line for line in text.splitlines()))
    check('metrics resources do not expose process command lines','process_command_line=' not in text)
    check('unrecognized client method is not exported as a metric label',marker not in text)
    metrics=api(18081,'/api/app/analytics/trace-metrics?windowSeconds=900&instanceId=a')[0]['metrics']
    check('metrics are service/environment/instance scoped',metrics['service']=='qingfeng-isolation' and metrics['environment']=='isolation' and metrics['instanceId']=='a')
    first=api(18081,'/api/app/analytics/traces?size=1')[0]
    if first.get('cursor'):
        second=api(18081,'/api/app/analytics/traces?size=1&cursor='+urllib.parse.quote(first['cursor'],safe=''))[0]
        check('cursor pagination has distinct requests',first['traces'][0]['requestSpanId']!=second['traces'][0]['requestSpanId'])
    deletion=api(18082,'/api/app/analytics/trace-consent','DELETE',csrf=csrf)[0]
    check('revocation does not claim immediate physical deletion',deletion['revoked'] and not deletion['deleted'] and deletion['cleanupStatus']=='PENDING')
    api(18081,'/api/app/analytics/traces/'+task_trace,expected=404)
    check('revoked grant invalid on other instance',not api(18081,'/api/app/analytics/trace-consent',token=grant)[0]['authorized'])
    _,late_headers=api(18081,'/api/app/observability-isolation/sql',token=grant)
    check('revoked request not linked',not any(k.lower()=='x-qf-trace-id' for k in late_headers))
    until=time.monotonic()+75
    while time.monotonic()<until:
        remaining=search({'query':{'terms':{'traceId':traces}},'size':0})['hits']['total']['value']
        if remaining==0:break
        time.sleep(1)
    check('physical cleanup of revoked fixture records',remaining==0)
    report['result']='PASS'
finally:
    (runtime/'verification.json').write_text(json.dumps(report,indent=2))
print('Verified',len(report['checks']),'checks; report:',runtime/'verification.json',flush=True)
