"""Verify evidence for narrowly scoped production checks with zero business writes."""
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import uuid


MODE = 'read-only-production'
SMOKE = 'release-smoke'
LOGIN = 'read-only-login'
LOGIN_CASES = {
    'cloudExistingLogin', 'selfHostedExistingLoginDuringPause', 'legacyGooglePreserved',
    'cloudUnknownCannotRegister', 'conflictCannotRegister', 'verifiedNewRegistration',
    'sharedFlowAcrossApis', 'duplicateRegistrationRewardOnce', 'rolloutPauseAndExpiry',
}
LOGIN_STEPS = ('publicAccess', 'nativeEmail', 'google', 'hostedCloud', 'authenticationBoundary')
LOGIN_WITNESSES = ('begin', 'google', 'hosted', 'protected', 'end')
LOGIN_SERVER_PATH = re.compile(
    r'Qingfeng_AI_Music/qf-server/src/(?:main|test)/java/com/qingfeng/music/server/'
    r'(?:config|security|web/publicapi)/(?:Logto|NativeAuth|GoogleAuth|GoogleOAuth|NewRegistrationRollout)'
    r'[A-Za-z0-9]*\.java'
)
LOGIN_OPERATOR_PATHS = {
    'scripts/singer-registration-rollout.py', 'scripts/singer_login_canary.py',
    'scripts/singer_readonly_canary.py', 'scripts/singer-release.py', 'scripts/singer-release.md',
    'scripts/test_singer_readonly_canary.py', 'scripts/test_singer_release.py',
}
CATALOG_STEPS = ('normalBusiness', 'privateCatalog', 'ordinaryCatalog')
METHODS = {'card', 'apple_pay', 'wechat_pay', 'paypal'}


def require(condition, reason):
    if not condition:
        raise ValueError('Read-only canary: ' + reason)


def is_hash(value):
    return isinstance(value, str) and re.fullmatch(r'[0-9a-f]{64}', value) is not None


def is_count(value, expected):
    return type(value) is int and value == expected


def mode(plan):
    value = plan.get('publicCanaryMode', 'full')
    require(value in ('full', MODE, SMOKE, LOGIN), 'unknown production mode')
    return value


def evidence_bytes(folder, metadata, name):
    root = folder.parent.resolve()
    relative = Path(metadata[name + 'Path'])
    path = (root / relative).resolve(strict=True)
    require(not relative.is_absolute() and path.is_relative_to(root / 'evidence'), 'evidence outside release')
    raw = path.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == metadata[name + 'Sha256'], name + ' digest mismatch')
    return raw


def read_proof(folder, plan, name):
    report = json.loads(evidence_bytes(folder, plan, name))
    require(report.get('result') == 'PASS' and all(report.get(k) == plan[k] for k in
            ('sourceCommit', 'jarSha256')), name + ' identifies a different build or failed')
    return report


def is_login_asset(asset):
    return (isinstance(asset, dict) and isinstance(asset.get('path'), str)
            and re.fullmatch(r'/assets/[A-Za-z0-9][A-Za-z0-9_.-]{0,200}\.(?:js|css)', asset['path'])
            and is_hash(asset.get('sha256')))


def verify_login_artifact_scope(classification):
    paths = classification['changedPaths']
    require(bool(paths) and not classification['databaseChanges']
            and any(LOGIN_SERVER_PATH.fullmatch(path) for path in paths)
            and all(LOGIN_SERVER_PATH.fullmatch(path) or path in LOGIN_OPERATOR_PATHS
                    or path.startswith('Qingfeng_AI_Music/deploy/logto/') for path in paths),
            'strict login window has unrelated or database changes')


def verify_login_window(plan):
    require(plan.get('writerGuardMode') == 'registered-v87' and plan.get('observedSchemaVersion') == '87'
            and plan.get('requiresExclusiveDdl') is False and plan.get('workerBeforePublicA', False) is False,
            'continuous login release requires the unmodified registered V87 schema')
    require(type(plan.get('paymentNewOrders')) is bool and type(plan.get('generationNewRequests')) is bool,
            'live payment and generation admission baselines must be explicit')
    require(is_hash(plan.get('selfHostedOwnerBaselineSha256')), 'missing pre-expansion owner snapshot')
    worker = plan.get('unchangedWorker', {})
    require(type(worker.get('mainPid')) is int and worker['mainPid'] > 1
            and isinstance(worker.get('invocationId'), str) and re.fullmatch(r'[0-9a-f]{32}', worker['invocationId'])
            and is_hash(worker.get('jarSha256')) and worker['jarSha256'] == plan['rollback']['B']['worker']['previousJarSha256'],
            'missing planned baseline for the existing generation worker')


