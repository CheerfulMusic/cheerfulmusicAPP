"""Make only anonymous official-site GET requests during a strict login release."""
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import sys
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, Request, build_opener
import uuid

from singer_readonly_canary import LOGIN, is_login_asset, require, verify_login_receipt


ORIGIN = 'https://cheerfulmusic.com'
NATIVE = '/api/public/auth/native/status'
PROBES = {
    'begin': NATIVE, 'google': '/api/public/auth/google/status',
    'hosted': '/api/public/auth/logto/status', 'protected': '/api/app/credits', 'end': NATIVE,
}
NO_WRITES = dict(productionGeneration=False, paymentOrderWrites=0, creditDebits=0,
                 accountWrites=0, registrationRewardGrants=0, verificationMessagesSent=0)


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def get(client, path, affinity='', params=None):
    target = ORIGIN + path
    if params:
        target += '?' + urlencode(params)
    headers = {'Cache-Control': 'no-cache', 'Accept-Encoding': 'identity'}
    if affinity:
        headers['Cookie'] = 'SERVERID=' + affinity
    try:
        response = client.open(Request(target, headers=headers, method='GET'), timeout=8)
    except HTTPError as error:
        response = error
    with response:
        require(response.geturl() == target, 'official URL changed')
        return response.status, response.headers, response.read(16 * 1024 * 1024 + 1)


def status_payload(result, keys):
    status, headers, body = result
    require(status == 200 and headers.get_content_type() == 'application/json', 'bad auth status')
    data = json.loads(body)
    require(isinstance(data, dict) and not {'email', 'phoneMasked', 'name'}.intersection(data),
            'status is not anonymous')
    directives = {directive.strip().lower() for directive in headers.get('Cache-Control', '').split(',')}
    return dict({key: data.get(key) for key in keys}, noStore='no-store' in directives, status='PASS')


def observe(plan, affinity, client):
    require(re.fullmatch(r'[A-Za-z0-9._|%+/=:-]{1,512}', affinity), 'invalid anonymous affinity')
    entry_status, entry_headers, entry = get(client, '/', affinity)
    require(entry_status == 200 and entry_headers.get_content_type() == 'text/html', 'official entry unavailable')
    asset = plan['loginCanaryAsset']
    require(is_login_asset(asset) and asset['path'].encode() in entry,
            'planned candidate asset is not referenced by the entry')
    asset_status, _, asset_body = get(client, asset['path'], affinity)
    require(asset_status == 200 and len(asset_body) <= 16 * 1024 * 1024
            and hashlib.sha256(asset_body).hexdigest() == asset['sha256'], 'candidate asset hash differs')
    responses = {phase: get(client, route, affinity, {'rc_request_id': plan['canaryRequestId'], 'rc_phase': phase})
                 for phase, route in PROBES.items()}
    email_keys = ('authenticated', 'emailCodeEnabled', 'emailCodePreferred')
    provider_keys = ('authenticated', 'enabled')
    start, end = (status_payload(responses[phase], email_keys) for phase in ('begin', 'end'))
    require(start == end, 'anonymous native auth status changed during canary')
    return {
        'publicAccess': dict(status='PASS', httpsStatus=entry_status, candidateAssetsVerified=True),
        'nativeEmail': start, 'google': status_payload(responses['google'], provider_keys),
        'hostedCloud': status_payload(responses['hosted'], provider_keys),
        'authenticationBoundary': dict(status='PASS', protectedStatus=responses['protected'][0]),
    }


def run(window, affinity_path):
    start = dt.datetime.now(dt.timezone.utc)
    plan = json.loads((window / 'plan.json').read_text())
    commit, jar, lock = (os.environ[key] for key in ('QF_RELEASE_COMMIT', 'QF_JAR_SHA256', 'QF_LOCK_OWNER'))
    require((commit, jar) == (plan['sourceCommit'], plan['jarSha256']) and re.fullmatch('[a-f0-9]{40}', lock)
            and os.environ.get('QF_RELEASE_NODE') == 'A' and plan.get('publicCanaryMode') == LOGIN
            and str(uuid.UUID(plan['canaryRequestId'])) == plan['canaryRequestId'], 'wrong active release')
    require(affinity_path.is_file() and not affinity_path.is_symlink()
            and affinity_path.stat().st_mode & 0o077 == 0, 'affinity file must be private')
    cookie = affinity_path.read_text().strip()
    require(cookie.startswith('SERVERID='), 'missing anonymous SERVERID')
    steps = observe(plan, cookie.removeprefix('SERVERID='), build_opener(NoRedirect()))
    receipt = dict(NO_WRITES, mode=LOGIN, node='A', officialHost='cheerfulmusic.com', status='PASS',
                   sourceCommit=commit, jarSha256=jar, owner=lock, requestId=plan['canaryRequestId'],
                   paymentNewOrders=plan.get('paymentNewOrders', False), steps=steps,
                   startedAt=start.isoformat(), completedAt=dt.datetime.now(dt.timezone.utc).isoformat())
    verify_login_receipt(plan, receipt)
    print(json.dumps(receipt))


if __name__ == '__main__':
    run(Path(sys.argv[1]), Path(sys.argv[2]))
