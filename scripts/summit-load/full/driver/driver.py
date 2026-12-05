"""File-only B delivery: default PLAN. C owns every process, resource window and independent score.

Actual requests only; a lost POST acknowledgement is UNKNOWN, never an invitation to resend.
No database, supplier SDK, real account creation, funding or initialization is implemented here.
"""
import argparse
import asyncio
import base64
import collections
import concurrent.futures
import csv
import datetime as dt
import hashlib
import http.client
from http.cookies import SimpleCookie
import importlib.metadata
import json
import os
from pathlib import Path
import re
import socket
import ssl
import sys
import threading
import time
from urllib.parse import urlsplit
import uuid
import zipfile

WINDOW = 300
PER_WINDOW = 1100
READERS = 5000
TAIL = 480
DEPENDENCIES = {'playwright': '1.64.1', 'cryptography': '50.0.2'}
PLAYER_SHA256 = '028820d7b5f5be6378c3b1fcb2dafce41e1362e495a60c4ad9f9a8d69bba3397'
UUID_RE = re.compile(r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$')
MARKER_RE = re.compile(r'^SUMMITC-[0-9a-f]{32}$')
STAMP = lambda: dt.datetime.now(dt.timezone.utc).isoformat(timespec='milliseconds')


class StopRun(RuntimeError):
    pass


def need(condition, code):
    if not condition:
        raise StopRun(code)


def sha_file(path):
    h = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def sha_bytes(value):
    return hashlib.sha256(value).hexdigest()


def canonical(value):
    return json.dumps(value, ensure_ascii=False, separators=(',', ':'), sort_keys=True).encode('utf-8')


def local_path(value, exists=True):
    need(isinstance(value, str), 'LOCAL_PATH_REQUIRED')
    path = Path(value)
    need(path.is_absolute() and path.drive.lower() == 'd:', 'D_DRIVE_REQUIRED')
    need('..' not in path.parts, 'PATH_TRAVERSAL_REJECTED')
    if exists:
        need(path.exists() and path.resolve() == path.absolute(), 'EXISTING_NON_REPARSE_PATH_REQUIRED')
    return path


def reference(value, tool=False):
    need(isinstance(value, dict) and set(value) == {'path', 'sha256'}, 'EXACT_PATH_SHA_REFERENCE_REQUIRED')
    if tool:
        path = Path(value['path'])
        need(path.is_absolute() and path.drive.lower() in ('c:', 'd:') and '..' not in path.parts,
             'LOCAL_PINNED_CHROMIUM_TOOL_REQUIRED')
    else:
        local_path(value['path'], exists=False)
    need(bool(re.fullmatch('[0-9a-f]{64}', value['sha256'])), 'SHA256_REQUIRED')
    return value


def verified_ref(value, tool=False):
    reference(value, tool=tool)
    path = Path(value['path']) if tool else local_path(value['path'])
    need(path.exists() and path.resolve() == path.absolute(), 'EXISTING_NON_REPARSE_PINNED_FILE_REQUIRED')
    need(path.is_file() and sha_file(path) == value['sha256'], 'EXTERNAL_FILE_PIN_MISMATCH')
    return path


def read_json(path):
    try:
        return json.loads(Path(path).read_text(encoding='utf-8-sig'))
    except (ValueError, UnicodeError):
        raise StopRun('INVALID_JSON_INPUT') from None


def api_origin(value):
    need(isinstance(value, str), 'API_ORIGIN_REQUIRED')
    parsed = urlsplit(value)
    need(parsed.scheme == 'http' and parsed.hostname == '127.0.0.1'
         and parsed.port is not None and 49152 <= parsed.port <= 65535
         and not parsed.path and not parsed.query and not parsed.fragment and not parsed.username
         and value == f'http://127.0.0.1:{parsed.port}', 'ONLY_EXACT_LOOPBACK_HIGH_PORT_APIS')
    return value


def safe_code(value):
    return value if isinstance(value, str) and re.fullmatch('[A-Za-z0-9_]{1,90}', value) else ''


def failure_name(error):
    return str(error) if isinstance(error, StopRun) else type(error).__name__


def public_config(path, pin):
    need(re.fullmatch('[0-9a-f]{64}', pin) is not None, 'CONFIG_SHA_REQUIRED')
    path = local_path(str(path))
    need(sha_file(path) == pin, 'CONFIG_PIN_MISMATCH')
    cfg = read_json(path)
    need(cfg.get('format') == 'qf-summit-b-load-driver-v2', 'CONFIG_FORMAT')
    need(re.fullmatch('[a-f0-9]{40}', cfg.get('candidateCommit', '')) is not None, 'CANDIDATE_PIN_REQUIRED')
    need(type(cfg.get('readRps')) is int and 500 <= cfg['readRps'] <= 600, 'BOUNDED_READ_RPS')
    need(local_path(cfg['workRoot']).is_dir(), 'D_WORK_ROOT_REQUIRED')
    need(isinstance(cfg.get('runId'), str) and re.fullmatch('[A-Za-z0-9_-]{8,100}', cfg['runId'])
         and cfg['runId'] != '20261204T145800Z-3bc1204', 'FRESH_RUN_ID_REQUIRED')
    need(cfg.get('scenario') in ('application-ceiling', 'supplier90s'), 'SEPARATE_SCENARIO_REQUIRED')
    need(len(cfg.get('apiOrigins', [])) == 2, 'TWO_API_ORIGINS_REQUIRED')
    cfg['apiOrigins'] = [api_origin(x) for x in cfg['apiOrigins']]
    need(len(set(cfg['apiOrigins'])) == 2, 'DISTINCT_APIS_REQUIRED')
    media_origins = [cfg['media'][name] for name in ('origin', 'negativeTlsOrigin')]
    for origin in media_origins:
        parts = urlsplit(origin)
        need(parts.port is not None and 49152 <= parts.port <= 65535
             and origin == f'https://127.0.0.1:{parts.port}', 'PINNED_LOOPBACK_MEDIA_ORIGIN_REQUIRED')
    need(len({urlsplit(origin).port for origin in [*cfg['apiOrigins'], *media_origins]}) == 4,
         'DISTINCT_API_AND_MEDIA_PORTS')
    need(cfg.get('browserTlsValidation') == 'PINNED_SYNTHETIC_LEAF_EXCEPTION', 'EXPLICIT_BROWSER_TLS_EXCEPTION_REQUIRED')
    for item in ('finalJar', 'initializationReceipt', 'readinessReceipt', 'population'):
        reference(cfg[item])
    for item in ('ca', 'leaf', 'negativeLeaf'):
        reference(cfg['media'][item])
    reference(cfg['chromium'], tool=True)
    need(len(base64.b64decode(cfg['media']['leafSpkiSha256Base64'], validate=True)) == 32, 'UNIQUE_LEAF_SPKI_REQUIRED')
    parsed = dt.datetime.fromisoformat(cfg['startUtc'].replace('Z', '+00:00'))
    need(parsed.utcoffset() == dt.timedelta(0), 'UTC_START_REQUIRED')
    need(type(cfg.get('preheatSeconds')) is int and 5 <= cfg['preheatSeconds'] <= 300, 'BOUNDED_PREHEAT_SECONDS')
    need(cfg.get('expectedQuoteTotal') == 5, 'DECLARED_FIVE_CREDIT_QUOTE_REQUIRED')
    need(type(cfg.get('pollSeconds', 2)) in (int, float) and 1 <= cfg.get('pollSeconds', 2) <= 15, 'BOUNDED_HTTP_POLL_INTERVAL')
    need(type(cfg.get('browserActors', 8)) is int and 2 <= cfg.get('browserActors', 8) <= 12
         and cfg.get('browserActors', 8) % 2 == 0, 'EVEN_BOUNDED_BROWSER_ACTORS')
    need(type(cfg.get('maxAudioBytes', 1048576)) is int and 16384 <= cfg.get('maxAudioBytes', 1048576) <= 2097152,
         'BOUNDED_SYNTHETIC_AUDIO_SIZE')
    return cfg


def plan(cfg):
    windows = 3 if cfg['scenario'] == 'application-ceiling' else 1
    return {'format': 'qf-summit-b-load-plan-v1', 'runId': cfg['runId'], 'candidateCommit': cfg['candidateCommit'],
            'scenario': cfg['scenario'], 'clockWindows': windows, 'windowSeconds': WINDOW,
            'formalRequests': windows * PER_WINDOW, 'perWindow': PER_WINDOW,
            'backgroundReadAttemptsPerSecond': cfg['readRps'], 'existingReaderSessionsRequired': READERS,
            'tailSeconds': TAIL, 'apiOrigins': cfg['apiOrigins'], 'mediaOrigin': cfg['media']['origin'],
            'browserTlsValidation': cfg['browserTlsValidation'], 'criteriaOwner': 'C_INDEPENDENT_SCORER',
            'clockWindow1000FirstPlayCriterionApplies': cfg['scenario'] == 'application-ceiling',
            'postsAutomaticallyRetried': False, 'sessionPopulationRead': False,
            'processesStarted': 0, 'connectionsOpened': 0, 'productionOrDatabaseAccess': False}


class Evidence:
    REQUESTS = ('event_id', 'request_id', 'cohort', 'stage', 'method', 'api_index', 'path', 'started_at',
                'finished_at', 'started_mono_ns', 'finished_mono_ns', 'status', 'code', 'response_bytes', 'error',
                'connection_reused', 'connection_idle_evicted', 'transport_error')
    ORDERS = ('request_id', 'creator_id', 'cohort', 'scheduled_at', 'submitted_at', 'accepted_at', 'work_id',
              'order_id', 'quote_id', 'task_id', 'provider', 'state', 'error_code', 'played_at', 'api_index', 'marker')
    READS = ('index', 'window', 'creator_id', 'api_index', 'scheduled_at', 'started_at', 'finished_at',
             'dispatch_lag_ms', 'status', 'code', 'error')
    PLAYS = ('request_id', 'order_id', 'creator_id', 'cohort', 'played_at', 'api_index', 'task_id', 'provider',
             'available_tracks', 'asset_id', 'sha256', 'bytes_received', 'http_status', 'media_time', 'content_type',
             'final_redirect_url_sha256', 'browser_tls_validation')

    def __init__(self, directory):
        # The parent registers this object before __init__. Register handles immediately on open,
        # before CSV writer/header setup can fail, so partial initialization is still collectable.
        self.lock = threading.RLock()
        self.handles = {}
        self.writers = {}
        self.post_intents = set()
        self.counts = collections.Counter()
        self.root = local_path(str(directory))
        need(self.root.is_dir() and not any(self.root.iterdir()), 'EMPTY_C_PRIVATE_OUTPUT_DIRECTORY_REQUIRED')
        for name, columns in [('requests.csv', self.REQUESTS), ('reads.csv', self.READS), ('plays.csv', self.PLAYS)]:
            self.setup_phase = 'OPEN_'+name
            handle = (self.root/name).open('x', encoding='utf-8', newline='')
            self.handles[name] = handle
            writer = csv.DictWriter(handle, fieldnames=columns, extrasaction='ignore'); writer.writeheader()
            self.writers[name] = writer
        for name in ('post-journal.jsonl', 'order-events.jsonl', 'browser-events.jsonl', 'media-redirects.private.jsonl'):
            self.setup_phase = 'OPEN_'+name
            self.handles[name] = (self.root/name).open('x', encoding='utf-8')
        self.setup_phase = 'COMPLETE'

    def row(self, name, item):
        with self.lock:
            self.writers[name].writerow(item)
            self.counts[name] += 1
            if self.counts[name] % 100 == 0:
                self.handles[name].flush()

    def event(self, name, item, durable=False):
        with self.lock:
            handle = self.handles[name]
            handle.write(json.dumps(item, ensure_ascii=False, separators=(',', ':'))+'\n')
            handle.flush()
            if durable:
                os.fsync(handle.fileno())

    def intent(self, request_id, stage, api_index, path, body):
        with self.lock:
            key = (request_id, stage)
            need(key not in self.post_intents, 'DUPLICATE_POST_INTENT_REJECTED')
            self.post_intents.add(key)
            self.event('post-journal.jsonl', {'event': 'POST_INTENT', 'at': STAMP(), 'request_id': request_id,
                       'stage': stage, 'api_index': api_index, 'path': path, 'body_sha256': sha_bytes(body)}, durable=True)

    def snapshot(self, name, value):
        with self.lock:
            target = self.root/name
            tmp = target.with_suffix(target.suffix+'.tmp')
            tmp.write_bytes(canonical(value))
            tmp.replace(target)

    def orders(self, rows):
        with self.lock:
            tmp = self.root/'orders.csv.tmp'
            with tmp.open('w', encoding='utf-8', newline='') as handle:
                writer = csv.DictWriter(handle, fieldnames=self.ORDERS, extrasaction='ignore')
                writer.writeheader(); writer.writerows(rows)
            tmp.replace(self.root/'orders.csv')

    def close(self):
        errors = []
        for name, stream in getattr(self, 'handles', {}).items():
            try:
                stream.flush()
            except BaseException as error:
                errors.append(name+':flush:'+type(error).__name__)
            finally:
                try:
                    stream.close()
                except BaseException as error:
                    errors.append(name+':close:'+type(error).__name__)
        return errors


class Http:
    """Explicit connections: no environment proxy, redirects or retry adapter exists."""
    def __init__(self, cfg, evidence, context, spki_function, stopping):
        self.cfg, self.evidence, self.context, self.spki = cfg, evidence, context, spki_function
        self.stopping = stopping
        self.local = threading.local()
        self.connections = []
        self.lock = threading.Lock()

    def request(self, api_index, method, path, *, actor=None, csrf=None, cookies=None, payload=None,
                confirmation=None, request_id='', cohort='', stage='', log=True):
        need(api_index in (0, 1) and method in ('GET', 'POST'), 'EXACT_API_METHOD_REQUIRED')
        need(path.startswith('/') and not path.startswith('//') and '\r' not in path and '\n' not in path,
             'RELATIVE_API_PATH_REQUIRED')
        url = urlsplit(self.cfg['apiOrigins'][api_index])
        ports = getattr(self.local, 'ports', None)
        if ports is None:
            ports = self.local.ports = {}
            self.local.last_used = {}
        last_used = self.local.last_used
        connection = ports.get(api_index)
        idle_evicted = connection is not None and time.monotonic()-last_used.get(api_index, float('-inf')) >= 5.0
        if idle_evicted:
            connection.close(); ports.pop(api_index, None); last_used.pop(api_index, None)
            connection = None
        reused = connection is not None
        if connection is None:
            connection = ports[api_index] = http.client.HTTPConnection('127.0.0.1', url.port, timeout=8)
            with self.lock:
                self.connections.append(connection)
        headers = {'Accept': 'application/json', 'User-Agent': 'QF-Synthetic-Isolated-Driver/1'}
        jar = {} if cookies is None else dict(cookies)
        if actor is not None:
            jar['QF_SESSION'] = actor['session']
        if jar:
            headers['Cookie'] = '; '.join(k+'='+v for k, v in jar.items())
        if csrf:
            headers['X-XSRF-TOKEN'] = csrf
        if confirmation:
            headers['X-Creation-Confirmation'] = confirmation
        body = None if payload is None else canonical(payload)
        if body is not None:
            headers['Content-Type'] = 'application/json'
        if method == 'POST':
            need(not self.stopping(), 'STOPPING_NO_NEW_POST_INTENT')
            self.evidence.intent(request_id, stage, api_index, path, body or b'')
        started, mono = STAMP(), time.monotonic_ns()
        result = {'status': 0, 'data': None, 'cookies': {}, 'error': '', 'code': '',
                  'connection_reused': reused, 'connection_idle_evicted': idle_evicted, 'transport_error': False}
        try:
            need(not self.stopping(), 'STOPPING_NO_NEW_HTTP_REQUEST')
            connection.request(method, path, body=body, headers=headers)
            response = connection.getresponse()
            raw = response.read(2097153)
            need(len(raw) <= 2097152, 'API_RESPONSE_TOO_LARGE')
            result['status'] = response.status
            try:
                result['data'] = json.loads(raw) if raw else None
            except (ValueError, UnicodeError):
                result['error'] = 'NON_JSON_RESPONSE'
            if isinstance(result['data'], dict):
                result['code'] = safe_code(result['data'].get('code'))
            for name, value in response.getheaders():
                if name.lower() == 'set-cookie':
                    parsed = SimpleCookie(); parsed.load(value)
                    for key, cookie in parsed.items():
                        if key in ('XSRF-TOKEN', 'QF_SESSION'):
                            need(re.fullmatch(r'[A-Za-z0-9._~+/=%-]{0,2048}', cookie.value), 'INVALID_COOKIE_RESPONSE')
                            result['cookies'][key] = cookie.value
            result['response_bytes'] = len(raw)
        except Exception as error:
            connection.close(); ports.pop(api_index, None); last_used.pop(api_index, None)
            result['error'] = failure_name(error)
            result['transport_error'] = isinstance(error, (OSError, http.client.HTTPException))
            # Even if response headers arrived, unparsed/truncated POST body is not an accepted order.
            if method == 'POST' or result['transport_error']:
                result['status'] = 0
        finally:
            if ports.get(api_index) is connection:
                last_used[api_index] = time.monotonic()
            result.update(started_at=started, finished_at=STAMP(), started_mono_ns=mono,
                          finished_mono_ns=time.monotonic_ns())
            if log:
                self.evidence.row('requests.csv', dict(result, event_id=uuid.uuid4().hex, request_id=request_id,
                                  cohort=cohort, stage=stage, method=method, api_index=api_index, path=path))
            if method == 'POST':
                self.evidence.event('post-journal.jsonl', {'event': 'POST_RESULT', 'request_id': request_id,
                    'stage': stage, 'at': result['finished_at'], 'status': result['status'], 'code': result['code'],
                    'error': result['error'], 'outcome': 'UNKNOWN' if result['status'] == 0 else 'HTTP_OBSERVED'}, durable=True)
        return result

    def strict_media(self, url, expected_spki=None, cap=2097152, range_end=None):
        parsed = urlsplit(url)
        origin = f'{parsed.scheme}://{parsed.hostname}:{parsed.port}'
        need(origin in (self.cfg['media']['origin'], self.cfg['media']['negativeTlsOrigin']) and parsed.hostname == '127.0.0.1'
             and not parsed.username and not parsed.fragment, 'MEDIA_REDIRECT_OUTSIDE_ALLOWLIST')
        path = parsed.path or '/'
        if parsed.query:
            path += '?'+parsed.query
        headers = {} if range_end is None else {'Range': f'bytes=0-{range_end}'}
        connection = http.client.HTTPSConnection('127.0.0.1', parsed.port, timeout=8, context=self.context)
        try:
            connection.request('GET', path, headers=headers)
            need(connection.sock is not None, 'TLS_SOCKET_REQUIRED')
            observed = self.spki(connection.sock.getpeercert(binary_form=True))
            if expected_spki is not None:
                need(observed == expected_spki, 'MEDIA_LEAF_SPKI_MISMATCH')
            response = connection.getresponse()
            body = response.read(cap+1)
            need(len(body) <= cap, 'MEDIA_RESPONSE_TOO_LARGE')
            return response.status, {k.lower(): v for k, v in response.getheaders()}, body, observed
        finally:
            connection.close()

    def audio(self, actor, row, asset):
        app = self.cfg['apiOrigins'][row['api_index']]
        path = '/api/app/works/'+row['work_id']+'/audio/'+asset['id']
        parsed = urlsplit(app)
        connection = http.client.HTTPConnection('127.0.0.1', parsed.port, timeout=8)
        try:
            connection.request('GET', path, headers={'Cookie': 'QF_SESSION='+actor['session'],
                               'Range': f"bytes=0-{asset['byteSize']-1}"})
            response = connection.getresponse()
            response.read(4096)
            need(response.status == 302, 'SIGNED_CDN_302_REQUIRED_NO_ORIGIN_FALLBACK')
            location = response.getheader('Location')
            need(isinstance(location, str), 'SIGNED_LOCATION_REQUIRED')
        finally:
            connection.close()
        parsed = urlsplit(location)
        need(parsed.scheme == 'https' and parsed.hostname == '127.0.0.1'
             and parsed.port == urlsplit(self.cfg['media']['origin']).port
             and not parsed.username and not parsed.fragment and bool(parsed.query), 'SIGNED_CDN_LOCATION_CONTRACT')
        status, headers, body, observed = self.strict_media(location, self.cfg['media']['leafSpkiSha256Base64'],
                cap=self.cfg.get('maxAudioBytes', 1048576), range_end=asset['byteSize']-1)
        size = asset['byteSize']
        need(status == 206 and headers.get('content-range') == f'bytes 0-{size-1}/{size}', 'FULL_FIXTURE_RANGE_REQUIRED')
        need(headers.get('content-type', '').startswith('audio/') and len(body) == size, 'AUDIO_SIZE_AND_TYPE')
        need(sha_bytes(body) == asset['sha256'], 'AUTHORIZED_ARCHIVE_SHA_MISMATCH')
        self.evidence.event('media-redirects.private.jsonl', {'at': STAMP(), 'request_id': row['request_id'],
                    'asset_id': asset['id'], 'source': 'PYTHON_STRICT_CA_HOST_AND_LEAF_SPKI',
                    'application_url': app+path, 'final_redirect_url': location, 'status': status,
                    'bytes': len(body), 'sha256': sha_bytes(body), 'leaf_spki': observed})
        return {'asset': asset, 'application_url': app+path, 'signed_url': location,
                'signed_path': parsed.path, 'range_sha256': sha_bytes(body)}

    def close(self):
        errors = []
        for connection in self.connections:
            try:
                connection.close()
            except BaseException as error:
                errors.append(type(error).__name__)
        return errors


def input_population(cfg):
    path = verified_ref(cfg['population']); data = read_json(path)
    need(data.get('format') == 'qf-summit-b-load-population-v1' and data.get('runId') == cfg['runId']
         and data.get('candidateCommit') == cfg['candidateCommit'], 'POPULATION_PROVENANCE')
    readers = data.get('readers', [])
    need(len(readers) == READERS, 'FIVE_THOUSAND_EXISTING_SESSIONS_REQUIRED')
    people, tokens = {}, set()
    for person in readers:
        need(isinstance(person, dict) and set(person) == {'creatorId', 'session', 'initialBalance'}, 'READER_SCHEMA')
        owner = person['creatorId']; token = person['session']
        need(isinstance(owner, str) and UUID_RE.fullmatch(owner) and owner not in people, 'UNIQUE_CREATOR_REQUIRED')
        need(isinstance(token, str) and re.fullmatch(r'[A-Za-z0-9._~+/=-]{16,512}', token)
             and token not in tokens, 'UNIQUE_SAFE_SYNTHETIC_SESSION_REQUIRED')
        need(type(person['initialBalance']) is int and person['initialBalance'] >= 0, 'INITIAL_BALANCE_REQUIRED')
        people[owner] = person; tokens.add(token)
    expected = PER_WINDOW*(3 if cfg['scenario'] == 'application-ceiling' else 1)
    formal, warm = data.get('formal', []), data.get('preheat', [])
    need(len(formal) == expected and 2 <= len(warm) <= 500, 'FORMAL_AND_SEPARATE_PREHEAT_COUNTS')
    owners, keys, drafts, markers = set(), set(), set(), set()
    for cohort, items in [('formal', formal), ('preheat', warm)]:
        for item in items:
            need(isinstance(item, dict) and set(item) == {'creatorId', 'requestId', 'draftKey', 'marker'}, 'ASSIGNMENT_SCHEMA')
            owner, key, draft, marker = (item[n] for n in ('creatorId', 'requestId', 'draftKey', 'marker'))
            need(owner in people and owner not in owners, 'CREATORS_DISTINCT_ACROSS_FORMAL_AND_PREHEAT')
            need(people[owner]['initialBalance'] >= cfg['expectedQuoteTotal'], 'EXTERNALLY_FUNDED_CREATOR_REQUIRED')
            need(isinstance(key, str) and UUID_RE.fullmatch(key) and key not in keys, 'UNIQUE_REQUEST_ID')
            need(isinstance(draft, str) and UUID_RE.fullmatch(draft) and draft not in drafts, 'UNIQUE_DRAFT_KEY')
            need(isinstance(marker, str) and MARKER_RE.fullmatch(marker) and marker not in markers, 'UNIQUE_SUMMITC_MARKER')
            owners.add(owner); keys.add(key); drafts.add(draft); markers.add(marker)
    return people, formal, warm


def public_receipts(cfg):
    jar = verified_ref(cfg['finalJar'])
    with zipfile.ZipFile(jar) as archive:
        need(archive.read('BOOT-INF/classes/release-commit.txt').decode().strip() == cfg['candidateCommit'], 'FINAL_JAR_RELEASE_PIN')
    init = read_json(verified_ref(cfg['initializationReceipt']))
    need(init.get('format') == 'qf-summit-load-initialization-v1' and init.get('runId') == cfg['runId']
         and init.get('candidateCommit') == cfg['candidateCommit'] and init.get('syntheticOnly') is True,
         'C_EXTERNAL_INITIALIZATION_RECEIPT_REQUIRED')
    need(init.get('populationSha256') == cfg['population']['sha256'] and init.get('sessionCount') == READERS,
         'INITIALIZATION_POPULATION_BINDING')
    need(init.get('initializationMethod') in ('BUSINESS_HTTP', 'CONTROLLED_SYNTHETIC_SEED')
         and init.get('sessionOwnerBindingsVerified') is True and init.get('fundingVerified') is True,
         'NO_DRIVER_ACCOUNT_OR_BALANCE_CREATION')
    need(isinstance(init.get('schema'), str) and init['schema'].startswith('qf_summit_')
         and init.get('nonProduction') is True and re.fullmatch('[0-9a-f-]{36}', init.get('mysqlUuid', '')),
         'DISPOSABLE_SCHEMA_AND_INSTANCE_PROVENANCE_REQUIRED')
    ready = read_json(verified_ref(cfg['readinessReceipt']))
    need(ready.get('format') == 'qf-summit-load-ready-v1' and ready.get('runId') == cfg['runId']
         and ready.get('candidateCommit') == cfg['candidateCommit'] and ready.get('jarSha256') == cfg['finalJar']['sha256']
         and ready.get('apiOrigins') == cfg['apiOrigins'] and ready.get('ready') is True,
         'EXTERNALLY_PROVEN_FINAL_API_READINESS_REQUIRED')
    return {'mysqlUuid': init['mysqlUuid'], 'schema': init['schema'],
            'provenance': 'EXTERNAL_C_RECEIPTS_PINNED_NOT_RECREATED_BY_DRIVER'}


class Load:
    def __init__(self, cfg, output):
        self.cfg, self.output = cfg, output
        self.ev = None; self.http = None; self.browser = None; self.pw = None; self.pw_manager = None
        self.people, self.formal, self.warm = {}, [], []
        self.rows, self.orders_seen, self.pools = {}, set(), []
        self.contexts, self.background, self.creation_tasks, self.observation_tasks = [], [], [], []
        self.fence_sessions, self.fence_tasks = [], []
        self.read_live, self.read_errors = set(), collections.Counter()
        self.read_dropped = 0; self.stopping = False; self.failure = None
        self.cleanup_report = []; self.setup_phase = 'READ_POPULATION'; self.setup_complete = False
        self.people, self.formal, self.warm = input_population(cfg)
        self.windows = 3 if cfg['scenario'] == 'application-ceiling' else 1
        self.start_wall = dt.datetime.fromisoformat(cfg['startUtc'].replace('Z', '+00:00')).timestamp()
        self.zero = time.monotonic()+(self.start_wall-time.time())
        need(cfg['preheatSeconds']+30 <= self.zero-time.monotonic() <= 600, 'SUFFICIENT_FIXED_PREHEAT_LEAD_REQUIRED')
        self.end = self.zero+self.windows*WINDOW+TAIL
        self.setup_phase = 'OPEN_EVIDENCE'
        self.ev = Evidence.__new__(Evidence)
        self.ev.__init__(output)
        for cohort, assignments in [('preheat', self.warm), ('formal', self.formal)]:
            for index, item in enumerate(assignments):
                due = self.start_wall+index*WINDOW/PER_WINDOW if cohort == 'formal' else None
                self.rows[item['requestId']] = dict(request_id=item['requestId'], creator_id=item['creatorId'],
                    cohort=cohort, scheduled_at=dt.datetime.fromtimestamp(due, dt.timezone.utc).isoformat() if due else '',
                    state='NOT_DISPATCHED', api_index=index % 2, marker=item['marker'])
        self.ev.orders(list(self.rows.values()))
        for name, count, prefix in [('creations',16,'qf-load-intake'), ('read_pool',64,'qf-load-read'),
                                    ('poll_pool',12,'qf-load-poll'), ('media_pool',4,'qf-load-media')]:
            self.setup_phase = 'ALLOCATE_'+name
            pool = concurrent.futures.ThreadPoolExecutor(max_workers=count, thread_name_prefix=prefix)
            self.pools.append((name, pool))
            setattr(self, name, pool)
        self.play_queues = [asyncio.Queue(maxsize=512), asyncio.Queue(maxsize=512)]
        self.actor_ready = set()
        self.reader_list = tuple(self.people.values())
        self.setup_complete = True; self.setup_phase = 'COMPLETE'

    def update(self, row, **fields):
        row.update(fields)
        self.ev.event('order-events.jsonl', {'at': STAMP(), 'request_id': row['request_id'], **fields})

    def rpc(self, row, actor, api, method, path, stage, **kwargs):
        return self.http.request(api, method, path, actor=actor, request_id=row['request_id'], cohort=row['cohort'], stage=stage, **kwargs)

    def intake(self, item):
        row = self.rows[item['requestId']]; actor = self.people[item['creatorId']]
        a, b = row['api_index'], 1-row['api_index']
        self.update(row, submitted_at=STAMP(), state='INTAKE_STARTED')
        try:
            credits = self.rpc(row, actor, a, 'GET', '/api/app/credits', 'credits')
            if credits.get('transport_error'):
                self.update(row, state='TRANSPORT_FAILURE', error_code='CREDITS_TRANSPORT_FAILURE')
                self.failure = 'CREDITS_TRANSPORT_FAILURE'; return
            need(credits['status'] == 200 and isinstance(credits['data'], dict), 'CREDITS_RESPONSE_SCHEMA')
            view = credits['data']
            need(view.get('enabled') is True and view.get('balance') == actor['initialBalance']
                 and view.get('musicCost') == 5 and view.get('perAudioDownload') is False, 'EXACT_INITIAL_PRICING_AND_PRIVATE_CDN_READINESS')
            token = self.rpc(row, actor, a, 'GET', '/api/public/csrf', 'csrf')
            if token.get('transport_error'):
                self.update(row, state='TRANSPORT_FAILURE', error_code='CSRF_TRANSPORT_FAILURE')
                self.failure = 'CSRF_TRANSPORT_FAILURE'; return
            need(token['status'] == 200 and isinstance(token['data'], dict)
                 and isinstance(token['data'].get('token'), str), 'CSRF_SCHEMA')
            cookies = token['cookies']; csrf = token['data']['token']
            need('QF_SESSION' not in cookies or cookies['QF_SESSION'] == actor['session'], 'SESSION_MUST_NOT_BE_REPLACED')
            marker = item['marker']
            draft = {'recipient': 'Self', 'occasion': 'OTHER', 'story': marker+' New York summit synthetic song.',
                     'message': marker+' Keep this correlation marker through both lyric steps.', 'style': 'pop',
                     'title': marker, 'draftKey': item['draftKey'], 'vocalGender': 'AUTO'}
            response = self.rpc(row, actor, a, 'POST', '/api/app/works', 'draft', cookies=cookies, csrf=csrf, payload=draft)
            self.require_post(row, response, 'DRAFT')
            work = response['data']
            need(isinstance(work, dict) and UUID_RE.fullmatch(work.get('id', ''))
                 and type(work.get('version')) is int, 'WORK_RESPONSE_SCHEMA')
            self.update(row, work_id=work['id'])
            path = '/api/app/works/'+work['id']+'/quick-creations'
            body = {'workVersion': work['version'], 'requestKey': item['requestId'], 'language': 'en'}
            quote = self.rpc(row, actor, b, 'POST', path, 'quote', cookies=cookies, csrf=csrf, payload=body)
            if quote['status'] == 0:
                self.update(row, state='POST_UNKNOWN', error_code='QUOTE_ACK_UNKNOWN'); return
            if not (quote['status'] == 428 and quote['code'] == 'CREATION_QUOTE_REQUIRED'):
                ambiguous = quote['status'] >= 500 or quote['status'] == 408 or quote['status'] < 400
                self.update(row, state='POST_UNKNOWN' if ambiguous else 'REJECTED',
                            error_code=quote['code'] or 'QUOTE_PROTOCOL_UNEXPECTED')
                if quote['status'] < 400 or quote['status'] == 428:
                    self.failure = 'QUOTE_PROTOCOL_SCHEMA_MISMATCH'
                return
            offer = quote['data'].get('quote', {})
            need(isinstance(offer, dict) and UUID_RE.fullmatch(offer.get('id', ''))
                 and offer.get('total') == self.cfg['expectedQuoteTotal'], 'QUOTED_PRICE_SCHEMA')
            self.update(row, quote_id=offer['id'])
            response = self.rpc(row, actor, a, 'POST', path, 'confirm', cookies=cookies, csrf=csrf,
                                payload=body, confirmation=offer['id'])
            self.require_post(row, response, 'CONFIRMATION')
            view = response['data']
            need(isinstance(view, dict) and UUID_RE.fullmatch(view.get('id', '')) and view.get('workId') == work['id']
                 and isinstance(view.get('status'), str), 'QUICK_RESPONSE_SCHEMA')
            with self.ev.lock:
                need(view['id'] not in self.orders_seen, 'DUPLICATE_ACTUAL_ORDER_ID')
                self.orders_seen.add(view['id'])
            self.update(row, order_id=view['id'], accepted_at=response['finished_at'], state='ACCEPTED',
                        task_id=view.get('taskId') or '')
        except StopRun as error:
            if row.get('state') not in ('POST_UNKNOWN', 'REJECTED'):
                self.update(row, state='SCHEMA_OR_PROTOCOL_FAILURE', error_code=str(error))
                self.failure = str(error)
        except Exception as error:
            self.update(row, state='DRIVER_ERROR', error_code=type(error).__name__)
            self.failure = 'UNEXPECTED_INTAKE_'+type(error).__name__

    def require_post(self, row, response, stage):
        if response['status'] == 0:
            self.update(row, state='POST_UNKNOWN', error_code=stage+'_ACK_UNKNOWN')
            raise StopRun(stage+'_ACK_UNKNOWN')
        if response['status'] >= 500 or response['status'] == 408:
            self.update(row, state='POST_UNKNOWN', error_code=stage+'_HTTP_OUTCOME_UNDETERMINED')
            raise StopRun(stage+'_HTTP_OUTCOME_UNDETERMINED')
        if response['status'] not in (200, 201):
            self.update(row, state='REJECTED', error_code=response['code'] or stage+'_HTTP_REJECTED')
            raise StopRun(stage+'_HTTP_REJECTED')

    async def intake_async(self, item):
        await asyncio.get_running_loop().run_in_executor(self.creations, self.intake, item)
        row = self.rows[item['requestId']]
        if row['state'] == 'ACCEPTED':
            task = asyncio.create_task(self.observe(row), name='observe-'+row['request_id'])
            self.observation_tasks.append(task)

    async def observe(self, row):
        actor = self.people[row['creator_id']]
        api = 1-row['api_index']; base = '/api/app/works/'+row['work_id']
        try:
            while not self.stopping and time.monotonic() < self.end:
                response = await asyncio.get_running_loop().run_in_executor(self.poll_pool,
                    lambda: self.rpc(row, actor, api, 'GET', base+'/quick-creations/'+row['order_id'], 'poll'))
                if response['status'] == 200 and isinstance(response['data'], dict):
                    view = response['data']
                    need(view.get('id') == row['order_id'] and view.get('workId') == row['work_id'], 'POLL_BINDING_SCHEMA')
                    state = view.get('status'); need(isinstance(state, str), 'POLL_STATUS_SCHEMA')
                    self.update(row, state='POLL_'+state, task_id=view.get('taskId') or row.get('task_id', ''),
                                error_code=safe_code(view.get('errorCode')))
                    if state == 'SUCCEEDED' and view.get('taskId'):
                        await self.play_queues[row['api_index']].put(row); return
                    if state in ('FAILED', 'CANCELLED') and 'UNKNOWN' not in (view.get('errorCode') or ''):
                        self.update(row, state='TERMINAL_'+state); return
                await asyncio.sleep(self.cfg.get('pollSeconds', 2))
            self.update(row, state='OBSERVATION_DEADLINE', error_code=row.get('error_code', ''))
        except asyncio.CancelledError:
            raise
        except Exception as error:
            self.update(row, state='OBSERVATION_ERROR', error_code=failure_name(error))
            if isinstance(error, StopRun):
                self.failure = failure_name(error)

    def tracks(self, row):
        actor = self.people[row['creator_id']]; api = row['api_index']; base = '/api/app/works/'+row['work_id']
        tasks = self.rpc(row, actor, api, 'GET', base+'/generations', 'generations')
        need(tasks['status'] == 200 and isinstance(tasks['data'], list), 'GENERATION_LIST_SCHEMA')
        matching = [x for x in tasks['data'] if x.get('id') == row['task_id'] and x.get('workId') == row['work_id']]
        need(len(matching) == 1 and matching[0].get('status') == 'SUCCEEDED', 'EXACT_COMPLETED_GENERATION_BINDING')
        task = matching[0]; provider = task.get('provider')
        need(provider in ('kie-suno', 'kie-suno:b', 'kie-suno:c', 'ace-music'), 'EXPLICIT_PROVIDER_ID_REQUIRED')
        revision_id = task.get('revisionId')
        need(isinstance(revision_id, str) and UUID_RE.fullmatch(revision_id), 'TASK_REVISION_ID_SCHEMA')
        revision_reply = self.rpc(row, actor, api, 'GET', base+'/lyrics/'+revision_id, 'lyrics_revision')
        need(revision_reply['status'] == 200 and isinstance(revision_reply['data'], dict), 'AUTHORIZED_LYRICS_REVISION_SCHEMA')
        revision = revision_reply['data']
        need(revision.get('id') == revision_id and revision.get('workId') == row['work_id']
             and revision.get('confirmed') is True, 'EXACT_CONFIRMED_TASK_REVISION_BINDING')
        need(isinstance(revision.get('title'), str) and isinstance(revision.get('lyrics'), str), 'LYRICS_REVISION_CONTENT_SCHEMA')
        need(row['marker'] in (revision['title']+'\n'+revision['lyrics']), 'TWO_STEP_LYRICS_MARKER_MISSING')
        listed = self.rpc(row, actor, api, 'GET', base+'/audio', 'audio_list')
        need(listed['status'] == 200 and isinstance(listed['data'], list), 'AUDIO_LIST_SCHEMA')
        assets = [x for x in listed['data'] if x.get('workId') == row['work_id'] and x.get('generationTaskId') == row['task_id']
                  and x.get('origin') == 'GENERATED']
        expected = 1 if provider == 'ace-music' else 2
        need(len(assets) == expected and len({x['id'] for x in assets}) == expected, 'KIE_TWO_ACE_ONE_TRACK_BINDING')
        for asset in assets:
            need(UUID_RE.fullmatch(asset.get('id', '')) and re.fullmatch('[0-9a-f]{64}', asset.get('sha256', ''))
                 and type(asset.get('byteSize')) is int and 0 < asset['byteSize'] <= self.cfg.get('maxAudioBytes', 1048576), 'ASSET_METADATA_SCHEMA')
        need(len({x['sha256'] for x in assets}) == expected, 'DISTINCT_TRACK_CONTENT_HASHES_REQUIRED')
        assets.sort(key=lambda x: (x.get('candidateKey') != 'primary', x['id']))
        verified = [self.http.audio(actor, row, asset) for asset in assets]
        return provider, verified

    async def browser_fence(self, context, page, allowed):
        # Fetch.requestPaused is emitted for each redirect hop. BrowserContext.route's first-URL
        # redirect semantics are insufficient for this exact-origin fence, so do not combine them.
        session = await context.new_cdp_session(page)
        self.fence_sessions.append(session)
        async def paused(event):
            request = event['request']; parsed = urlsplit(request['url'])
            origin = f'{parsed.scheme}://{parsed.hostname}:{parsed.port}'
            permit = (origin in allowed and parsed.hostname == '127.0.0.1'
                      and request['method'] in ('GET', 'HEAD') and not parsed.username and not parsed.fragment)
            await session.send('Fetch.continueRequest' if permit else 'Fetch.failRequest',
                               {'requestId': event['requestId']} if permit else
                               {'requestId': event['requestId'], 'errorReason': 'BlockedByClient'})
        def event(item):
            task = asyncio.create_task(paused(item)); self.fence_tasks.append(task)
            def complete(finished):
                if not finished.cancelled() and finished.exception() is not None and not self.stopping:
                    self.failure = 'BROWSER_REQUEST_FENCE_FAILED'
            task.add_done_callback(complete)
        session.on('Fetch.requestPaused', event)
        await session.send('Fetch.enable', {'patterns': [{'urlPattern': '*', 'requestStage': 'Request'}]})
        return session

    async def browser_preflight(self):
        context = await self.browser.new_context(ignore_https_errors=False, service_workers='block')
        self.contexts.append(context)
        page = await context.new_page()
        session = await self.browser_fence(context, page, {self.cfg['media']['negativeTlsOrigin']})
        error = None
        try:
            await page.goto(self.cfg['media']['negativeTlsOrigin']+'/__driver_tls_probe', timeout=8000)
        except Exception as failure:
            # Only a certificate rejection counts. Connection refused/timeouts do not.
            if re.search(r'net::ERR_CERT_(?:AUTHORITY_INVALID|COMMON_NAME_INVALID|INVALID)', str(failure)):
                error = 'EXPECTED_UNLISTED_LEAF_CERTIFICATE_REJECTION'
            else:
                raise StopRun('BROWSER_NEGATIVE_TLS_NOT_CERTIFICATE_REJECTION') from None
        need(error is not None, 'BROWSER_UNLISTED_LEAF_MUST_NOT_BE_ACCEPTED')
        await session.detach(); self.fence_sessions.remove(session)
        await context.close(); self.contexts.remove(context)
        self.ev.snapshot('browser-tls-preflight.json', {'at': STAMP(), 'status': error,
                         'browserTlsValidation': self.cfg['browserTlsValidation'], 'systemRootInstalled': False})

    async def browser_actor(self, index):
        api_index = index % 2; origin = self.cfg['apiOrigins'][api_index]
        context = await self.browser.new_context(ignore_https_errors=False, service_workers='block')
        self.contexts.append(context)
        page = await context.new_page()
        await self.browser_fence(context, page, set(self.cfg['apiOrigins']) | {self.cfg['media']['origin']})
        response = await page.goto(origin+'/actuator/health/traffic', timeout=8000)
        need(response is not None and response.status == 200, 'BROWSER_ACTUAL_API_TRAFFIC_READY')
        player = Path(__file__).with_name('browser_player.js').read_text(encoding='utf-8')
        self.actor_ready.add(index)
        while True:
            queue = self.play_queues[api_index]
            row = await queue.get()
            if row is None:
                return
            actor = self.people[row['creator_id']]
            captured, capture_tasks = [], []
            async def collect(response):
                parsed = urlsplit(response.url)
                if f'{parsed.scheme}://{parsed.hostname}:{parsed.port}' != self.cfg['media']['origin']:
                    return
                body = await response.body()
                captured.append({'url': response.url, 'status': response.status, 'headers': await response.all_headers(),
                                 'sha256': sha_bytes(body), 'bytes': len(body)})
            def event(response):
                task = asyncio.create_task(collect(response)); capture_tasks.append(task)
            try:
                provider, tracks = await asyncio.get_running_loop().run_in_executor(self.media_pool, self.tracks, row)
                self.update(row, provider=provider)
                chosen = tracks[0]
                # Cookies are replaced per actor. They are never printed or written to output.
                await context.clear_cookies()
                await context.add_cookies([{'name': 'QF_SESSION', 'value': actor['session'], 'domain': '127.0.0.1',
                                           'path': '/api', 'httpOnly': True, 'sameSite': 'Lax'}])
                page.on('response', event)
                played = await asyncio.wait_for(page.evaluate(player, {'applicationUrl': chosen['application_url'], 'timeoutMs': 5000}), 8)
                if capture_tasks:
                    await asyncio.wait_for(asyncio.gather(*capture_tasks), 5)
                page.remove_listener('response', event)
                asset = chosen['asset']
                actual = [x for x in captured if urlsplit(x['url']).path == chosen['signed_path'] and x['status'] == 206
                          and x['bytes'] == asset['byteSize'] and x['sha256'] == asset['sha256']]
                need(actual and played['media_time'] >= .025, 'CHROMIUM_REAL_206_SHA_AND_MEDIA_CLOCK_REQUIRED')
                need(actual[0]['headers'].get('content-range') == f"bytes 0-{asset['byteSize']-1}/{asset['byteSize']}", 'CHROMIUM_RANGE_BOUNDARY')
                need(not row.get('played_at'), 'FIRST_PLAY_ONLY')
                result = dict(request_id=row['request_id'], order_id=row['order_id'], creator_id=row['creator_id'],
                    cohort=row['cohort'], played_at=played['played_at'], api_index=api_index, task_id=row['task_id'], provider=provider,
                    available_tracks=len(tracks), asset_id=asset['id'], sha256=asset['sha256'], bytes_received=asset['byteSize'],
                    http_status=206, media_time=played['media_time'], content_type=actual[0]['headers'].get('content-type', ''),
                    final_redirect_url_sha256=sha_bytes(actual[0]['url'].encode()),
                    browser_tls_validation=self.cfg['browserTlsValidation'])
                self.ev.row('plays.csv', result)
                self.ev.event('browser-events.jsonl', dict(result, python_ca_and_hostname_verified=True,
                       independent_full_range_sha256=chosen['range_sha256'], direct_browser_source=True,
                       tracks=[{'asset_id': t['asset']['id'], 'sha256': t['asset']['sha256'],
                                'bytes': t['asset']['byteSize'], 'candidate_key': t['asset'].get('candidateKey')} for t in tracks]))
                self.ev.event('media-redirects.private.jsonl', {'at': STAMP(), 'request_id': row['request_id'],
                     'source': 'CHROMIUM_DIRECT_AUTHORIZED_AUDIO', 'final_redirect_url': actual[0]['url'], 'status': 206})
                self.update(row, played_at=played['played_at'], state='PLAYED')
            except asyncio.CancelledError:
                raise
            except Exception as error:
                self.update(row, state='PLAYBACK_FAILED', error_code=failure_name(error))
                if isinstance(error, StopRun):
                    self.failure = failure_name(error)
            finally:
                page.remove_listener('response', event)
                for task in capture_tasks:
                    if not task.done():
                        task.cancel()
                queue.task_done()

    async def read_one(self, index, due):
        actor = self.reader_list[index % READERS]
        api = index % 2; window = min(self.windows-1, index//(self.cfg['readRps']*WINDOW))
        try:
            result = await asyncio.get_running_loop().run_in_executor(self.read_pool,
                lambda: self.http.request(api, 'GET', '/api/app/works?page=0', actor=actor, log=False))
            error = result['error']
            if result['status'] == 200 and not isinstance(result['data'], list):
                error = 'READ_SCHEMA_MISMATCH'; self.failure = error
            self.ev.row('reads.csv', dict(index=index, window=window, creator_id=actor['creatorId'], api_index=api,
                scheduled_at=dt.datetime.fromtimestamp(self.start_wall+index/self.cfg['readRps'], dt.timezone.utc).isoformat(),
                started_at=result['started_at'], finished_at=result['finished_at'],
                dispatch_lag_ms=round(max(0,(result['started_mono_ns']/1_000_000_000-due)*1000),3),
                status=result['status'], code=result['code'], error=error))
            self.read_errors[(window, result['status'], error)] += 1
        except Exception as error:
            self.ev.row('reads.csv', dict(index=index, window=window, creator_id=actor['creatorId'], api_index=api,
                        scheduled_at=dt.datetime.fromtimestamp(self.start_wall+index/self.cfg['readRps'], dt.timezone.utc).isoformat(),
                        started_at='', finished_at=STAMP(), dispatch_lag_ms='',
                        status=0, error=type(error).__name__))

    async def schedule(self):
        total_reads = self.cfg['readRps']*WINDOW*self.windows
        ci = ri = 0
        while ci < len(self.formal) or ri < total_reads:
            need(not self.failure, self.failure or 'DRIVER_FAILURE')
            formal_due = self.zero+ci*WINDOW/PER_WINDOW if ci < len(self.formal) else float('inf')
            read_due = self.zero+ri/self.cfg['readRps'] if ri < total_reads else float('inf')
            due = min(formal_due, read_due)
            if due > time.monotonic():
                await asyncio.sleep(due-time.monotonic())
            if formal_due <= read_due:
                task = asyncio.create_task(self.intake_async(self.formal[ci])); self.creation_tasks.append(task); ci += 1
            else:
                for finished in tuple(self.read_live):
                    if finished.done():
                        finished.result()
                        self.read_live.remove(finished)
                if len(self.read_live) >= 512:
                    actor = self.reader_list[ri % READERS]
                    self.ev.row('reads.csv', {'index': ri, 'window': ri//(self.cfg['readRps']*WINDOW), 'creator_id': actor['creatorId'],
                        'api_index': ri % 2,
                        'scheduled_at': dt.datetime.fromtimestamp(self.start_wall+ri/self.cfg['readRps'], dt.timezone.utc).isoformat(),
                        'dispatch_lag_ms': '', 'started_at': '',
                        'finished_at': STAMP(), 'status': 0, 'error': 'CLIENT_BACKLOG_DROPPED'})
                    self.read_dropped += 1
                else:
                    self.read_live.add(asyncio.create_task(self.read_one(ri, read_due)))
                ri += 1
            if (ci+ri) % 50 == 0:
                await asyncio.sleep(0)
        await asyncio.gather(*self.creation_tasks)
        if self.read_live:
            await asyncio.gather(*self.read_live)

    async def ticker(self):
        while not self.stopping:
            self.ev.orders(list(self.rows.values()))
            self.ev.snapshot('progress.json', self.summary('RUNNING'))
            await asyncio.sleep(5)

    def summary(self, status):
        return {'format': 'qf-summit-b-load-observation-v1', 'at': STAMP(), 'runId': self.cfg['runId'],
            'candidateCommit': self.cfg['candidateCommit'], 'scenario': self.cfg['scenario'], 'status': status,
            'plannedFormal': len(self.formal), 'preheatSeparate': len(self.warm), 'readDropped': self.read_dropped,
            'orderStates': dict(collections.Counter(r['cohort']+'/'+r['state'] for r in self.rows.values())),
            'failure': self.failure, 'browserTlsValidation': self.cfg['browserTlsValidation'],
            'pythonTlsValidation': 'FULL_CA_IP_SAN_PLUS_EXACT_LEAF_SPKI', 'blobCountedAsFormalPlay': False,
            'automaticPostRetries': 0, 'directDatabaseQueries': 0, 'providerCallsByDriver': 0,
            'independentScoreComputedByDriver': False, 'kernelEgressIsolation': False,
            'initializationProvenance': 'EXTERNAL_C_ATTESTATION_PLUS_RAW_PINS',
            'syntheticSignedUrlsPresentOnlyInPrivateMediaFile': True}

    async def execute(self):
        from cryptography import x509
        from cryptography.hazmat.primitives import serialization
        from playwright.async_api import async_playwright
        def spki(der):
            cert = x509.load_der_x509_certificate(der)
            public = cert.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
            return base64.b64encode(hashlib.sha256(public).digest()).decode()
        ca = verified_ref(self.cfg['media']['ca'])
        leaf = x509.load_pem_x509_certificate(verified_ref(self.cfg['media']['leaf']).read_bytes())
        negative = x509.load_pem_x509_certificate(verified_ref(self.cfg['media']['negativeLeaf']).read_bytes())
        for cert in (leaf, negative):
            try:
                need(not cert.extensions.get_extension_for_class(x509.BasicConstraints).value.ca,
                     'LEAF_SPKI_EXCEPTION_MUST_NOT_PIN_A_CA')
            except x509.ExtensionNotFound:
                pass
        pinned = self.cfg['media']['leafSpkiSha256Base64']
        need(spki(leaf.public_bytes(serialization.Encoding.DER)) == pinned
             and spki(negative.public_bytes(serialization.Encoding.DER)) != pinned, 'ONLY_EXACT_DISTINCT_SYNTHETIC_LEAF_EXCEPTION')
        self.tls_phase = 'CA_LOAD'
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT); context.load_verify_locations(cafile=str(ca))
        context.check_hostname = True; context.verify_mode = ssl.CERT_REQUIRED; context.minimum_version = ssl.TLSVersion.TLSv1_2
        self.http = Http(self.cfg, self.ev, context, spki, lambda: self.stopping)
        # A trusted, correct-host negative leaf is reachable, but is not in Chrome's one-leaf SPKI exception.
        self.tls_phase = 'NEGATIVE_LEAF_POSITIVE_CA_HOST_CONTROL'
        status, _, _, observed = self.http.strict_media(self.cfg['media']['negativeTlsOrigin']+'/__driver_tls_probe', cap=65536)
        need(status == 200 and observed != pinned, 'NEGATIVE_TLS_ENDPOINT_MUST_HAVE_POSITIVE_CA_HOST_CONTROL')
        # Explicit fail-closed controls, not a ConnectionRefused/timeout mistaken for TLS rejection.
        for wrong_host in (False, True):
            self.tls_phase = 'WRONG_HOST_NEGATIVE' if wrong_host else 'EMPTY_CA_NEGATIVE'
            raw = socket.create_connection(('127.0.0.1', urlsplit(self.cfg['media']['origin']).port), timeout=3)
            rejected = False
            try:
                bad_context = context if wrong_host else ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
                with bad_context.wrap_socket(raw, server_hostname='127.0.0.2' if wrong_host else '127.0.0.1'):
                    pass
            except ssl.SSLCertVerificationError:
                rejected = True
            finally:
                raw.close()
            need(rejected, 'PYTHON_WRONG_HOST_OR_EMPTY_CA_MUST_REJECT')
        self.tls_phase = 'TLS_CONTROLS_PASSED_API_HEALTH'
        for index in (0, 1):
            ready = self.http.request(index, 'GET', '/actuator/health/traffic', stage='traffic_preflight')
            need(ready['status'] == 200 and isinstance(ready['data'], dict) and ready['data'].get('status') == 'UP', 'TWO_ACTUAL_TRAFFIC_HEALTH_READY')
        temp = self.output/'browser-tmp'; temp.mkdir()
        env = {name: os.environ[name] for name in ('SystemRoot', 'WINDIR', 'COMSPEC', 'PATH') if name in os.environ}
        env.update(TEMP=str(temp), TMP=str(temp), TMPDIR=str(temp))
        # Only this child-driver environment is changed; no persisted user/system settings.
        os.environ.clear(); os.environ.update(env)
        self.pw_manager = async_playwright()
        self.pw = await self.pw_manager.start()
        self.browser = await self.pw.chromium.launch(executable_path=str(verified_ref(self.cfg['chromium'], tool=True)), headless=True,
            env=env, args=['--autoplay-policy=no-user-gesture-required', '--disable-background-timer-throttling',
                '--disable-background-networking', '--disable-component-update', '--disable-sync', '--no-first-run',
                '--no-default-browser-check', '--no-proxy-server',
                '--ignore-certificate-errors-spki-list='+pinned])
        await self.browser_preflight()
        actors = [asyncio.create_task(self.browser_actor(i)) for i in range(self.cfg.get('browserActors', 8))]
        self.background.extend(actors)
        self.background.append(asyncio.create_task(self.ticker()))
        ready_deadline = time.monotonic()+20
        while len(self.actor_ready) != len(actors):
            need(time.monotonic() < ready_deadline and not self.failure, self.failure or 'BROWSER_READY_TIMEOUT')
            for actor in actors:
                if actor.done():
                    actor.result(); raise StopRun('BROWSER_EXITED_BEFORE_SMOKE')
            await asyncio.sleep(.02)
        warm_start = time.monotonic()
        for i, item in enumerate(self.warm):
            due = warm_start+i*self.cfg['preheatSeconds']/len(self.warm)
            if due > time.monotonic():
                await asyncio.sleep(due-time.monotonic())
            self.creation_tasks.append(asyncio.create_task(self.intake_async(item)))
        while time.monotonic() < self.zero:
            need(not self.failure, self.failure or 'SMOKE_FAILED')
            for actor in actors:
                if actor.done():
                    actor.result(); raise StopRun('UNEXPECTED_BROWSER_ACTOR_EXIT')
            await asyncio.sleep(.1)
        need(all(self.rows[x['requestId']]['state'] == 'PLAYED'
                 and dt.datetime.fromisoformat(self.rows[x['requestId']]['played_at'].replace('Z','+00:00')).timestamp() < self.start_wall
                 for x in self.warm), 'ALL_PREHEAT_MUST_COMPLETE_STRICTLY_BEFORE_FIXED_FORMAL_T0')
        self.ev.snapshot('windows.json', {'startUtc': self.cfg['startUtc'], 'scenario': self.cfg['scenario'],
            'windowSeconds': WINDOW, 'perWindow': PER_WINDOW, 'windows': [
             {'start': dt.datetime.fromtimestamp(self.start_wall+i*WINDOW,dt.timezone.utc).isoformat(),
              'end': dt.datetime.fromtimestamp(self.start_wall+(i+1)*WINDOW,dt.timezone.utc).isoformat()} for i in range(self.windows)],
            'observationEnd': dt.datetime.fromtimestamp(self.start_wall+self.windows*WINDOW+TAIL,dt.timezone.utc).isoformat(),
            'preheatExcluded': True, 'independentScoringRequired': True})
        await self.schedule()
        # Always observe the full fixed tail, including rejections/unknowns; never stop early for an apparent target.
        while time.monotonic() < self.end:
            need(not self.failure, self.failure or 'OBSERVATION_FAILURE')
            for actor in actors:
                if actor.done():
                    actor.result(); raise StopRun('UNEXPECTED_BROWSER_ACTOR_EXIT')
            await asyncio.sleep(.2)

    async def close(self):
        # Every resource type is attempted, even after cancellation or a preceding close failure.
        # asyncio cannot kill running Python threads: bounded observation plus C's owned PID-tree
        # supervisor is the final boundary if a library or OS call fails to return.
        self.stopping = True
        errors = []
        self.cleanup_report = []
        deadline = time.monotonic()+45
        operations = []
        async def attempt(label, factory):
            entry = {'stage':label,'startedUtc':STAMP()}; self.cleanup_report.append(entry)
            task = None
            try:
                task = asyncio.create_task(factory()); operations.append(task)
                done, pending = await asyncio.wait({task}, timeout=max(0,min(5,deadline-time.monotonic())))
                if pending:
                    task.cancel(); errors.append(label+':TIMEOUT'); entry['status']='TIMEOUT'
                else:
                    task.result(); entry['status']='CLOSED'
            except BaseException as error:
                if task is not None and not task.done(): task.cancel()
                errors.append(label+':'+type(error).__name__); entry['status']=type(error).__name__
            finally:
                entry['finishedUtc']=STAMP()
        tasks = []
        for name in ('creation_tasks','observation_tasks','read_live','background','fence_tasks'):
            for task in getattr(self,name,()):
                try:
                    if not task.done(): task.cancel()
                    tasks.append(task)
                except BaseException as error:
                    errors.append('cancel_'+name+':'+type(error).__name__)
        if tasks:
            async def wait_tasks():
                done, pending = await asyncio.wait(set(tasks),timeout=max(0,min(5,deadline-time.monotonic())))
                if pending: raise StopRun('OWNED_ASYNC_TASKS_STILL_PENDING')
                for task in done:
                    if not task.cancelled(): task.exception()  # Observe failures without suppressing later cleanup.
            await attempt('owned_tasks',wait_tasks)
        for index,session in enumerate(getattr(self,'fence_sessions',())):
            await attempt('fence_'+str(index),session.detach)
        for index,context in enumerate(getattr(self,'contexts',())):
            await attempt('context_'+str(index),context.close)
        browser=getattr(self,'browser',None); playwright=getattr(self,'pw',None)
        if browser is not None: await attempt('browser',browser.close)
        if playwright is not None:
            await attempt('playwright',playwright.stop)
        elif getattr(self,'pw_manager',None) is not None:
            await attempt('playwright_partial_start',lambda:self.pw_manager.__aexit__(None,None,None))
        http=getattr(self,'http',None)
        if http is not None:
            try: errors.extend(http.close())
            except BaseException as error: errors.append('http:'+type(error).__name__)
        # Shutdown is nonblocking. Observe only threads belonging to our registered executors,
        # within the same total budget; do not claim cancellation forcibly stops a running call.
        for name,pool in getattr(self,'pools',()):
            entry={'stage':'pool_'+name,'startedUtc':STAMP()}; self.cleanup_report.append(entry)
            try:
                pool.shutdown(wait=False,cancel_futures=True)
                threads=getattr(pool,'_threads',None)  # CPython3.12 observation only, never signal/kill.
                if threads is None:
                    entry['threadState']='UNKNOWN'; errors.append(name+':THREAD_STATE_UNKNOWN')
                else:
                    for thread in tuple(threads): thread.join(timeout=max(0,min(8,deadline-time.monotonic())))
                    alive=sum(thread.is_alive() for thread in tuple(threads))
                    entry['aliveThreadCount']=alive
                    if alive: errors.append(name+':THREADS_STILL_ALIVE_C_SUPERVISOR_REQUIRED')
                entry['status']='SHUTDOWN_OBSERVED'
            except BaseException as error:
                errors.append(name+':'+type(error).__name__); entry['status']=type(error).__name__
            finally: entry['finishedUtc']=STAMP()
        for task in operations:
            if not task.done(): task.cancel()
        self.cleanup_report.append({'stage':'budget','seconds':45,'elapsedExceeded':time.monotonic()>deadline,
                                    'pythonThreadForceStopClaimed':False,'outerOwnedProcessSupervisorRequired':True})
        return errors


async def run(cfg, output):
    # Publish the object before __init__: partially opened Evidence/pools are owned by this
    # finally even when input checks, file headers or a later executor constructor fail.
    load = Load.__new__(Load)
    result, code, phase = 'SETUP_FAILED', 1, 'PUBLIC_RECEIPTS'
    phases, write_errors, primary = [], [], None
    def mark(name):
        nonlocal phase
        phase=name; phases.append({'phase':name,'at':STAMP()})
    def write_result(name, value):
        try:
            target=output/name; tmp=target.with_suffix(target.suffix+'.tmp')
            tmp.write_bytes(canonical(value)); tmp.replace(target)
            return True
        except BaseException as error:
            write_errors.append(name+':'+type(error).__name__)
            return False
    try:
        mark('PUBLIC_RECEIPTS')
        provenance = public_receipts(cfg)
        mark('DEPENDENCIES_AND_PLAYER')
        for package, version in DEPENDENCIES.items():
            need(importlib.metadata.version(package) == version, 'UNREVIEWED_PYTHON_DEPENDENCY')
        player = Path(__file__).with_name('browser_player.js')
        need(sha_file(player) == PLAYER_SHA256, 'BROWSER_PLAYER_SOURCE_PIN')
        mark('LOAD_SETUP')
        load.__init__(cfg, output)
        mark('INPUT_EVIDENCE')
        load.ev.snapshot('INPUT-PINS.json', {'candidateCommit': cfg['candidateCommit'], 'runId': cfg['runId'],
            'publicReferences': {k: cfg[k] for k in ('finalJar','initializationReceipt','readinessReceipt')},
            'populationSha256': cfg['population']['sha256'], 'provenance': provenance,
            'driverSha256': sha_file(Path(__file__)), 'playerSha256': PLAYER_SHA256, 'dependencies': DEPENDENCIES})
        mark('EXECUTE'); result='RUN_INCOMPLETE'
        await load.execute()
        result, code = 'OBSERVATION_COMPLETE_SCORE_PENDING_C', 0
    except BaseException as error:
        load.failure = failure_name(error)
        primary={'phase':phase,'setupStage':getattr(load,'setup_phase','NOT_STARTED'),
                 'evidenceSetupStage':getattr(getattr(load,'ev',None),'setup_phase','NOT_STARTED'),
                 'error':failure_name(error)}
        if isinstance(error, ssl.SSLError):
            # Fixed enum stage and OpenSSL codes only; never serialize error text, URL or bearer.
            primary['tlsStage'] = getattr(load, 'tls_phase', 'NOT_SET')
            primary['sslReason'] = safe_code(getattr(error, 'reason', ''))
            primary['sslLibrary'] = safe_code(getattr(error, 'library', ''))
            value = getattr(error, 'verify_code', None)
            primary['sslVerifyCode'] = value if isinstance(value, int) else None
    finally:
        mark('CLOSE_OWNED_RESOURCES')
        errors=[]
        try:
            errors=await load.close()
        except BaseException as error:
            errors.append('close_boundary:'+type(error).__name__)
        if errors:
            load.failure = 'OWNED_RESOURCE_CLEANUP_FAILED'; result = 'CLEANUP_FAILED'; code = 1
        mark('FINAL_ORDERS')
        rows=getattr(load,'rows',{})
        for row in rows.values():
            if row.get('state') in ('INTAKE_STARTED', 'ACCEPTED'):
                row['state']='INTERRUPTED_REQUIRES_EXTERNAL_READBACK'
        evidence=getattr(load,'ev',None)
        if evidence is not None and hasattr(evidence,'root') and rows:
            try: evidence.orders(list(rows.values()))
            except BaseException as error: write_errors.append('orders.csv:'+type(error).__name__)
        mark('CLOSE_EVIDENCE_HANDLES')
        if evidence is not None:
            try: write_errors.extend(evidence.close())
            except BaseException as error: write_errors.append('evidence_close:'+type(error).__name__)
        mark('RESULT')
        summary={'format':'qf-summit-b-load-observation-v1','runId':cfg['runId'],'candidateCommit':cfg['candidateCommit'],
                 'scenario':cfg['scenario'],'status':result,'at':STAMP(),
                 'plannedFormal':PER_WINDOW*(3 if cfg['scenario']=='application-ceiling' else 1),
                 'populationValidated':getattr(load,'setup_complete',False),
                 'independentScoreComputedByDriver':False,'kernelEgressIsolation':False}
        if getattr(load,'setup_complete',False):
            try: summary.update(load.summary(result))
            except BaseException as error: write_errors.append('summary:'+type(error).__name__)
        summary.update(primaryFailure=primary,phases=phases,cleanupErrors=errors,
                       cleanupStages=getattr(load,'cleanup_report',[]),writeErrors=write_errors,
                       pythonThreadForceStopClaimed=False,outerOwnedProcessSupervisorRequired=True)
        if write_errors:
            code=1; result='FINALIZATION_FAILED'; summary['status']=result
        if not write_result('RESULT.json',summary): code=1
        mark('MANIFEST')
        inventory = []
        try:
            for path in output.iterdir():
                if path.is_file() and path.name != 'MANIFEST.json':
                    try: inventory.append({'file':path.name,'bytes':path.stat().st_size,'sha256':sha_file(path)})
                    except BaseException as error: write_errors.append('inventory:'+type(error).__name__)
        except BaseException as error: write_errors.append('inventory_directory:'+type(error).__name__)
        if write_errors: code=1; result='FINALIZATION_FAILED'
        if not write_result('MANIFEST.json',{'format':'qf-summit-b-load-evidence-v1','runId':cfg['runId'],
                'candidateCommit':cfg['candidateCommit'],'status':result,'files':inventory,'writeErrors':write_errors,
                'primaryFailure':primary,'cleanupErrors':errors,'phases':phases,
                'privateSignedMediaUrlsFile':'media-redirects.private.jsonl','sessionTokensWritten':False}): code=1
        if write_errors: print('LOAD_DRIVER_EVIDENCE_FINALIZATION_FAILED',file=sys.stderr)
    return code


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config', type=Path, required=True)
    parser.add_argument('--config-sha256', required=True)
    parser.add_argument('--execute', action='store_true')
    parser.add_argument('--out', type=Path)
    args = parser.parse_args()
    try:
        cfg = public_config(args.config, args.config_sha256)
        if not args.execute:
            print(json.dumps(plan(cfg), indent=2)); return 0
        need(args.out is not None, 'C_PRIVATE_OUTPUT_REQUIRED')
        output = local_path(str(args.out))
        need(output.is_relative_to(local_path(cfg['workRoot'])) and output.is_dir() and not any(output.iterdir()),
             'EMPTY_D_AUDIT_OUTPUT_REQUIRED')
        return asyncio.run(run(cfg, output))
    except BaseException as error:
        print('LOAD_DRIVER_FAIL_CLOSED '+failure_name(error), file=sys.stderr)
        return 1


if __name__ == '__main__':
    sys.exit(main())