def verify_login_continuity(plan, observations, node, *, rollback=False):
    require(observations.get('paymentPaused') is (not plan['paymentNewOrders'])
            and observations.get('newWorkIntakePaused') is (not plan['generationNewRequests']),
            'payment or generation admission changed')
    if node == 'B':
        worker = observations.get('unchangedWorker', {})
        expected = plan['unchangedWorker']
        require(all(worker.get(key) == expected[key] for key in ('mainPid', 'invocationId', 'jarSha256'))
                and worker.get('sourceCommit') == plan['productionCommit'] and worker.get('healthy') is True
                and worker.get('openedJar') is True and worker.get('accepting') is True,
                'active generation worker changed or no longer accepts work')
    if rollback:
        require(is_count(observations.get('registrationPercentage'), 0)
                and observations.get('selfHostedOwnerSha256') == plan['selfHostedOwnerBaselineSha256'],
                'application rollback is only safe before admitting additional self-hosted identities')


def verify_login_backup(plan, observations, node):
    require(observations.get('appSha256') == plan['rollback'][node]['api']['previousJarSha256']
            and isinstance(observations.get('runtimeBackup'), str) and bool(observations['runtimeBackup']),
            'missing backup of the observed API runtime')
    if node == 'A':
        snapshot = observations.get('databaseRestore', {})
        require(snapshot.get('stage') == 'ISOLATED_RESTORE_PASS' and snapshot.get('allRowValuesExact') is True
                and snapshot.get('productionSocketAccess') is False
                and all(is_hash(snapshot.get(key)) for key in ('manifestSha256', 'cipherSha256')),
                'missing isolated database snapshot restoration proof')


