"""One read-only Summit sample; run on an existing node through read.py."""
import datetime
import hashlib
import json
import math
import os
import re
import subprocess
import urllib.error
import urllib.request
from pathlib import Path


def command(args, stdin=None, timeout=2):
    try:
        result = subprocess.run(args, input=stdin, stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, universal_newlines=True, timeout=timeout)
        if result.returncode == 0:
            return result.stdout.splitlines()
    except (OSError, subprocess.TimeoutExpired):
        pass
    return None


def cpu_ticks():
    try:
        with Path('/proc/stat').open() as stream:
            fields = [int(x) for x in stream.readline().split()[1:9]]
        return dict(total=sum(fields), idle=fields[3] + fields[4],
                    bootId=Path('/proc/sys/kernel/random/boot_id').read_text().strip())
    except (IndexError, OSError, ValueError):
        return None


def memory():
    try:
        pairs = dict(re.findall(r'^(MemTotal|MemAvailable):\s+(\d+)', Path('/proc/meminfo').read_text(), re.M))
        return dict(total=int(pairs['MemTotal']), available=int(pairs['MemAvailable']))
    except (KeyError, OSError, ValueError):
        return None


def local_http(url, discovery=False):
    try:
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(url, timeout=0.6) as reply:
            try:
                doc = json.loads(reply.read(65537).decode())
                if discovery:
                    ready = all(isinstance(doc.get(key),str) and doc[key].startswith(("https://","http://"))
                                for key in ("issuer","authorization_endpoint","token_endpoint","jwks_uri"))
                else:
                    ready = doc.get("status") == "UP"
                return reply.status, ready
            except (AttributeError, ValueError):
                return reply.status, False
    except urllib.error.HTTPError as error:
        return error.code, False
    except OSError:
        return None, None


CHANNEL_NAMES = frozenset("ace airwallex alb aliyun-review api-a api-b ark cdn dola email esa gemini google-login gpt kie-b kie-c kie-primary logto mysql native-login oss paypal qdrant qwen rabbitmq redis sms-cn sms-gb sms-international stripe wechat worker-b youtube".split())
METRIC_NAMES = frozenset("api_limit_rps app_provider_calls_1m available available_minor billed_yesterday_cn concurrency_limit connection_limit cost_today_utc create_limit_10s credit_balance daily_api_quota daily_limit daily_quota daily_upload_quota delivered_yesterday_cn http_429_5m http_attempts_5m input_tokens_today_utc memory_limit monthly_quota num_model_requests_today_utc occupied output_tokens_today_utc package_remaining prepaid_balance query_limit_rps quota_remaining request_limit_rps rpm send_limit_rps service_health storage_limit tenant_burst tenant_limit_rps tpm traffic_remaining".split())


def sample_time(value):
    if not isinstance(value,str):
        return None
    # The remote Python may predate datetime.fromisoformat().
    normalized = re.sub(r'([+-]\d\d):(\d\d)$',r'\1\2',value.replace('Z','+0000'))
    for fmt in ('%Y-%m-%dT%H:%M:%S.%f%z','%Y-%m-%dT%H:%M:%S%z'):
        try:
            return datetime.datetime.strptime(normalized,fmt)
        except ValueError:
            continue
    return None


