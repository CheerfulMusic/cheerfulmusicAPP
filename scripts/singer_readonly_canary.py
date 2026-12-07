"""Verify evidence for a payment-only production check with zero business writes."""
import datetime as dt
import hashlib
import json
from pathlib import Path
import re
import uuid


MODE = 'read-only-production'
SMOKE = 'release-smoke'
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
    require(value in ('full', MODE, SMOKE), 'unknown production mode')
    return value


def read_proof(folder, plan, name):
    root = folder.parent.resolve()
    relative = Path(plan[name + 'Path'])
    path = (root / relative).resolve(strict=True)
    require(not relative.is_absolute() and path.is_relative_to(root / 'evidence'), 'evidence outside release')
    raw = path.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == plan[name + 'Sha256'], name + ' digest mismatch')
    report = json.loads(raw)
    require(report.get('result') == 'PASS' and all(report.get(k) == plan[k] for k in
            ('sourceCommit', 'jarSha256')), name + ' identifies a different build or failed')
    return report


def verify_plan(folder, plan):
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