def verify_plan(folder, plan):
    if mode(plan) == LOGIN:
        verify_login_window(plan)
        require(plan.get('releaseMode') == 'strict' and is_count(plan.get('canaryMaxCredits'), 0),
                'login canary requires strict release and zero credits')
        require(plan.get('candidateRef') == 'refs/tags/singer-production-' + plan['sourceCommit']
                and isinstance(plan.get('operatorCommit'), str)
                and re.fullmatch(r'[0-9a-f]{40}', plan['operatorCommit']),
                'login canary requires an independently pinned production reference')
        require(type(plan.get('localGoogleEnabled')) is bool, 'local Google scope must be explicit')
        require(is_login_asset(plan.get('loginCanaryAsset')), 'invalid pinned login asset')
        require(str(uuid.UUID(plan['canaryRequestId'])) == plan['canaryRequestId'], 'invalid request ID')
        proof = read_proof(folder, plan, 'loginAcceptanceEvidence')
        cases = proof.get('cases', {})
        require(proof.get('environment') == 'isolated' and evidence_bytes(folder, proof, 'testLog')
                and isinstance(cases, dict) and set(cases) == LOGIN_CASES
                and all(result == 'PASS' for result in cases.values()),
                'incomplete exact-build login acceptance')
        return
    if mode(plan) == SMOKE:
        require(plan.get('releaseMode') in ('fast', 'standard') and is_count(plan.get('canaryMaxCredits'), 0),
                'smoke requires a fast or standard release with zero credits')
        require(str(uuid.UUID(plan['canaryRequestId'])) == plan['canaryRequestId'], 'invalid request ID')
        return
    if mode(plan) != MODE:
        return
    require(plan.get('paymentNewOrders') is True and is_count(plan.get('canaryMaxCredits'), 0),
            'open sales and a zero credit budget are required')
    request_id = plan['canaryRequestId']
    require(str(uuid.UUID(request_id)) == request_id, 'invalid approved request ID')
    require(all(is_hash(plan.get(k)) for k in ('privateOfferOwnerSha256', 'ordinaryCatalogBaselineSha256')),
            'missing target or ordinary catalog baseline')
    offers = plan['privateOfferQuotes']
    require(set(offers) == METHODS, 'incomplete approved payment methods')
    for offer in offers.values():
        require(re.fullmatch(r'(?:0|[1-9][0-9]*)\.[0-9]{2}', offer['amount'])
                and offer['amount'] != '0.00' and offer['currency'] in ('USD', 'GBP', 'CNY')
                and is_count(offer['credits'], 1) and is_count(offer['maximumPurchases'], 1),
                'invalid private quote')
    phone = read_proof(folder, plan, 'coreEvidence')
    generated = read_proof(folder, plan, 'generationEvidence')
    private = read_proof(folder, plan, 'privateCatalogEvidence')
    for run in (phone, generated):
        require(run.get('jarRehashedAfterBrowser') is True and run.get('ownedProcessesStopped') is True
                and run['browserResult'].get('engine') == 'webkit', 'incomplete final-artifact run')
    web = phone['browserResult']
    accounts = web['twoAuthenticatedAccounts']
    require(all(accounts.get(k) is True for k in ('distinctCreators', 'firstLibraryOwnOnly',
                'secondLibraryOwnOnly', 'firstHistoryOwnOnly', 'secondHistoryEmpty')), 'two-account isolation')
    download = web['download']
    require(web['lyrics'].get('restoredAfterReload') is True and web['playback']['playedSeconds'] > 0
            and download['before'] - download['after'] == download['price'] > 0
            and download['repeat'] == download['after'], 'playback, refresh or repeat download')
    song = generated['browserResult']['generatedWork']
    supplier = song['supplier']
    audit = generated['ledgerAudit']
    require(song['origin'] == 'GENERATED' and song['states'][-1:] == ['SUCCEEDED']
            and is_count(supplier.get('submitted'), 1) and song['play']['played'] > 0
            and song['mediaBytes'] == supplier['byteSize'] > 0 and is_hash(song['sha256'])
            and song['sha256'] == supplier['sha256'] and song['balanceBefore'] > song['balanceAfter']
            and is_count(audit.get('musicDebits'), 1) and is_count(audit.get('downloadDebits'), 1)
            and is_count(audit.get('orderWrites'), 0) and is_hash(audit.get('sourceSha256')),
            'generated work, download or ledger evidence')
    require(phone.get('privateCatalogEvidenceSha256') == plan['privateCatalogEvidenceSha256']
            and phone['database']['uuid'] == private['targetDatabaseUuid']
            and private.get('jarRehashedAfter') is True and private.get('distinctLocalAccounts') is True
            and private.get('actorsHaveNoPaidMembership') is True and private['before'] == private['after']
            and all(is_count(private.get(k), 0) for k in ('createdOrders', 'ledgerDelta', 'paidMembershipDelta',
                    'externalGatewayNetworkCalls', 'checkoutRequestsSent')), 'catalog or business write evidence')
    require(any(case.get('expiryActive') is True and case.get('privateOffers') == offers
                for case in private['modes'].values()), 'approved prices were not exercised on the exact package')


def check_no_writes(data):
    require(data.get('productionGeneration') is False and is_count(data.get('paymentOrderWrites'), 0)
            and is_count(data.get('creditDebits'), 0), 'unexpected or unmeasured production writes')


def check_login_no_writes(data):
    check_no_writes(data)
    require(all(is_count(data.get(key), 0) for key in ('accountWrites', 'registrationRewardGrants',
                'verificationMessagesSent')), 'unexpected or unmeasured authentication writes')


def verify_login_receipt(plan, receipt):
    require(receipt.get('mode') == LOGIN and receipt.get('requestId') == plan['canaryRequestId'],
            'wrong login canary request')
    check_login_no_writes(receipt)
    require(not {'creationId', 'workId', 'generationAttempted', 'downloadAttempted'}.intersection(receipt),
            'login canary contains a business write or download attempt')
    steps = receipt.get('steps', {})
    require(isinstance(steps, dict) and set(steps) == set(LOGIN_STEPS)
            and all(isinstance(steps[key], dict) and steps[key].get('status') == 'PASS' for key in LOGIN_STEPS),
            'incomplete public login observations')
    public, email, google, cloud, protected = (steps[key] for key in LOGIN_STEPS)
    require(public.get('httpsStatus') == 200 and public.get('candidateAssetsVerified') is True,
            'public entry or candidate assets failed')
    require(all(step.get('authenticated') is False and step.get('noStore') is True
                for step in (email, google, cloud)), 'auth status was not anonymous and uncacheable')
    require(email.get('emailCodeEnabled') is True and email.get('emailCodePreferred') is True
            and google.get('enabled') is True and cloud.get('enabled') is True
            and protected.get('protectedStatus') in (401, 403), 'public login path or auth boundary unavailable')