def channel_metrics():
    def read_small(path):
        with Path(path).open('rb') as stream:
            data = stream.read(262145)
        if len(data) > 262144:
            raise ValueError('size')
        return json.loads(data.decode('utf-8'))

    try:
        config = read_small('/etc/qingfeng/channel-monitor.json')
        allowed = {}
        for entry in config['metrics']:
            channel = entry['channel']
            if config.get('onlineChannels', {}).get(channel, {}).get('state') != 'enabled':
                continue
            adapter = config.get('collectors', {}).get(entry.get('collector'), {}).get('adapter')
            source = 'manual' if not entry.get('collector') else 'prometheus' if adapter == 'prometheus' else 'vendor'
            spec = config.get('collectors',{}).get(entry.get('collector'))
            if entry.get('collector') and not spec:
                continue
            binding = hashlib.sha256(json.dumps(spec,sort_keys=True).encode()).hexdigest() if spec else None
            allowed[(channel,entry['metric'])] = (entry, source, binding)
        sample = read_small('/var/lib/qingfeng-monitor/channel-snapshot.json')
        result = []
        for item in sample['metrics']:
            channel, metric = item['channel'], item['metric']
            if (channel, metric) not in allowed or channel not in CHANNEL_NAMES or metric not in METRIC_NAMES:
                continue
            entry, source, binding = allowed[(channel,metric)]
            unit = entry['unit']
            if (item.get('collector') != entry.get('collector') or item.get('binding') != binding
                    or (binding and item.get('field') != entry.get('field',metric))):
                continue
            if not binding and (entry.get('value') != item.get('value') or
                                sample_time(entry.get('observedAt')) != sample_time(item.get('observedAt'))):
                continue
            if item.get('onlineState') != 'enabled' or item.get('source') != source or item.get('unit') != unit:
                continue
            if unit not in {'bytes','calls','connections','credits','messages','messages_per_second','requests',
                            'requests_per_minute','requests_per_second','status','tasks','tokens','tokens_per_minute',
                            'uploads','usd','usd_cents','eur','gbp','cny'}:
                continue
            value = item.get('value')
            if type(value) not in (float, int) or not math.isfinite(value):
                value = None
            stamp = item.get('observedAt')
            if not isinstance(stamp, str) or not re.fullmatch(r'\d{4}-\d\d-\d\dT[\d:.]+(?:Z|[+-]\d\d:\d\d)', stamp):
                stamp = None
            failed = item.get('collectionFailed')
            age = item.get('maxAgeSeconds')
            expected_age = entry.get('maxAgeSeconds',1800 if binding else 7*86400)
            instant = sample_time(stamp)
            if age != expected_age or type(age) is not int or not 30 <= age <= 31622400 or instant is None:
                continue
            age_seconds = (datetime.datetime.now(datetime.timezone.utc)-instant).total_seconds()
            if not 0 <= age_seconds <= age or failed is not False:
                value = None
            result.append(dict(channel=channel, metric=metric, source=source, unit=unit, value=value, observedAt=stamp,
                               collectionFailed=failed if isinstance(failed, bool) else None,
                               maxAgeSeconds=age if type(age) is int and 0 < age <= 31622400 else None))
        return result if len(result) <= 128 else None
    except (OSError, ValueError, KeyError, TypeError, OverflowError):
        return None


