#!/usr/bin/env python3
"""Run one authenticated A-window journey on the official website and write a resumable receipt."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import socket
import stat
import sys
import tempfile
import time
import uuid
import zipfile
from urllib.parse import urlsplit


HOST = 'cheerfulmusic.com'
ORIGIN = 'https://' + HOST
SCHEME = 'singer.public-canary.v1'
STEPS = ('login', 'ordersClosed', 'twoUserIsolation', 'lyricsSaved', 'generation',
         'refreshRecovery', 'playback', 'download', 'singleDebit')
LYRICS = '[Verse]\n朝阳沿着小路升起\n[Chorus]\n海风把歌声送向远方'


class Stop(Exception):
    """Only fixed, nonsensitive reason codes may be included in receipts."""


def need(condition, code):
    if not condition:
        raise Stop(code)


def utc():
    return datetime.now(timezone.utc).isoformat(timespec='seconds').replace('+00:00', 'Z')


def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def write(path, data):
    with tempfile.NamedTemporaryFile('w', dir=path.parent, delete=False, encoding='utf-8') as out:
        try:
            json.dump(data, out, ensure_ascii=False, sort_keys=True, indent=2)
            out.write('\n')
            out.flush()
            os.fsync(out.fileno())
            os.replace(out.name, path)
        finally:
            Path(out.name).unlink(missing_ok=True)


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def opaque(value):
    need(isinstance(value, str) and re.fullmatch(r'[A-Za-z0-9_-]{1,120}', value), 'unexpected_object_id')
    return value


def credit(value):
    need(type(value) is int and value >= 0, 'invalid_credit_amount')
    return value


def private_token(path, affinity=False):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), 'r', encoding='ascii') as file:
        meta = os.fstat(file.fileno())
        need(stat.S_ISREG(meta.st_mode) and stat.S_IMODE(meta.st_mode) == 0o600 and meta.st_uid == os.getuid(),
             'routing_file_must_be_owner_only')
        value = file.read(1026)
        need(len(value) <= 1024, 'routing_file_too_large')
        value = value.rstrip('\r\n')
        if affinity:
            match = re.fullmatch(r'SERVERID=([A-Za-z0-9._|%+/=:-]{1,512})', value)
            need(match, 'only_anonymous_serverid_is_allowed')
            return match.group(1)
        need(re.fullmatch(r'[A-Za-z0-9_-]{24,256}', value), 'invalid_routing_token')
        return value


def scoped_header(context, page, token, origin=ORIGIN):
    devtools = context.new_cdp_session(page)
    def paused(event):
        request = event['request']
        url = urlsplit(request['url'])
        args = {'requestId':event['requestId']}
        if (url.scheme, url.netloc) == (urlsplit(origin).scheme, urlsplit(origin).netloc):
            headers = [{'name':k, 'value':v} for k,v in request['headers'].items()
                       if k.lower() != 'x-qf-release-canary']
            args['headers'] = [*headers, {'name':'X-QF-Release-Canary', 'value':token}]
        # CDP overrides apply to one HTTP request. Redirect targets get their own request.
        devtools.send('Fetch.continueRequest', args)
    devtools.on('Fetch.requestPaused', paused)
    devtools.send('Fetch.enable', {'patterns':[{'urlPattern':origin+'/*','requestStage':'Request'}]})
    return devtools


def receipt(binding, request_id=None):
    return {**binding, 'schema': SCHEME, 'mode': 'live', 'officialHost': HOST, 'node': 'A',
            'requestId': request_id or str(uuid.uuid5(uuid.NAMESPACE_URL, ORIGIN + '/' + binding['owner'])),
            'startedAt': utc(), 'completedAt': None, 'status': 'RUNNING',
            'steps': {name: {'status': 'UNVERIFIED'} for name in acceptance_steps(binding)}}


def acceptance_steps(binding):
    return tuple('ordersOpen' if name == 'ordersClosed' and binding.get('paymentNewOrders') is True else name
                 for name in STEPS)


def local_isolation(path, binding):
    report = read(path)
    summary = report.get('browserResult', {})
    checks = summary.get('twoAuthenticatedAccounts', {})
    need(all(report.get(k) == binding[k] for k in ('sourceCommit', 'jarSha256'))
         and report.get('result') == 'PASS' and report.get('jarRehashedAfterBrowser') is True
         and all(checks.get(k) is True for k in ('distinctCreators', 'firstLibraryOwnOnly', 'secondLibraryOwnOnly')),
         'two_user_final_artifact_evidence_missing')
    return {'source': 'isolated-final-jar', 'evidenceSha256': sha(path)}


def route_matches(path, record):
    if not path.is_file():
        return False
    try:
        route = read(path)
    except (ValueError, OSError):
        return False
    return all(route.get(k) == record[k] for k in ('node', 'owner', 'sourceCommit', 'jarSha256', 'requestId')) and (
        route.get('phase') == 'begin' and route.get('status') == 'PASS')


def purchase_controls(fetch, new_orders=False):
    if new_orders:
        endpoint = '/api/app/stripe/membership'
        membership = fetch(endpoint)
        for key, query in (('pricing', ''), ('annualPricing', '?annual=true')):
            pricing = membership.get(key)
            if isinstance(pricing, dict) and pricing.get('needsCheck') is True:
                # Match the membership page's price lookup after a restart. This endpoint creates no order.
                membership = fetch(endpoint + '/pricing/check' + query, 'POST', {})
        need(membership.get('available') is True and membership.get('annualAvailable') is True,
             'membership_sales_closed_or_unknown')
        for key, required in (('paymentMethods', {'card', 'apple_pay', 'paypal', 'wechat_pay'}),
                              ('annualPaymentMethods', {'card', 'apple_pay', 'paypal'})):
            methods = membership.get(key)
            need(isinstance(methods, list) and all(isinstance(method, dict) for method in methods),
                 'membership_channel_invalid:' + key)
            enabled = {method.get('id') for method in methods if method.get('enabled') is True}
            missing = required - enabled
            need(not missing, 'membership_channel_closed_or_unknown:' + key + ':' + ','.join(sorted(missing)))
        # Top-ups depend on this user's paid period; membership availability describes the sales channels.
        return {'monthly': True, 'annual': True, 'orderWrites': 0}
    flags = {}
    for provider in ('payments', 'stripe', 'paypal'):
        catalog = fetch('/api/app/' + provider + '/catalog')
        need(catalog.get('enabled') is False and all(m.get('enabled') is False for m in
             catalog.get('paymentMethods', [])), 'new_order_catalog_open_or_unknown')
        flags[provider] = False
    membership = fetch('/api/app/stripe/membership')
    need(membership.get('available') is False and membership.get('annualAvailable') is False,
         'membership_sales_open_or_unknown')
    for key, required in (('paymentMethods', {'card','apple_pay','paypal','wechat_pay'}),
                          ('annualPaymentMethods', {'card','apple_pay','paypal'})):
        methods = membership.get(key)
        need(isinstance(methods, list) and required <= {m.get('id') for m in methods}
             and all(m.get('enabled') is False for m in methods), 'membership_channel_open_or_unknown')
    return {**flags, 'monthly': False, 'annual': False, 'orderWrites': 0}


def validate_quote(response, expected):
    quote = response.get('quote', {})
    need(response.get('code') == 'CREATION_QUOTE_REQUIRED' and quote.get('items') == {'MUSIC': expected}
         and credit(quote.get('total')) == expected, 'music_quote_changed')
    try:
        return str(uuid.UUID(quote['id']))
    except (KeyError, ValueError, TypeError):
        raise Stop('invalid_quote_id') from None


def milliseconds(deadline, limit=15):
    remaining = deadline - time.monotonic()
    need(remaining > 0, 'window_expired')
    return max(1, int(1000 * min(limit, remaining)))


class Journey:
    def __init__(self, page, record, save, route_file, max_credits, deadline, origin=ORIGIN):
        self.page, self.r, self.save, self.route = page, record, save, route_file
        self.limit, self.deadline, self.origin = max_credits, deadline, origin

    def step(self, name, **facts):
        self.r['steps'][name] = {'status': 'PASS', **facts}
        self.save()

    def request(self, path, method='GET', data=None, confirmation=None):
        # All API traffic travels through the same browser DNS rule, TLS session and login.
        need(path.startswith('/api/') and not path.startswith('//'), 'invalid_api_path')
        request = {'path': path, 'method': method, 'data': data, 'confirmation': confirmation,
                   'timeout': milliseconds(self.deadline), 'origin': self.origin}
        return self.page.evaluate("""async p => {
          if (location.origin !== p.origin) return [0, {}];
          const c = new AbortController(), timer = setTimeout(() => c.abort(), p.timeout);
          try {
            const options = {method:p.method, credentials:'same-origin', cache:'no-store',
              redirect:'error', signal:c.signal, headers:{Accept:'application/json'}};
            if(p.method !== 'GET') {
              const token = await fetch('/api/public/csrf', {cache:'no-store', signal:c.signal,
                credentials:'same-origin', redirect:'error'}).then(r=>r.json());
              if(!token.token) return [0,{}];
              options.headers['X-XSRF-TOKEN']=token.token;
              options.headers['Content-Type']='application/json';
              if(p.confirmation) options.headers['X-Creation-Confirmation']=p.confirmation;
              options.body=JSON.stringify(p.data);
            }
            const r=await fetch(p.path,options);
            return [r.status, await r.json().catch(()=>({}))];
          } finally {clearTimeout(timer)}
        }""", request)

    def api(self, path, method='GET', data=None):
        status, body = self.request(path, method, data)
        need(200 <= status < 300, 'business_http_' + str(status))
        return body

    def marker(self, path, phase):
        return self.api(path + '?rc_request_id=' + self.r['requestId'] + '&rc_phase=' + phase)

    def pause(self, seconds=2):
        self.page.wait_for_timeout(milliseconds(self.deadline, seconds))

    def authenticate(self):
        self.page.goto(self.origin + '/zh/', wait_until='domcontentloaded', timeout=milliseconds(self.deadline, 25))
        print('请在独立浏览器打开官网登录入口，用获准的项目账号完成邀请、登录和所需的人证。', file=sys.stderr, flush=True)
        while True:
            if self.page.url.startswith(self.origin + '/'):
                invite = self.api('/api/public/invite/status')
                if invite.get('admitted') is True:
                    for provider in ('native','google','logto'):
                        status, view = self.request('/api/public/auth/' + provider + '/status')
                        if status == 200 and view.get('authenticated') is True:
                            creator = opaque(self.api('/api/public/session', 'POST', {}).get('creatorId'))
                            digest = hashlib.sha256((self.r['requestId'] + creator).encode()).hexdigest()
                            prior = self.r.get('accountFingerprint')
                            need(not prior or prior == digest, 'resume_account_changed')
                            self.r['accountFingerprint'] = digest
                            self.step('login', provider=provider, inviteAdmitted=True)
                            return
            self.pause(3)

    def authorize_route(self):
        self.marker('/api/app/credits', 'begin')
        self.r['waitingFor'] = 'aRouteReceipt'
        self.save()
        while not route_matches(self.route, self.r):
            self.pause(1)
        self.r.pop('waitingFor', None)
        self.r['beginRouteReceiptSha256'] = sha(self.route)
        self.save()

    def prepare(self):
        work = self.api('/api/app/works', 'POST', {'title':'灰度验收作品','recipient':'朋友','occasion':'重逢',
                        'story':'在海边散步','message':'将清晨的歌声送给远方','style':'民谣',
                        'draftKey':str(uuid.uuid5(uuid.NAMESPACE_URL, ORIGIN + '/work/' + self.r['owner']))})
        wid = opaque(work.get('id'))
        need(self.r.get('workId', wid) == wid, 'draft_replay_changed')
        self.r['workId'] = wid
        self.save()
        path = '/api/app/works/' + wid
        revisions = self.api(path + '/lyrics')
        same = [r for r in revisions if r.get('lyrics') == LYRICS]
        rev = same[0] if same else self.api(path + '/lyrics', 'POST', {'workVersion':work['version'],
                                                     'title':'灰度验收作品', 'lyrics':LYRICS})
        rid = opaque(rev.get('id'))
        if not rev.get('confirmed'):
            rev = self.api(path + '/lyrics/' + rid + '/confirm', 'POST', {})
        need(rev.get('confirmed') is True, 'lyrics_unconfirmed')
        self.step('lyricsSaved', workId=wid, revisionId=rid, method='manual-draft')
        return path, rid

    def generate(self, path, rid):
        key = str(uuid.uuid5(uuid.NAMESPACE_URL, ORIGIN + '/music/' + self.r['owner']))
        def rows():
            values = self.marker(path + '/generations', 'task')
            need(isinstance(values, list) and all(t.get('requestKey') == key for t in values),
                 'unexpected_generation_on_dedicated_work')
            need(len(values) <= 1, 'duplicate_generation_tasks')
            return values
        initial = rows()
        if not self.r.get('generationAttempted'):
            need(not initial, 'existing_attempt_without_budget_receipt')
            self.api(path + '/generations/preflight', 'POST', {'revisionId':rid})
            balances = self.api('/api/app/credits')
            music, download = credit(balances.get('musicCost')), credit(balances.get('downloadCost'))
            need(balances.get('enabled') is True and music > 0 and music + download <= self.limit,
                 'budget_or_pricing_unavailable')
            need(credit(balances.get('balance')) >= music + download
                 and credit(balances.get('downloadBalance')) >= download, 'insufficient_authorized_credits')
            if balances.get('perAudioDownload') is True:
                until = balances.get('memberMusicUntil')
                need(until and datetime.fromisoformat(until.replace('Z','+00:00')) > datetime.now(timezone.utc),
                     'active_music_membership_required')
            self.r.update(generationAttempted=True, balanceBefore=balances['balance'], musicCost=music,
                          downloadCost=download)
            self.save()  # Persist before sending. A lost response is resolved only by reading the task.
            data = {'revisionId':rid,'requestKey':key,'publishToDiscover':False,'useAudioReference':False}
            code, task = self.request(path + '/generations/submit', 'POST', data)
            if code == 428:
                approval = validate_quote(task, music)
                code, task = self.request(path + '/generations/submit', 'POST', data, approval)
            need(200 <= code < 300 and task.get('requestKey') == key, 'generation_submission_unconfirmed')
        states = self.r.setdefault('taskStates', [])
        while True:
            tasks = rows()
            if tasks:
                task = tasks[0]
                self.r['creationId'] = opaque(task.get('id'))
                state = opaque(task.get('status'))
                if not states or state != states[-1]:
                    states.append(state)
                    self.save()
                if state == 'SUCCEEDED':
                    break
                need(state not in ('FAILED','CANCELED','CANCELLED','ARCHIVE_FAILED','SUBMISSION_UNKNOWN'),
                     'generation_requires_reconciliation')
            self.pause(3)
        if not self.r.get('downloadAttempted'):
            balance = credit(self.api('/api/app/credits').get('balance'))
            need(self.r['balanceBefore'] - balance == self.r['musicCost'], 'generation_debit_mismatch')
            self.r['balanceAfterMusic'] = balance
        assets = [a for a in self.api(path + '/audio') if a.get('generationTaskId') == self.r['creationId']
                  and a.get('origin') == 'GENERATED']
        need(assets, 'generated_audio_missing')
        asset = next((a for a in assets if a.get('id') == task.get('assetId')), assets[0])
        self.step('generation', creationId=self.r['creationId'], taskCount=1, musicCredits=self.r['musicCost'])
        return opaque(asset.get('id')), credit(asset.get('byteSize'))

    def media(self, path, rid, aid, byte_size):
        url = self.origin + '/works/' + self.r['workId']
        self.page.goto(url, wait_until='domcontentloaded', timeout=milliseconds(self.deadline, 25))
        play = self.page.locator('button.result-play')
        play.wait_for(timeout=milliseconds(self.deadline))
        self.page.reload(wait_until='domcontentloaded', timeout=milliseconds(self.deadline, 25))
        play.wait_for(timeout=milliseconds(self.deadline))
        need(self.api(path + '/lyrics/' + rid).get('lyrics') == LYRICS, 'lyrics_not_restored')
        self.step('refreshRecovery', workId=self.r['workId'], revisionRestored=True)
        # Observe the actual audio object used by the product without substituting the media.
        self.page.evaluate("""() => { const original = HTMLMediaElement.prototype.play;
          window.singerCanaryPlayer = null; HTMLMediaElement.prototype.play = function(...args) {
            window.singerCanaryPlayer = this; return original.apply(this,args) } }""")
        play.click(timeout=milliseconds(self.deadline))
        self.page.wait_for_function("""() => {const p=window.singerCanaryPlayer; return p &&
          p.currentTime>0.1 && Number.isFinite(p.duration) && p.duration>0}""", timeout=milliseconds(self.deadline, 30))
        progress = self.page.evaluate("""() => { const p=window.singerCanaryPlayer;
            return {elapsedMs:Math.round(p.currentTime*1000),durationMs:Math.round(p.duration*1000)} }""")
        self.step('playback', **progress)
        access = path + '/audio/' + aid + '/download'
        before = self.api(access)
        if not self.r.get('downloadAttempted'):
            cost = credit(before.get('price'))
            need(cost <= self.r['downloadCost'] and (before.get('unlocked') is False or cost == 0),
                 'download_quote_changed')
            self.r.update(downloadAttempted=True, chargedDownloadCost=cost)
            self.save()
            if not before.get('unlocked'):
                need(self.api(access, 'POST', {}).get('unlocked') is True, 'download_unlock_unconfirmed')
        need(self.api(access).get('unlocked') is True, 'download_unlock_requires_reconciliation')
        button = self.page.locator('.song-result').get_by_role('button',name=re.compile(r'^(下载|Download)$', re.I))
        with self.page.expect_download(timeout=milliseconds(self.deadline, 30)) as downloading:
            button.click(timeout=milliseconds(self.deadline))
        file = downloading.value.path()
        need(file is not None and file.stat().st_size == byte_size and byte_size > 0, 'download_content_mismatch')
        self.step('download', assetId=aid, bytes=byte_size, sha256=sha(file))
        balance = credit(self.marker('/api/app/credits', 'end').get('balance'))
        need(self.r['balanceBefore'] - self.r['balanceAfterMusic'] == self.r['musicCost']
             and self.r['balanceAfterMusic'] - balance == self.r['chargedDownloadCost'], 'final_debit_mismatch')
        self.step('singleDebit', musicTransactions=1, musicCredits=self.r['musicCost'],
                  downloadCredits=self.r['chargedDownloadCost'], balanceBefore=self.r['balanceBefore'],
                  balanceAfterMusic=self.r['balanceAfterMusic'], balanceAfter=balance,
                  evidence='one matching task and signed-in balance changes')

    def run(self, isolation):
        self.step('twoUserIsolation', **local_isolation(isolation, self.r))
        self.authenticate()
        self.authorize_route()
        opened = self.r.get('paymentNewOrders') is True
        self.step('ordersOpen' if opened else 'ordersClosed', **purchase_controls(self.api, opened))
        path, rid = self.prepare()
        aid, size = self.generate(path, rid)
        self.media(path, rid, aid, size)


@contextmanager
def locked(path):
    with path.open('a') as handle:
        try:
            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Stop('another_canary_owns_receipt') from None
        yield


def execute(args):
    package = args.package.resolve(strict=True)
    commit = (package / 'source-commit.txt').read_text().strip()
    need(re.fullmatch('[a-f0-9]{40}', commit) and re.fullmatch('[a-f0-9]{40}', args.owner), 'invalid_window_binding')
    need(1 <= args.max_credits and 10 <= args.timeout_seconds <= 1800 and
         (args.a_tunnel_port is None or 0 < args.a_tunnel_port <= 65535),
         'invalid_window_limit')
    out = args.receipt.resolve()
    out.parent.mkdir(parents=True, exist_ok=True)
    jar = package / 'app.jar'
    with zipfile.ZipFile(jar) as archive:
        need(archive.read('BOOT-INF/classes/release-commit.txt').decode().strip() == commit,
             'jar_embedded_commit_mismatch')
    binding = {'sourceCommit': commit, 'jarSha256': sha(jar), 'owner': args.owner,
               'paymentNewOrders': getattr(args, 'payment_new_orders', False)}
    with locked(out.with_suffix(out.suffix + '.lock')):
        requested = str(args.request_id) if args.request_id else None
        record = read(out) if out.exists() else receipt(binding, requested)
        need(all(record.get(k) == v for k,v in binding.items()) and record.get('schema') == SCHEME
             and (not requested or record.get('requestId') == requested), 'existing_receipt_binding_changed')
        if record['status'] == 'PASS':
            return record
        need(record.get('maxCredits', args.max_credits) == args.max_credits and
             record.get('timeoutSeconds', args.timeout_seconds) == args.timeout_seconds,
             'existing_window_limits_changed')
        record.update(maxCredits=args.max_credits, timeoutSeconds=args.timeout_seconds)
        record.update(status='RUNNING', completedAt=None)
        record.pop('reason', None)
        save = lambda: write(out, record)
        save()
        def alarm(*_):
            raise Stop('window_expired')
        signal.signal(signal.SIGALRM, alarm)
        try:
            opened = datetime.fromisoformat(record['startedAt'].replace('Z','+00:00'))
            remaining = args.timeout_seconds - (datetime.now(timezone.utc) - opened).total_seconds()
            need(remaining > 0, 'window_expired')
            deadline = time.monotonic() + remaining
            signal.setitimer(signal.ITIMER_REAL, remaining)
            from playwright.sync_api import sync_playwright
            flags = ['--disable-quic']
            token = None
            if args.a_routing_token_file:
                token = private_token(args.a_routing_token_file)
                record['routing'] = 'public-ESA-ALB-scoped-header'
            elif args.a_affinity_file:
                affinity = private_token(args.a_affinity_file, affinity=True)
                record['routing'] = 'public-ESA-ALB-anonymous-affinity'
            else:
                with socket.create_connection(('127.0.0.1', args.a_tunnel_port), timeout=3):
                    pass
                flags += ['--no-proxy-server','--host-resolver-rules=MAP '+HOST+' 127.0.0.1:'+str(args.a_tunnel_port)]
                record['routing'] = 'verified-loopback-to-A-443'
            with sync_playwright() as pw:
                browser = pw.chromium.launch(headless=False, executable_path=args.chromium_executable, args=flags)
                context = browser.new_context(accept_downloads=True, locale='zh-CN', service_workers='block')
                try:
                    if args.a_affinity_file:
                        context.add_cookies([{'name':'SERVERID','value':affinity,'url':ORIGIN+'/','secure':True}])
                    page = context.new_page()
                    if token:
                        scoped_header(context, page, token)
                    Journey(page, record, save, args.route_receipt, args.max_credits, deadline).run(args.isolation_evidence)
                    need(all(record['steps'][k]['status'] == 'PASS' for k in acceptance_steps(binding)), 'incomplete_acceptance')
                    record['status'] = 'PASS'
                finally:
                    context.close()
                    browser.close()
        except (Exception, KeyboardInterrupt) as error:
            record.update(status='UNVERIFIED', reason=str(error) if isinstance(error, Stop) else type(error).__name__)
        finally:
            signal.alarm(0)
            record['completedAt'] = utc()
            save()
        return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('package','receipt','isolation-evidence','route-receipt'):
        parser.add_argument('--'+name, type=Path, required=True)
    parser.add_argument('--owner', required=True, help='Release mutex owner, a 40-hex Git object ID')
    parser.add_argument('--request-id', type=uuid.UUID, help='Operator-generated UUID for A access log attribution')
    route = parser.add_mutually_exclusive_group(required=True)
    route.add_argument('--a-routing-token-file', type=Path, help='0600 temporary ALB routing value for official HTTPS only')
    route.add_argument('--a-affinity-file', type=Path, help='0600 file containing only an anonymously issued SERVERID=value')
    route.add_argument('--a-tunnel-port', type=int, help='Verified loopback tunnel to A:443 with publicly trusted origin TLS')
    parser.add_argument('--max-credits', type=int, required=True, help='Approved combined music and download credits')
    parser.add_argument('--payment-new-orders', action='store_true', help='Verify approved membership sales are open without placing payment orders')
    parser.add_argument('--timeout-seconds', type=int, default=600)
    parser.add_argument('--chromium-executable', help='Optional installed Chromium/Chrome executable path')
    args = parser.parse_args()
    try:
        result = execute(args)
    except (Exception, KeyboardInterrupt) as error:
        result = {'status':'UNVERIFIED','reason':str(error) if isinstance(error, Stop) else type(error).__name__}
    print(json.dumps(result, ensure_ascii=False, sort_keys=True), flush=True)
    return 0 if result['status'] == 'PASS' else 2


if __name__ == '__main__':
    sys.exit(main())