def verify_login_node(plan, observations):
    check_login_no_writes(observations)
    require(observations.get('canaryMode') == LOGIN
            and observations.get('witnessedPhases') == list(LOGIN_WITNESSES),
            'official A login requests were not independently witnessed')
    verify_login_runtime(plan, observations)


def verify_login_runtime(plan, observations):
    require(observations.get('sharedLoginState') is True and observations.get('cloudRouting') is True
            and observations.get('selfHostedEmailReady') is True
            and is_count(observations.get('registrationPercentage'), 0)
            and observations.get('localGoogleEnabled') is plan['localGoogleEnabled'],
            'login runtime does not match the approved closed registration configuration')


def verify_smoke(plan, receipt):
    require(receipt.get('mode') == SMOKE and receipt.get('requestId') == plan['canaryRequestId'],
            'wrong smoke request')
    check_no_writes(receipt)
    require(not {'creationId', 'workId'}.intersection(receipt), 'smoke must be read-only')
    require(receipt.get('publicStatus') == 200 and receipt.get('candidateAssetsVerified') is True,
            'public entry or candidate assets failed')


def verify_receipt(plan, receipt, ended):
    require(receipt.get('mode') == MODE and receipt['requestId'] == plan['canaryRequestId'],
            'wrong production journey or request')
    check_no_writes(receipt)
    require(not {'creationId', 'workId', 'generationAttempted', 'downloadAttempted'}.intersection(receipt),
            'read-only execution contains a creation or download attempt')
    steps = receipt['steps']
    require(set(steps) == {'publicAccess', 'authenticationBoundary', *CATALOG_STEPS}
            and all(step.get('status') == 'PASS' for step in steps.values()), 'incomplete production observations')
    auth = steps['authenticationBoundary']
    require(steps['publicAccess'].get('httpsStatus') == 200 and auth.get('anonymousAuthenticated') is False
            and auth.get('protectedStatus') in (401, 403), 'anonymous access boundary')
    normal, private, ordinary = (steps[k] for k in CATALOG_STEPS)
    require(normal.get('limited') is False and normal.get('monthly') is True and normal.get('annual') is True,
            'normal membership availability')
    allowed = ('authenticated-catalog-get', 'candidate-services-read-only')
    require(private.get('source') in allowed and ordinary.get('source') in allowed, 'unknown catalog source')
    expiry = dt.datetime.fromisoformat(private['expiresAt'].replace('Z', '+00:00'))
    require(expiry.tzinfo is not None and expiry > ended and private.get('ownerSha256') == plan['privateOfferOwnerSha256']
            and private.get('offers') == plan['privateOfferQuotes'], 'target, expiration or quote differs')
    for offer in private['offers'].values():
        require(is_count(offer.get('credits'), 1) and is_count(offer.get('maximumPurchases'), 1),
                'unexpected credits or purchase limit')
    require(is_hash(ordinary.get('ownerSha256')) and ordinary['ownerSha256'] != private['ownerSha256']
            and ordinary.get('catalogSha256') == plan['ordinaryCatalogBaselineSha256']
            and ordinary.get('memberPacks') is True and is_count(ordinary.get('privateOffers'), 0),
            'ordinary account or ordinary catalog changed')


def verify_node(observations, receipt):
    check_no_writes(observations)
    require(observations.get('canaryMode') == MODE and observations.get('witnessedPhases') == ['begin', 'end'],
            'official A start and finish were not witnessed')
    catalogs = {key: receipt['steps'][key] for key in CATALOG_STEPS}
    encoded = json.dumps(catalogs, sort_keys=True, separators=(',', ':')).encode()
    require(observations.get('catalogEvidenceSha256') == hashlib.sha256(encoded).hexdigest(),
            'A catalog observations do not match the window receipt')