# Fixed aggregate projections only. LIMIT after grouping bounds the response size.
# MySQL cancels expensive scans; a failed section remains null, never a partial sum.
WINDOW = 'created_at >= UTC_TIMESTAMP() - INTERVAL 60 MINUTE'
MUSIC_RETRY = '(submit_attempts>1 OR archive_attempts>1 OR query_failures>0)'
QUERIES = {
    'occupancy': ('model count', """
        SELECT provider,COUNT(*) FROM generation_task
        WHERE (provider IN ('kie-suno','kie-suno:b','kie-suno:c','kie-suno-vocal-adjustment',
                            'kie-suno-vocal-adjustment:b','kie-suno-vocal-adjustment:c') AND
               (status IN ('SUBMITTING','RUNNING','SUBMISSION_UNKNOWN') OR
                (status='QUEUED' AND lease_token IS NOT NULL AND lease_until>UTC_TIMESTAMP(6)) OR
                (status='FAILED' AND last_error_code='CHECKING_CLOSED' AND provider_task_id IS NULL)))
           OR (provider='ace-music' AND (status IN ('SUBMITTING','RUNNING') OR
                (status='QUEUED' AND lease_until>UTC_TIMESTAMP(6)) OR
                (status='SUBMISSION_UNKNOWN' AND (provider_task_id IS NOT NULL OR
                 updated_at>UTC_TIMESTAMP(6)-INTERVAL 180 SECOND))))
        GROUP BY provider"""),
    'paymentManual': ('kind category count oldestSeconds', """
        SELECT status,CASE WHEN LOWER(event_type) LIKE '%refund%' THEN 'refund_event' ELSE 'other_event' END,
               COUNT(*),MAX(TIMESTAMPDIFF(SECOND,created_at,UTC_TIMESTAMP()))
        FROM payment_webhook_inbox WHERE status='MANUAL' GROUP BY status,2"""),
    'music': ('model state count avgSeconds retried error', """
        SELECT provider,status,COUNT(*),
          IF(status IN ('FAILED','SUCCEEDED','CANCELLED'),AVG(TIMESTAMPDIFF(MICROSECOND,created_at,updated_at))/1e6,NULL),
          SUM(""" + MUSIC_RETRY + """),last_error_code FROM generation_task WHERE """ + WINDOW + """
        GROUP BY provider,status,last_error_code"""),
    'lyrics': ('model state count avgSeconds retried error', """
        SELECT lane,state,COUNT(*),
          IF(state IN ('FAILED','UNKNOWN','SUCCEEDED'),AVG(TIMESTAMPDIFF(MICROSECOND,created_at,updated_at))/1e6,NULL),
          NULL,error_code FROM ai_capacity_job WHERE lane='LYRICS' AND """ + WINDOW + """
        GROUP BY lane,state,error_code"""),
    'tasks': ('model state count oldestSeconds retried', """
        SELECT CONVERT(provider USING utf8mb4) COLLATE utf8mb4_bin,CONVERT(status USING utf8mb4) COLLATE utf8mb4_bin,COUNT(*),MAX(TIMESTAMPDIFF(SECOND,created_at,UTC_TIMESTAMP())),SUM(""" + MUSIC_RETRY + """)
        FROM generation_task WHERE status IN ('QUEUED','SUBMITTING','RUNNING','SAVING','SUBMISSION_UNKNOWN')
        GROUP BY provider,status UNION ALL
        SELECT CONVERT(lane USING utf8mb4) COLLATE utf8mb4_bin,CONVERT(state USING utf8mb4) COLLATE utf8mb4_bin,COUNT(*),MAX(TIMESTAMPDIFF(SECOND,created_at,UTC_TIMESTAMP())),NULL
        FROM ai_capacity_job WHERE lane IN ('LYRICS','AGENT','COVER') AND state IN ('QUEUED','RUNNING','WAITING','SUSPENDED')
        GROUP BY lane,state"""),
    'modelCalls': ('provider model state httpStatus count avgSeconds retried', """
        SELECT provider,model_name,state,http_status,COUNT(*),
          AVG(TIMESTAMPDIFF(MICROSECOND,sent_at,resolved_at))/1e6,SUM(attempt>1)
        FROM summit_lyric_call WHERE sent_at>=UTC_TIMESTAMP()-INTERVAL 60 MINUTE
        GROUP BY provider,model_name,state,http_status"""),
    'musicRejectedRoutes': ('model state count avgSeconds error', '''SELECT error_code,'REJECTED',COUNT(*),NULL,'KIE_REJECTED' FROM generation_attempt
        WHERE phase='KIE_REJECTED' AND outcome='COMPLETED' AND ended_at>=UTC_TIMESTAMP()-INTERVAL 60 MINUTE
          AND error_code IN ('kie-suno','kie-suno:b','kie-suno:c') GROUP BY error_code'''),
    'modelPending': ('provider model count', '''SELECT provider,model_name,COUNT(*) FROM summit_lyric_call
        WHERE state='SENDING' AND provider IN ('openai','byteplus','ark') GROUP BY provider,model_name'''),
    'modelUsage': ('model period requests tokens', """
        SELECT account_scope,period_kind,requests,tokens FROM ai_capacity_model_usage
        WHERE account_scope IN ('openai','ark','byteplus') AND
         ((period_kind='MINUTE' AND period_start=DATE_FORMAT(UTC_TIMESTAMP(),'%Y-%m-%d %H:%i:00'))
          OR (period_kind='DAY' AND period_start=UTC_DATE()))"""),
    'payments': ('kind count amount unit', """
        SELECT status,COUNT(*),SUM(amount),currency FROM payment_order WHERE """ + WINDOW + """
        GROUP BY status,currency"""),
    'credits': ('kind count amount unit', """
        SELECT entry_type,COUNT(*),SUM(amount),'credits' FROM credit_ledger WHERE """ + WINDOW + """
        GROUP BY entry_type"""),
    'refunds': ('kind count amount unit', """
        SELECT 'recorded',COUNT(*),SUM(r.amount_minor),CONCAT(r.currency,'_minor')
        FROM p0_credit_native_identity i JOIN p0_credit_refund r ON r.provider=i.provider AND r.merchant=i.merchant
          AND r.environment=i.environment AND r.external_id=i.resource_id
        WHERE i.kind='REFUND_BINDING' AND i.created_at>=UTC_TIMESTAMP()-INTERVAL 60 MINUTE GROUP BY r.currency
        UNION ALL SELECT CONCAT('terminal_',terminal_status),COUNT(*),SUM(amount_minor),CONCAT(currency,'_minor')
        FROM p0_credit_refund_terminal WHERE """ + WINDOW + """ GROUP BY terminal_status,currency
        UNION ALL SELECT 'funds_return',COUNT(*),SUM(amount_minor),CONCAT(currency,'_minor')
        FROM p0_credit_refund_return WHERE """ + WINDOW + """ GROUP BY currency"""),
    'paymentInbox': ('kind count amount unit', """
        SELECT status,COUNT(*),NULL,NULL FROM payment_webhook_inbox WHERE """ + WINDOW + """ GROUP BY status"""),
}


