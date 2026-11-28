"""Disrupt only this repository's named local observation stack; restore it even on failure."""
import argparse, http.cookiejar, json, pathlib, subprocess, time, urllib.error, urllib.parse, urllib.request

parser=argparse.ArgumentParser();parser.add_argument('--runtime',default='D:/it_ai/qf-observability-isolation');args=parser.parse_args()
root=pathlib.Path(__file__).resolve().parents[1];runtime=pathlib.Path(args.runtime).resolve()
if runtime.drive.upper()!='D:':raise SystemExit('Isolated D drive runtime required')
settings=json.loads((runtime/'settings.json').read_text())
compose=['docker','compose','--env-file',str(runtime/'.env'),'-f',str(root/'observability/isolation/compose.yml')]
report={'result':'FAIL','checks':[],'startedAt':time.strftime('%Y-%m-%dT%H:%M:%SZ',time.gmtime())}
jar=http.cookiejar.CookieJar();jar.set_cookie(http.cookiejar.Cookie(0,'QF_SESSION',settings['session'],None,False,'127.0.0.1',False,False,'/',True,False,None,True,None,None,{}))
client=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
def check(name,passed):
    if not passed:raise AssertionError(name)
    report['checks'].append(name);print('PASS',name,flush=True)
def service(action,name):
    if action not in ('stop','start','restart') or name not in ('collector','prepper','search'):raise AssertionError('Unexpected service mutation')
    subprocess.run(compose+[action,name],stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True)
def api(path,method='GET',token=None,csrf=None,expected=200):
    headers={'Content-Type':'application/json'}
    if token:headers['X-QF-Diagnostic-Consent']=token
    if csrf:headers['X-XSRF-TOKEN']=csrf
    request=urllib.request.Request('http://127.0.0.1:18081'+path,headers=headers,method=method,data=b'{}' if method!='GET' else None)
    try:response=client.open(request,timeout=12)
    except urllib.error.HTTPError as e:response=e
    data=response.read()
    if response.status!=expected:raise AssertionError('Fixture API returned '+str(response.status))
    return json.loads(data) if data else {},dict(response.headers)
def query(expression):
    return json.load(urllib.request.urlopen('http://127.0.0.1:19091/api/v1/query?query='+urllib.parse.quote(expression,safe=''),timeout=5))['data']['result']
def scalar(expression):
    rows=query(expression);return float(rows[0]['value'][1]) if rows else None
def wait_for(predicate,seconds=60):
    until=time.monotonic()+seconds
    while time.monotonic()<until:
        try:
            if predicate():return True
        except (OSError,urllib.error.URLError,KeyError,ValueError):pass
        time.sleep(.5)
    return False
def raw_count(traces):
    request=urllib.request.Request('http://127.0.0.1:19210/otel-v1-apm-span*/_search',headers={'Content-Type':'application/json'},data=json.dumps({'size':0,'query':{'bool':{'filter':[{'terms':{'traceId':traces}},{'term':{'kind':'SPAN_KIND_SERVER'}}]}}}).encode())
    return json.load(urllib.request.urlopen(request,timeout=5))['hits']['total']['value']
def probe(grant):
    data,headers=api('/api/app/observability-isolation/sql',token=grant)
    return next(v for k,v in headers.items() if k.lower()=='x-qf-trace-id')

try:
    csrf=api('/api/public/csrf')[0]['token'];grant=api('/api/app/analytics/trace-consent','POST',csrf=csrf)[0]['token']
    check('initial collection pipeline available',wait_for(lambda:api('/api/app/analytics/trace-metrics')[0]['metrics']['pipelineUp']==1,20))
    service('stop','collector')
    started=time.monotonic();offline=probe(grant)
    check('business request completes while collector is offline',time.monotonic()-started<3)
    check('collection outage is visible',wait_for(lambda:api('/api/app/analytics/trace-metrics')[0]['metrics']['pipelineUp']==0,20))
    service('start','collector')
    recovered=wait_for(lambda:raw_count([offline])==1,60);report['collectorOfflineRequestRecovered']=recovered
    check('collector restart restores collection',wait_for(lambda:api('/api/app/analytics/trace-metrics')[0]['metrics']['pipelineUp']==1,30))
    # Pause the receiver so the Collector has an actual durable backlog, then restart it.
    service('stop','prepper');queued=[probe(grant) for _ in range(12)]
    check('collector backlog observed',wait_for(lambda:(scalar('sum(otelcol_exporter_queue_size)') or 0)>0,25))
    service('restart','collector');service('start','prepper')
    check('persisted collector queue survives its restart',wait_for(lambda:raw_count(queued)==len(queued),90))
    service('stop','search');during_search=probe(grant)
    api('/api/app/analytics/traces',expected=503)
    check('search outage is reported as unavailable rather than no requests',True)
    service('start','search')
    check('search restart preserves stored request traces',wait_for(lambda:raw_count(queued)==len(queued),60))
    check('short search outage recovers buffered request',wait_for(lambda:raw_count([during_search])==1,60))
    # Revoke while exports are queued. Even a late arrival must remain invisible and be purged.
    service('stop','prepper');late=probe(grant)
    check('late-export fixture queued',wait_for(lambda:(scalar('sum(otelcol_exporter_queue_size)') or 0)>0,25))
    deletion=api('/api/app/analytics/trace-consent','DELETE',csrf=csrf)[0]
    check('revocation pending is explicit during backlog',deletion.get('cleanupStatus')=='PENDING' and deletion.get('deleted') is False)
    service('start','prepper')
    api('/api/app/analytics/traces/'+late,expected=404)
    check('revoked trace remains immediately hidden',True)
    observed=wait_for(lambda:raw_count([late])>0,60);report['lateExportObserved']=observed
    check('late buffered export is observed in raw storage',observed)
    check('late buffered traces are physically purged',wait_for(lambda:raw_count([late])==0,90))
    report['coverage']='UNKNOWN';report['result']='PASS'
finally:
    for name in ('search','prepper','collector'):
        try:service('start',name)
        except subprocess.CalledProcessError:report['restoreFailed']=True
    (runtime/'fault-verification.json').write_text(json.dumps(report,indent=2))
print('Fault verification:',report.get('result','FAIL'),'; report:',runtime/'fault-verification.json',flush=True)
