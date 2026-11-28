"""End-to-end checks against the guarded local fixture, never the daily service or business database."""
import argparse, http.cookiejar, json, pathlib, subprocess, time, urllib.error, urllib.parse, urllib.request, uuid

ROOT=pathlib.Path(__file__).resolve().parents[1]
parser=argparse.ArgumentParser();parser.add_argument('--runtime',default='D:/it_ai/qf-observability-isolation');parser.add_argument('--restart',action='store_true');args=parser.parse_args()
runtime=pathlib.Path(args.runtime).resolve()
if runtime.drive.upper()!='D:':raise SystemExit('The isolated runtime must be on D drive')
settings=json.loads((runtime/'settings.json').read_text())
jar=http.cookiejar.CookieJar();jar.set_cookie(http.cookiejar.Cookie(0,'QF_SESSION',settings['session'],None,False,'127.0.0.1',False,False,'/',True,False,None,True,None,None,{}))
client=urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
report={'checks':[],'startedAt':time.strftime('%Y-%m-%dT%H:%M:%SZ',time.gmtime())}
def check(name,condition):
    if not condition:raise AssertionError(name)
    report['checks'].append(name);print('PASS',name,flush=True)
def api(port,path,method='GET',token=None,csrf=None,expected=200,anonymous=False):
    assert port in (18081,18082)
    headers={'Content-Type':'application/json'}
    if token:headers['X-QF-Diagnostic-Consent']=token
    if csrf:headers['X-XSRF-TOKEN']=csrf
    request=urllib.request.Request(f'http://127.0.0.1:{port}'+path,headers=headers,method=method,data=b'{}' if method!='GET' else None)
    try:response=(urllib.request.urlopen(request,timeout=10) if anonymous else client.open(request,timeout=10))
    except urllib.error.HTTPError as error:response=error
    status=response.status;body=response.read().decode();check('HTTP '+method+' '+path.split('?')[0]+' '+str(expected),status==expected)
    return json.loads(body) if body else {},dict(response.headers)
def search(query):
    request=urllib.request.Request('http://127.0.0.1:19210/otel-v1-apm-span*/_search',data=json.dumps(query).encode(),headers={'Content-Type':'application/json'})
    return json.load(urllib.request.urlopen(request,timeout=10))
def wait_trace(trace):
    until=time.monotonic()+60
    while time.monotonic()<until:
        data,_=api(18081,'/api/app/analytics/traces/'+trace,expected=200 if search({'query':{'term':{'traceId':trace}},'size':0})['hits']['total']['value'] else 404)
        if data.get('trace'):return data
        time.sleep(.5)
    raise AssertionError('Trace not stored within 60 seconds')

try:
    csrf=api(18081,'/api/public/csrf')[0]['token']
    api(18081,'/api/app/works',anonymous=True,expected=403)
    api(18081,'/api/app/analytics/trace-consent','POST',expected=403)
    grant=api(18081,'/api/app/analytics/trace-consent','POST',csrf=csrf)[0]['token']
    marker='PRIVATE_DIAGNOSTIC_FIXTURE_'+uuid.uuid4().hex
    _,headers=api(18081,'/api/app/observability-isolation/sql?marker='+marker,token=grant)
    sql_trace=headers.get('X-QF-Trace-Id') or headers.get('X-Qf-Trace-Id') or next((v for k,v in headers.items() if k.lower()=='x-qf-trace-id'),None)
    check('correlation header',bool(sql_trace))
    task_data,headers=api(18081,'/api/app/observability-isolation/tasks','POST',token=grant,csrf=csrf)
    task_trace=next(v for k,v in headers.items() if k.lower()=='x-qf-trace-id')
    wait_trace(sql_trace);wait_trace(task_trace)
    if args.restart:
        with (runtime/'verification-restart.log').open('w') as log:
            subprocess.run(['pwsh','-NoProfile','-File',str(ROOT/'scripts/start-observability-isolation.ps1'),'-Runtime',str(runtime)],cwd=ROOT,stdout=log,stderr=subprocess.STDOUT,check=True)
        check('both app instances restarted with persisted metadata',api(18082,'/api/app/analytics/trace-consent',token=grant)[0]['authorized'])
    api(18082,'/api/app/observability-isolation/tasks/'+task_data['id']+'/run','POST',csrf=csrf)
    until=time.monotonic()+60;detail=None
    while time.monotonic()<until:
        detail=api(18081,'/api/app/analytics/traces/'+task_trace)[0]
        if any(span['name']=='probe.worker' for span in detail['trace']['spans']):break
        time.sleep(.5)
    check('cross-instance worker attached to submitting trace',any(span['name']=='probe.worker' and span.get('instanceId')=='b' for span in detail['trace']['spans']))
    check('real parent-child span hierarchy',any(span['parentId'] and span['kind']=='SQL' for span in detail['trace']['spans']))
    raw=search({'query':{'terms':{'traceId':[sql_trace,task_trace]}},'size':1000})
    encoded=json.dumps(raw)
    check('no bound value or raw URL leaked',marker not in encoded)
    check('no events or process command line leaked','process@command_line' not in encoded and all(not item['_source'].get('events') for item in raw['hits']['hits']))
    first=api(18081,'/api/app/analytics/traces?size=1')[0]
    if first.get('cursor'):
        second=api(18081,'/api/app/analytics/traces?size=1&cursor='+urllib.parse.quote(first['cursor'],safe=''))[0]
        check('cursor pagination has distinct requests',first['traces'][0]['requestSpanId']!=second['traces'][0]['requestSpanId'])
    api(18082,'/api/app/analytics/trace-consent','DELETE',csrf=csrf)
    api(18081,'/api/app/analytics/traces/'+task_trace,expected=404)
    check('revoked grant invalid on other instance',not api(18081,'/api/app/analytics/trace-consent',token=grant)[0]['authorized'])
    _,late_headers=api(18081,'/api/app/observability-isolation/sql',token=grant)
    check('revoked request not linked',not any(k.lower()=='x-qf-trace-id' for k in late_headers))
    until=time.monotonic()+75
    while time.monotonic()<until:
        remaining=search({'query':{'terms':{'traceId':[sql_trace,task_trace]}},'size':0})['hits']['total']['value']
        if remaining==0:break
        time.sleep(1)
    check('physical cleanup of revoked fixture records',remaining==0)
    report['result']='PASS'
finally:
    (runtime/'verification.json').write_text(json.dumps(report,indent=2))
print('Verified',len(report['checks']),'checks; report:',runtime/'verification.json',flush=True)