FIRST_DISPATCH = 'qingfeng.generation.kie-first-overflow-enabled'


def occupancy_query(strict):
    query = QUERIES['occupancy'][1]
    if strict:
        start = query.index("OR (provider='ace-music'")
        # In first-dispatch mode the repository counts ACE via accountLoad as well.
        return query[:start].replace("'kie-suno','kie-suno:b'", "'ace-music','kie-suno','kie-suno:b'") + ' GROUP BY provider'
    return query


def db_report(node, strict=None):
    base = '/data/qf-singer-final-20261202-' + node.lower()
    client = [base + '/pkg/usr/bin/mysql', '--defaults-file=' + base + '/admin/my.cnf',
              '--protocol=SOCKET', '--socket=' + base + '/run/mysql.sock', '--connect-timeout=1',
              '--batch', '--skip-column-names', 'qingfeng_music']
    statements = ["SET SESSION MAX_EXECUTION_TIME=250", "SET SESSION time_zone='+00:00'",
                  "START TRANSACTION READ ONLY", "SHOW GLOBAL STATUS WHERE Variable_name IN ('Threads_running','Threads_connected')",
                  "SELECT 'META',@@max_connections,@@global.read_only,@@global.super_read_only"]
    if node == 'B':
        statements.append("SELECT 'OLD',entry_type,COUNT(*),SUM(amount) FROM credit_ledger WHERE created_at>=UTC_TIMESTAMP()-INTERVAL 5 MINUTE GROUP BY entry_type")
    statements.append("COMMIT")
    raw = command(client, ';\n'.join(statements) + ';\n')
    health = dict.fromkeys(('threadsRunning','threadsConnected','maxConnections','readOnly','replicaIo','replicaSql','lagSeconds'))
    old = None
    replica = False
    if raw is not None:
        old = []
        for line in raw:
            cols = line.split('\t')
            if cols[0] == 'Threads_running':
                old.insert(0, line)
                health['threadsRunning'] = int(cols[1])
            elif cols[0] == 'Threads_connected':
                health['threadsConnected'] = int(cols[1])
            elif cols[0] == 'OLD':
                old.append('\t'.join(cols[1:]))
            elif cols[0] == 'META':
                health.update(maxConnections=int(cols[1]), readOnly=cols[2]=='1')
                replica = cols[2:] == ['1','1']
    metrics = None
    if node == 'B':
        status = command([arg for arg in client if arg != '--skip-column-names'] + ['--vertical', '-e', 'SHOW REPLICA STATUS'])
        if status:
            fields = {k.strip(): v.strip() for line in status if ':' in line for k,v in [line.split(':',1)]}
            health.update(replicaIo=fields.get('Replica_IO_Running'), replicaSql=fields.get('Replica_SQL_Running'))
            lag = fields.get('Seconds_Behind_Source','')
            health['lagSeconds'] = int(lag) if lag.isdigit() else None
        metrics = dict.fromkeys(QUERIES)
        metrics['windowMinutes'] = 60
        if replica:
            # One process/connection for all cohorts. A SELECT error emits no JSON row for that query.
            batch = ["SET SESSION MAX_EXECUTION_TIME=200", "SET SESSION MAX_JOIN_SIZE=120000",
                     "SET SESSION time_zone='+00:00'", "START TRANSACTION READ ONLY"]
            for key,(columns,query) in QUERIES.items():
                if key == 'occupancy':
                    if strict is None:
                        continue
                    query = occupancy_query(strict)
                names = columns.split()
                aliases = ','.join('col'+str(i) for i in range(len(names)))
                batch.append("SELECT '"+key+"',COALESCE(JSON_ARRAYAGG(JSON_ARRAY("+aliases+")),JSON_ARRAY()) "
                             +"FROM ("+query+" LIMIT 65) grouped("+aliases+") HAVING @@global.super_read_only=1")
            batch.append('COMMIT')
            rows = command(client + ['--force'], ';\n'.join(batch)+';\n', timeout=3)
            for line in rows or ():
                key, data = line.split('\t',1)
                values = json.loads(data)
                if len(values) <= 64:
                    metrics[key] = [dict(zip(QUERIES[key][0].split(),row)) for row in values]
    if metrics is not None:
        metrics['musicAttempts'] = None  # Generic attempt records do not persist the routed provider.
        metrics['manualBacklog'] = metrics['paymentManual']
        metrics['ledgerChecks'] = None  # Full-ledger reconciliation is not a 10-second replica probe.
    return health, old, metrics


LIMIT_KEYS = {'qingfeng.generation.' + key for key in
              ('ace-max-in-flight','max-in-flight','kie-max-in-flight-per-account')}
LIMIT_KEYS.update('qingfeng.providers.kie.rate-limit.' + key for key in
                  ('creates-per-ten-seconds','reads-per-second'))
LIMIT_KEYS.update('qingfeng.ai.capacity.text.' + vendor + '.' + key
                  for vendor in ('openai','byteplus','ark') for key in ('rpm','tpm','daily-tokens','daily-requests'))


def worker_limits(pid):
    if not pid.isdigit() or int(pid) < 2:
        return None
    proc = Path('/proc') / pid
    try:
        args = (proc/'cmdline').read_bytes().decode(errors='replace').split(chr(0))
        env = dict(x.split('=',1) for x in (proc/'environ').read_bytes().decode(errors='replace').split(chr(0)) if '=' in x)
        cli = dict(arg[2:].split('=',1) for arg in args if arg.startswith(('--','-D')) and '=' in arg)
        conf = {}
        for key in ('spring.config.location','spring.config.additional-location','spring.config.import'):
            for loc in cli.get(key,env.get(key.upper().replace('.','_').replace('-','_'),'')).split(','):
                path = Path(re.sub('^(?:optional:)?(?:file:)?','',loc.strip()))
                if not path.is_absolute() or len(path.parts)<2 or path.parts[1] not in ('etc','data','run','opt','srv'):
                    continue
                files = [path/('application'+suffix+'.properties') for suffix in ('','-mysql','-worker','-mysql-worker')] if path.is_dir() else [path]
                for file in files:
                    if file.suffix!='.properties' or not file.is_file() or file.stat().st_size>524288:
                        continue
                    for line in file.read_text(errors='replace').splitlines():
                        match = re.fullmatch(r'\s*([\w.-]+)\s*[:=]\s*(.*?)\s*',line)
                        if match and (match[1] in LIMIT_KEYS or match[1]==FIRST_DISPATCH):
                            conf[match[1]] = match[2]
        result = {}
        for key in LIMIT_KEYS | {FIRST_DISPATCH}:
            alias = key.upper().replace('.','_')
            value = cli.get(key,env.get(alias.replace('-',''),env.get(alias.replace('-','_'),conf.get(key,''))))
            value = re.sub(r'\$\{([\w.-]+)(?::([^}]*))?\}',lambda m:env.get(m[1],m[2] or ''),value)
            if key==FIRST_DISPATCH and value.lower() in ('true','false'):
                result[key] = int(value.lower()=='true')
            elif key!=FIRST_DISPATCH and re.fullmatch('-?[0-9]{1,12}',value):
                result[key] = int(value)
        return result
    except (OSError, ValueError):
        return None


def redis_persistence():
    try:
        text = Path('/etc/qf-singer-login-gray-redis/redis.conf').read_text()
        fields = {}
        for key,pattern in [('appendonly','yes|no'),('appendfsync','always|everysec|no')]:
            matches = re.findall(r'(?m)^\s*'+key+r'\s+('+pattern+r')\s*(?:#.*)?$',text)
            fields[key] = matches[-1] if matches else None
        return fields
    except OSError:
        return None


def main():
    node = os.environ['QF_NODE']
    if node not in ('A','B'):
        raise ValueError('unexpected node')
    units = {}
    for key,unit in [('api','api-prod'),('worker','worker-prod'),('redis','login-gray-redis')]:
        rows = command(['systemctl','show','-p','ActiveState','--value','qf-singer-'+unit+'.service'])
        units[key] = rows[0] if rows else None
    api, ready = local_http('http://127.0.0.1:28080/actuator/health')
    logto, discovery = local_http('http://127.0.0.1:13001/oidc/.well-known/openid-configuration', True)
    probes = dict(api=api,logto=logto,apiReady=ready,logtoDiscovery=discovery)
    limits = None
    if node=='B' and units['worker']=='active':
        pid = command(['systemctl','show','-p','MainPID','--value','qf-singer-worker-prod.service'])
        limits = worker_limits(pid[0]) if pid else None
    strict = limits.pop(FIRST_DISPATCH,None) if limits is not None else None
    mysql, old, business = db_report(node,strict)
    system = dict(cpuTicks=cpu_ticks(), memKiB=memory(), units=units, probes=probes, mysql=mysql)
    if node=='A':
        restart = command(['systemctl','show','-p','Restart','--value','qf-singer-login-gray-redis.service'])
        system['redis'] = dict(restart=restart[0] if restart else None, persistence=redis_persistence())
    role = units['worker' if node=='B' else 'redis']
    auth = None
    if callable(globals().get('auth_metrics')):
        try:
            auth = auth_metrics()
        except Exception:
            pass
    print(json.dumps(dict(utc=datetime.datetime.now(datetime.timezone.utc).isoformat(),node=node,
                          load=Path('/proc/loadavg').read_text().split()[0],dbAndSelectedJobStates=old,
                          api=['active'] if units['api']=='active' else None,role=['active'] if role=='active' else None,
                          jobStateSource='B.businessMetrics.tasks',monitorLimits=limits,systemMetrics=system,businessMetrics=business,channelMetrics=channel_metrics(),authMetrics=auth),
                     separators=(',',':'),allow_nan=False))


if __name__ == '__main__':
    main()
