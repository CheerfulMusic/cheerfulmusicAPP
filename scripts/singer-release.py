"""Control the US A/B release from an operator checkout. Use Python 3.11+."""
import argparse
import ast
import base64
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

from release_gate import HEX64, inspect_artifact, json_bytes, us_history_digest, us_release_history, verify_contract
from release_mutex import git, owner, release, window
from entry_cache import verify as verify_entry_cache
import singer_readonly_canary as readonly_canary
from release_profile import LEVELS, profile


# A/B route changes use the existing guarded US ALB controller. Node packets are
# window-specific, reviewed against each node's active systemd, web roots and schema.
# Rollback selects existing application/static/worker versions against the current schema.
PHASES = {
    'prestage': ('baseline', 'stage-both'),
    'deploy': ('baseline', 'backup-and-restore-drill', 'stage-both', 'hold-new-requests', 'verify-writer-guards', 'quiesce-writers',
               'migration-and-replica', 'verify-post-migration-guards',
               'drain-a', 'switch-api-a', 'verify-a', 'canary-a', 'verify-public-a', 'drain-b', 'drain-worker',
               'switch-worker-b', 'verify-worker-b', 'switch-api-b', 'verify-b', 'restore-traffic', 'accept'),
    'pause': ('baseline', 'pause-new-requests', 'verify-callbacks-and-reads'),
    'rollback': ('baseline', 'pause-new-requests', 'verify-rollback-compatibility', 'drain-a',
                 'restore-api-and-web-a', 'verify-old-a', 'canary-a', 'drain-b', 'drain-worker',
                 'restore-worker-b', 'verify-old-worker-b', 'restore-api-and-web-b', 'verify-old-b',
                 'restore-traffic', 'verify-post-release-records'),
}


def digest(path):
    with path.open('rb') as file:
        return hashlib.file_digest(file, 'sha256').hexdigest()


ALB_STEPS = {'drain-a': ('drain', 'A'), 'canary-a': ('warm', 'A'),
             'drain-b': ('swap', 'A'), 'restore-traffic': ('restore', 'B')}
NODES = {'A': 'i-0xih5o4svh2jansn78nr', 'B': 'i-0xi1umbdz9rv1wxg1wiq'}
BOTH = ('A', 'B')
TARGETS = {
    'baseline': BOTH, 'backup-and-restore-drill': BOTH, 'hold-new-requests': BOTH, 'verify-writer-guards': BOTH, 'quiesce-writers': BOTH,
    'migration-and-replica': BOTH, 'verify-post-migration-guards': BOTH,
    'stage-both': BOTH, 'switch-api-a': ('A',), 'verify-a': ('A',), 'verify-public-a': ('A',), 'drain-worker': ('B',),
    'switch-worker-b': ('B',), 'verify-worker-b': ('B',), 'switch-api-b': ('B',),
    'verify-b': ('B',), 'accept': BOTH, 'pause-new-requests': BOTH,
    'verify-callbacks-and-reads': BOTH, 'verify-rollback-compatibility': BOTH,
    'restore-api-and-web-a': ('A',), 'verify-old-a': ('A',),
    'restore-worker-b': ('B',), 'verify-old-worker-b': ('B',),
    'restore-api-and-web-b': ('B',), 'verify-old-b': ('B',), 'verify-post-release-records': BOTH,
}


def checked_file(path, expected):
    if not re.fullmatch('[0-9a-f]{64}', expected) or digest(path) != expected:
        raise ValueError('Release input digest mismatch: ' + path.name)


# Reviewed A API, B API and B Worker registrations on the existing US V86 installation.
V86_REGISTERED = {
    'newGuardSha256': '4caa10eb24d35ce6e7ced911ef5508377b385abc0831541562cf5632312b45d5',
    'manifestSha256': '1cdd3c3ffb5190c87d05e73138209ce78ad8a659c1d6456b74a63a8e90bb0ffd',
    'wrapperSha256': 'c359bf03ef72ebf518aad2476c72d02eabcc8fe78748682e72c6da569deb090b',
}
# Reproduced using the registered V86 source and the canonical V86/V87 checks in the builder.
V87_GUARD = {
    'newGuardSha256': '6b32ded88195798c9eb68bc6fbefd907af90e7a1892852fc53f663abe5c156f8',
    'manifestSha256': '94a173eec2aea5f0b5a88703adcab49e577f274e4f79ab4217ce3ed544429e5c',
    'wrapperSha256': V86_REGISTERED['wrapperSha256'],
}
# Reproduced from the same V86 template, preserving all three nested classes and both support files.
V91_GUARD = {
    'newGuardSha256': '2fd00ff7d9e3b1a769d15aeff0d42fbedc4126fd1032f8646f5badcb4ca28b25',
    'manifestSha256': 'ee452fe77a0e6f3f97a26e82d1c87564dc81ef8804d3bab2ca0e644cb5ef5f56',
    'wrapperSha256': V87_GUARD['wrapperSha256'],
}
V93_GUARD = {
    'newGuardSha256': '25b60d220c78fc4ce8098a419227d66f2a2e3a468fe57647f28bffc57ea35482',
    'manifestSha256': 'b15b1e0bee31740a4a61d92dab17fd809e2d4852baed3b296814310ac8ee62de',
    'wrapperSha256': V91_GUARD['wrapperSha256'],
}
TRANSITIONS = {'87':'86', '91':'87', '93':'91'}
PASS_TABLES = ('wechat_payment_quote', 'membership_pass_refund', 'paypal_renewal_schedule')
US_V86_ROLLBACK = ('b460c724905692f5ff113ca8d220764d4d2ae50e',
                   'b5175fbcea0ebf6eb8240ed4cd4e24a1284e64a43eb9e70c8a0f5380e3793500')
US_V87_HISTORY_SHA256 = '20a368d98874e3d6a0f798c1522fe49acfce914cf349cf98bd48563818533738'
US_DATABASES = {'A': '32d266cb-ee34-11f1-8307-00163e0e799a', 'B': '32c86a76-ee34-11f1-8f76-00163e0e732b'}


def check_database_observation(node, obs, guard, version):
    readonly = node == 'B'
    expected = {'node': node, 'database': 'qingfeng_music', 'serverUuid': US_DATABASES[node],
                'readOnly': readonly, 'superReadOnly': readonly, 'flywayVersion': version,
                'matchedFlywayRows': version, 'flywaySha256': guard['liveFlywaySha256'], 'failedMigrations': 0,
                'registeredFilesVerified': 6, 'writerWrapperSha256': guard['wrapperSha256'],
                'writerClassSha256': guard['newGuardSha256'], 'writerManifestSha256': guard['manifestSha256']}
    roles = {r: v for r, v in obs.get('roles', {}).items() if not v.get('expectedInactive')}
    if (any(obs.get(k) != v for k, v in expected.items()) or (readonly and obs.get('bContainsAWatermark') is not True)
            or set(roles) != ({'api', 'worker'} if readonly else {'api'})
            or any(not v.get('lastExecStartPreExit') or any(code != 0 for code in v['lastExecStartPreExit'])
                   or type(v.get('runningPid')) is not int or v['runningPid'] <= 0 for v in roles.values())):
        raise ValueError(f'{node}: active writer registration or complete V{version} Flyway history differs')
    return roles


def registered_rollback_requires_h5_proof(plan, previous, previous_history, history):
    """Recognize the live V86 application on the already-applied V87 H5 schema."""
    if previous_history == history:
        return False
    if (plan.get('writerGuardMode') == 'registered-v87' and plan.get('observedSchemaVersion') == '87'
            and (previous['sourceCommit'], previous['jarSha256']) == US_V86_ROLLBACK
            and len(history) == 87 and previous_history == history[:-1]
            and us_history_digest(history) == US_V87_HISTORY_SHA256):
        return True
    raise ValueError('Previous application migration history differs from the observed release')


def verify_registered_guard(directory, plan, guard, history, previous_jar):
    version = history[-1]['version']
    trusted = {'86':V86_REGISTERED, '87':V87_GUARD, '91':V91_GUARD, '93':V93_GUARD}.get(version)
    if trusted is None:
        raise ValueError('Unsupported registered writer guard')
    checked_file(directory / 'jdbc-artifacts.json', trusted['manifestSha256'])
    registry = json.loads((directory / 'jdbc-artifacts.json').read_text())
    if (any(guard.get(k) != v for k, v in trusted.items())
            or guard.get('baselineVersion') != version or guard.get('targetVersion') != version
            or guard.get('sourceCommit') != plan['sourceCommit'] or guard.get('candidateJarSha256') != plan['jarSha256']
            or guard.get('history') != history[77:]
            or guard.get('registeredFiles') != registry or len(registry) != 6
            or guard.get('installRequired') is not False or guard.get('liveFlywayVersion') != version
            or guard.get('liveFlywayRows') != len(history) or guard.get('liveFlywaySha256') != us_history_digest(history)
            or guard.get('creditChecksPassed') != 31):
        raise ValueError('Unrecognized installed US writer guard or Flyway history')
    for name, value in registry.items():
        checked_file(directory / name, value)
    old = inspect_artifact(previous_jar)
    if old['sourceCommit'] != guard.get('observedWithReleaseCommit') or old['jarSha256'] != guard.get('observedWithJarSha256'):
        raise ValueError('Previous application differs from the observed release')
    previous_history = us_release_history(previous_jar, old, first_version=1)
    requires_h5 = registered_rollback_requires_h5_proof(plan, old, previous_history, history)
    primary_watermark = None
    for node in BOTH:
        path = directory / f'window-db-{node}.json'
        receipt = guard['roleReceipts'][node]
        checked_file(path, receipt['receiptSha256'])
        obs = json.loads(path.read_text())
        roles = check_database_observation(node, obs, guard, int(version))
        if requires_h5:
            if obs.get('h5Present') is not True or obs.get('h5ForeignKeyVerified') is not True:
                raise ValueError(f'{node}: registered H5 table or foreign key missing')
            watermark = obs.get('aGtidWatermark')
            if not isinstance(watermark, str) or not re.fullmatch(r'[0-9a-fA-F:,-]{36,16000}', watermark):
                raise ValueError(f'{node}: registered V87 primary watermark missing')
            if node == 'A':
                primary_watermark = watermark
            elif watermark != primary_watermark:
                raise ValueError('Registered V87 replica receipt references another primary watermark')
        if (obs.get('status') != 'PASS' or receipt.get('verifiedRoles') != sorted(roles)
                or not obs.get('observedUtc') or obs['observedUtc'] != receipt.get('utc')
                or obs.get('sourceCommit') != old['sourceCommit'] or obs.get('activeCommit') != old['sourceCommit']
                or obs.get('activeJarSha256') != old['jarSha256']
                or any(v.get('activeCommit') != old['sourceCommit'] or v.get('activeJarSha256') != old['jarSha256']
                       or v.get('openJar') is not True or plan['rollback'][node][role]['previousJarSha256'] != old['jarSha256']
                       for role, v in roles.items())):
            raise ValueError(f'{node}: rollback JAR does not match the observed active roles')
    path = directory / 'registered-guard-restore.json'
    checked_file(path, guard['isolatedGuardReceiptSha256'])
    tested = json.loads(path.read_text())
    if (tested.get('activeGuardClass') != guard['newGuardSha256'] or tested.get('registeredManifest') != guard['manifestSha256']
            or tested.get('registeredFilesVerified') != 6 or tested.get('driverVerified') is not True
            or tested.get('roleSchemaVerified') != ['shared', 'api', 'worker'] or tested.get('creditChecks') != 31
            or tested.get('creditChecksPassed') != 31 or tested.get('creditReadiness') != 'PASS'):
        raise ValueError('Restored database did not pass the installed writer guard')


def window_phases(action, plan):
    phases = PHASES[action]
    if readonly_canary.mode(plan) == readonly_canary.LOGIN:
        excluded = {
            'prestage': set(),
            'deploy': {'hold-new-requests', 'quiesce-writers', 'drain-worker', 'switch-worker-b', 'verify-worker-b'},
            'rollback': {'pause-new-requests', 'drain-worker', 'restore-worker-b', 'verify-old-worker-b'},
        }
        if action not in excluded:
            raise ValueError('Login release plan cannot pause unrelated production services')
        return tuple(phase for phase in phases if phase not in excluded[action])
    if action == 'deploy' and plan.get('releaseMode') in ('fast', 'standard'):
        if plan.get('writerGuardMode') not in ('registered-v86', 'registered-v87', 'registered-v91', 'registered-v93') or plan.get('requiresExclusiveDdl') is not False:
            raise ValueError('Fast and standard releases require a registered, unchanged database')
        phases = tuple(phase for phase in phases if phase not in ('quiesce-writers', 'verify-post-migration-guards'))
    if action == 'deploy' and plan.get('workerBeforePublicA') is True:
        worker = ('drain-worker', 'switch-worker-b', 'verify-worker-b')
        remaining = tuple(phase for phase in phases if phase not in worker)
        ix = remaining.index('verify-public-a')
        return remaining[:ix] + worker + remaining[ix:]
    return phases


def check_entry_cache(pkg, folder, plan):
    snapshot = folder / 'esa-cache-snapshot.json'
    checked_file(snapshot, plan['esaCacheSnapshotSha256'])
    return verify_entry_cache(pkg / 'app.jar', json.loads(snapshot.read_text()))


def packets(folder, action, phase, plan):
    for node in TARGETS[phase]:
        name = f'{action}/{phase}-{node}.sh'
        path = folder / name
        checked_file(path, plan['packets'][name])
        yield node, path


RESTORE = {'restore-api-and-web-a': 'api', 'restore-api-and-web-b': 'api', 'restore-worker-b': 'worker'}
SWITCH = {'switch-api-a': 'api', 'switch-api-b': 'api', 'switch-worker-b': 'worker'}


def role_packet(plan, node, phase):
    forward = phase in SWITCH
    role = SWITCH[phase] if forward else RESTORE[phase]
    pins = dict(plan['rollback'][node][role])
    if not pins.get('files') or not pins.get('previousJar') or (forward and not pins.get('candidateJar')):
        raise ValueError('Window lacks the role configuration or application paths: ' + node + ' ' + role)
    pins['candidateJarSha256'] = plan['jarSha256']
    program = Path(__file__).with_name('singer_rollback_node.py').read_text()
    bound = base64.b64encode(json.dumps(pins).encode('utf-8')).decode('ascii')
    return ("python3 - <<'QF_PY'\n" + program + "\nimport base64, json\n"
            + f"observations=apply_version(json.loads(base64.b64decode('{bound}')), '{node}', '{role}', os.environ['QF_RELEASE_COMMIT'], forward={forward})\n"
            + f"print(json.dumps(dict(node='{node}', phase='{phase}', status='PASS', sourceCommit=os.environ['QF_RELEASE_COMMIT'], "
            + "jarSha256=os.environ['QF_JAR_SHA256'], owner=os.environ['QF_LOCK_OWNER'], observations=observations)))\nQF_PY\n")


def verify_writer_transition(folder, plan, contract, jar):
    path = folder / 'writer-guard' / 'build.json'
    checked_file(path, plan['writerGuardBuildSha256'])
    guard = json.loads(path.read_text())
    history = us_release_history(jar, contract, first_version=1)
    target = history[-1]['version']
    mode = plan.get('writerGuardMode')
    registered = mode == 'registered-v' + target
    transition = target in TRANSITIONS and mode == f'transition-v{TRANSITIONS[target]}-v{target}'
    if transition and target == '93':
        if (plan.get('releaseMode') != 'strict' or plan.get('requiresExclusiveDdl') is not True
                or plan.get('workerBeforePublicA') is not True or readonly_canary.mode(plan) == readonly_canary.LOGIN):
            raise ValueError('V93 requires strict exclusive migration and worker verification before public A')
        approved_lyrics_model({'expectedLyricsModel': plan.get('previousLyricsModel')})
    if (target in ('86','87','91','93') and not (registered or transition)) or (mode and mode.startswith('registered-') and not registered):
        raise ValueError('Guard mode does not match the packaged migration target')
    baseline = target if registered else (TRANSITIONS[target] if transition else '78')
    if (guard.get('sourceCommit') != plan['sourceCommit'] or guard.get('candidateJarSha256') != plan['jarSha256']
            or (guard.get('baselineVersion'), guard.get('targetVersion')) != (baseline, target)
            or guard.get('history') != history[77:]):
        raise ValueError('Writer guard does not match the packaged Flyway history')
    checked_file(path.with_name('FinalWriterJdbcGate.class'), guard['newGuardSha256'])
    checked_file(path.with_name('jdbc-artifacts.json'), guard['manifestSha256'])
    registry = json.loads(path.with_name('jdbc-artifacts.json').read_text())
    if registry.get('FinalWriterJdbcGate.class') != guard['newGuardSha256']:
        raise ValueError('Writer guard registry differs from the approved class')
    start = plan.get('observedSchemaVersion')
    if start not in (baseline, target) or (transition and start != baseline):
        raise ValueError('Window must pin the observed canonical schema baseline')
    if registered and target in ('86','87','91','93'):
        verify_registered_guard(path.parent, plan, guard, history, jar.with_name('rollback-app.jar'))
    if transition:
        prior = path.parent / 'baseline' / 'build.json'
        checked_file(prior, plan['installedWriterGuardBuildSha256'])
        installed = json.loads(prior.read_text())
        baseline_plan = {**plan, 'writerGuardMode':'registered-v'+baseline, 'observedSchemaVersion':baseline}
        verify_registered_guard(prior.parent, baseline_plan, installed, history[:int(baseline)], jar.with_name('rollback-app.jar'))
        trusted = {'87': V87_GUARD, '91': V91_GUARD, '93': V93_GUARD}[target]
        expected = {
                    'baselineHistorySha256':installed['liveFlywaySha256'], 'targetHistorySha256':us_history_digest(history),
                    'newGuardSha256':trusted['newGuardSha256'], 'manifestSha256':trusted['manifestSha256'],
                    'reproducedProductionClasses':{k:v for k,v in installed['registeredFiles'].items() if k.endswith('.class')}}
        if target == '93':
            expected['baselineSourceSha256'] = '0e22c40c18374613c2258698fe3b0ee42911875507230bcff06908af902fd3a7'
            expected['patchSha256'] = '20dcd9f6a095451edac2a6c4f95158dfe6e4313090eb5df021873f050e96a7b6'
        if target == '87':
            expected['baselineSourceSha256'] = guard.get('templateSourceSha256', guard.get('baselineSourceSha256'))
            if expected['baselineSourceSha256'] not in ('b67bb3aef8a48693a832478b9e6e1f29e9e2555f0aec1a1be0eae62d9790061c',
                                                      '91e677f4fa359b5fc388343fa509a07c2e73de19a0d541373101a6de79758397'):
                raise ValueError('Unrecognized V86 writer source')
        elif (not HEX64.fullmatch(guard.get('baselineSourceSha256',''))
              or guard.get('templateSourceSha256') not in ('b67bb3aef8a48693a832478b9e6e1f29e9e2555f0aec1a1be0eae62d9790061c',
                                                         '91e677f4fa359b5fc388343fa509a07c2e73de19a0d541373101a6de79758397')):
            raise ValueError('Missing reproduced baseline writer source digest')
        if any(guard.get(k) != v for k,v in expected.items()):
            raise ValueError('Transition guard differs from the reproduced installed guard or the approved artifact')
        checked_file(path.with_name(f'v{target}-transition.patch'), guard['patchSha256'])
        checks = path.with_name('transition-checks.json')
        checked_file(checks, plan['writerGuardTransitionChecksSha256'])
        tested = json.loads(checks.read_text())
        required = {'sourceCommit':plan['sourceCommit'],'candidateJarSha256':plan['jarSha256'],
                    'guardSha256':guard['newGuardSha256'],'manifestSha256':guard['manifestSha256'],
                    'historySha256':{baseline:guard['baselineHistorySha256'],target:guard['targetHistorySha256']},
                    'verifiedSchemaVersions':[baseline,target],'rejectedMissingMigration':True,
                    'rejectedChecksumMismatch':True,'creditChecksPassed':31}
        if target == '93':
            required['rejectedIntermediateV92'] = True
        if any(tested.get(k) != v for k,v in required.items()):
            raise ValueError('Missing real isolated transition guard receipts')
        guard.update(installedBaseline=installed, liveFlywaySha256=guard['targetHistorySha256'],
                     wrapperSha256=installed['wrapperSha256'], observedWithReleaseCommit=installed['observedWithReleaseCommit'],
                     observedWithJarSha256=installed['observedWithJarSha256'])
    return {**guard, 'windowStartVersion': start, 'installedGuard': registered}


def verify_rollback_proof(folder, plan, guard):
    # A V78 application can start on V84 and still hide valid credits. Require an
    # actual same-data comparison with a live credit window, not just an UP response.
    proof = folder / 'rollback-proof.json'
    checked_file(proof, plan['rollbackProofSha256'])
    record = json.loads(proof.read_text())
    pins = {plan['rollback'][node][role]['previousJarSha256']
            for node, role in (('A', 'api'), ('B', 'api'), ('B', 'worker'))}
    if (record.get('candidateJarSha256') != plan['jarSha256']
            or pins != {record.get('rollbackJarSha256')}
            or record.get('schemaVersion') != guard['targetVersion']
            or record.get('guardSha256') != guard['newGuardSha256']
            or record.get('paymentPaused') is not True
            or not re.fullmatch('[0-9a-f]{64}', record.get('beforeRecordsSha256', ''))
            or record['beforeRecordsSha256'] != record.get('afterRecordsSha256')
            or type(record.get('activeWindowCredits')) is not int or record['activeWindowCredits'] <= 0
            or type(record.get('candidateBalance')) is not int
            or record['candidateBalance'] < record['activeWindowCredits']
            or record['candidateBalance'] != record.get('rollbackBalance')
            or record.get('futureAndExpiredExcluded') is not True):
        raise ValueError('Rollback artifact has not preserved new records and current credit entitlement')
    if guard['targetVersion'] in ('86','87','91','93'):
        version = int(guard['targetVersion'])
        installed = guard.get('installedBaseline', guard)
        rows = record.get('retainedRows', {})
        order = record.get('completedOrderCreditLink', {})
        audio = record.get('savedAudio', {})
        if (record.get('candidateCommit') != plan['sourceCommit'] or record.get('contractSha256') != plan['contractSha256']
                or record.get('rollbackCommit') != guard['observedWithReleaseCommit']
                or record.get('rollbackJarSha256') != guard['observedWithJarSha256']
                or record.get('liveWriterClassSha256') != installed['newGuardSha256']
                or record.get('fullyMatchedLiveFlywayRows') != int(installed['targetVersion']) or record.get('activeGuardCreditChecksPassed') != 31
                or rows.get('history', {}).get('rows') != version
                or hashlib.sha256(json_bytes(rows)).hexdigest() != record['afterRecordsSha256']
                or any(type(rows.get(k, {}).get('rows')) is not int or rows[k]['rows'] < 1
                       or not HEX64.fullmatch(rows[k].get('sha256', ''))
                       for k in ('orders', 'credit_ledger', 'works', 'accounts', 'batches', 'periods', 'history','media_assets','media_selections'))
                or order.get('status') != 'PAID' or order.get('batchState') != 'ACTIVE'
                or not re.fullmatch(r'[1-9][0-9]*', str(order.get('orderCredits', '')))
                or str(order['orderCredits']) != str(order.get('ledgerCredit')) or str(order['orderCredits']) != str(order.get('grantedBatch'))
                or any(audio.get(k) != 200 for k in ('listStatus','selectionStatus','streamStatus'))
                or type(audio.get('bytes')) is not int or audio['bytes'] <= 0 or not HEX64.fullmatch(audio.get('sha256',''))):
            raise ValueError('Rollback requires the observed previous JAR and retained order, ledger, balance and playable work receipts')
        if version >= 87:
            financial = ('stripe_membership_checkout', 'stripe_membership_receipt_check', 'paypal_membership_checkout',
                         'paypal_checkout_lifecycle', 'paypal_checkout_refund', 'wechat_h5_payment')
            if any(type(rows.get(k,{}).get('rows')) is not int or rows[k]['rows'] < 1 or not HEX64.fullmatch(rows[k].get('sha256',''))
                   for k in financial):
                raise ValueError(f'V{version} rollback lacks retained payment, receipt or refund records')
            if version >= 91 and any(type(rows.get(k,{}).get('rows')) is not int or rows[k]['rows'] < 0
                                    or not HEX64.fullmatch(rows[k].get('sha256',''))
                                    for k in ('image_moderation','text_moderation','song_share_video_job')):
                raise ValueError('V91 rollback lacks retained moderation and share-video records')
            if version == 93 and any(type(rows.get(k,{}).get('rows')) is not int or rows[k]['rows'] < 0
                                     or not HEX64.fullmatch(rows[k].get('sha256','')) for k in PASS_TABLES):
                raise ValueError('V93 rollback lacks pass, refund or renewal schedule evidence')
            if (plan.get('writerGuardMode') == 'registered-v87'
                    and (record['rollbackCommit'], record['rollbackJarSha256']) == US_V86_ROLLBACK):
                fields = record.get('protectedH5FieldSha256', {})
                expected = {'order_id', 'merchant', 'environment', 'return_url', 'confirmation_at',
                            'checkout_url', 'cancel_requested', 'next_check'}
                if (not isinstance(fields, dict) or set(fields) != expected
                        or any(not isinstance(v, str) or not HEX64.fullmatch(v) for v in fields.values())
                        or record.get('h5OrderApiByStage') != {'candidate-v87':200, 'rollback-v87':404, 'resumed-v87':200}
                        or record.get('resumedBalance') != record['candidateBalance']):
                    raise ValueError('Registered V87 rollback lacks three-stage H5 and balance evidence')


def recovery_database(action, phase, guard):
    if action != 'rollback' or phase != 'verify-rollback-compatibility' or not guard or 'recoveryDatabase' not in guard:
        return None
    state = guard['recoveryDatabase']
    if not isinstance(state, dict) or set(state) != {'version','guardMode'} or guard.get('targetVersion') not in TRANSITIONS:
        raise ValueError('Invalid recovery database binding')
    pair = (state['version'],state['guardMode'])
    baseline,target = int(TRANSITIONS[guard['targetVersion']]), int(guard['targetVersion'])
    allowed = ((baseline,'baseline'),(baseline,'transition'),(target,'transition')) if guard.get('installedBaseline') else ((target,'transition'),)
    if type(pair[0]) is not int or pair not in allowed:
        raise ValueError('Unapproved recovery schema and writer guard pair')
    return pair


def approved_lyrics_model(plan):
    model = plan.get('expectedLyricsModel', 'gpt-6.1-sol')
    if model not in ('gpt-6.1-sol', 'gpt-6.2-sol'):
        raise ValueError('expectedLyricsModel must pin a supported lyrics model')
    return model


def check_transition_observations(phase, node, obs, guard, primary_gtid, *, action=None,
                                  payment_new_orders=False, login_only=False,
                                  expected_lyrics_model='gpt-6.1-sol'):
    approved_lyrics_model({'expectedLyricsModel': expected_lyrics_model})
    if type(payment_new_orders) is not bool:
        raise ValueError('paymentNewOrders must be a boolean')
    start = int(guard['windowStartVersion'])
    initial_history = [row for row in guard['history'] if int(row['version']) <= start]
    future_history = guard['history'][len(initial_history):]
    target = guard.get('targetVersion')
    role_guard = guard
    role_history = initial_history if phase == 'verify-writer-guards' else guard['history']
    if target in ('86','87','91','93'):
        if phase in ('baseline', 'migration-and-replica', 'verify-writer-guards', 'verify-post-migration-guards', 'verify-rollback-compatibility'):
            before = bool(future_history) and phase in ('baseline','verify-writer-guards')
            expected = guard['installedBaseline'] if before and phase == 'baseline' else guard
            version = start if before else int(target)
            recovered = recovery_database(action, phase, guard)
            if recovered:
                version, mode = recovered
                role_guard = guard['installedBaseline'] if mode == 'baseline' else guard
                expected = role_guard
                role_history = [row for row in guard['history'] if int(row['version']) <= version]
            if before or (recovered and version == int(guard.get('baselineVersion','86'))):
                expected = {**expected, 'liveFlywaySha256': guard['baselineHistorySha256']}
            check_database_observation(node, obs, expected, version)
            if (phase == 'verify-rollback-compatibility' and target == '93' and version == 93
                    and guard.get('installedBaseline')):
                incompatible = obs.get('incompatibleMembershipWrites')
                if type(incompatible) is not int or incompatible != 0 or obs.get('membershipWritesPaused') is not True:
                    raise RuntimeError(f'{node}: cannot restore V91 with unverified or incompatible membership writes')
            if (login_only or guard.get('installedBaseline') or recovered) and phase in ('verify-writer-guards','verify-post-migration-guards','verify-rollback-compatibility'):
                if obs.get('executedGuardRoles') != (['api'] if node == 'A' else ['api','worker']) or obs.get('executedGuardSha256') != role_guard['newGuardSha256']:
                    raise RuntimeError(f'{node}: expected writer guard was not executed with each role')
        if phase == 'verify-post-release-records':
            if target == '93' and not set(PASS_TABLES) <= set(obs.get('countsBefore', {})):
                raise RuntimeError(f'{node}: rollback lacks V93 payment records')
            before, after = obs.get('countsBefore', {}), obs.get('countsAfter', {})
            if (obs.get('preserved') is not True or obs.get('schemaUnchanged') is not True or obs.get('observedNode') != node
                    or not HEX64.fullmatch(obs.get('stableFieldsSha256', '')) or set(before) != set(after)
                    or not {'payment_order','credit_ledger','music_work'} <= set(before)
                    or any(type(v) is not int or v < 0 or type(after[k]) is not int or after[k] < v for k,v in before.items())):
                raise RuntimeError(f'{node}: rollback lacks protected business record receipts')
    if phase == 'baseline':
        if obs.get('history') != initial_history:
            raise RuntimeError(f'{node}: actual database baseline differs from the approved window')
    elif phase == 'quiesce-writers' and TRANSITIONS.get(target) == str(start):
        samples = obs.get('writeTransactionCounts', [])
        if (obs.get('paymentPaused') is not True or obs.get('newWorkIntakePaused') is not True or obs.get('drained') is not True
                or type(obs.get('inFlightWrites')) is not int or obs['inFlightWrites'] != 0 or not isinstance(samples,list)
                or any(type(n) is not int or n < 0 for n in samples) or samples[-2:] != [0,0]):
            raise RuntimeError(f'{node}: new purchases, generation intake or active write transactions have not drained')
    elif phase == 'quiesce-writers' and not guard.get('installedGuard'):
        if (obs.get('writesPaused') is not True or obs.get('newWorkIntakePaused') is not True
                or type(obs.get('inFlightWrites')) is not int or obs['inFlightWrites'] != 0
                or obs.get('paymentPaused') is not True):
            raise RuntimeError(f'{node}: writes have not quiesced')
    elif phase == 'quiesce-writers':
        if (obs.get('newWorkIntakePaused') is not True or obs.get('paymentPaused') is not True
                or type(obs.get('inFlightWrites')) is not int or obs['inFlightWrites'] != 0):
            raise RuntimeError(f'{node}: new paid intake or pending dispatch is active')
    elif phase in ('verify-writer-guards', 'verify-post-migration-guards', 'verify-rollback-compatibility'):
        roles = ['api'] if node == 'A' else ['api', 'worker']
        if (obs.get('history') != role_history
                or obs.get('guardSha256') != role_guard['newGuardSha256']
                or obs.get('guardManifestSha256') != role_guard['manifestSha256']
                or obs.get('verifiedRoles') != roles or obs.get('paymentPaused') is not (not (login_only and payment_new_orders))
                or obs.get('lyricsModel') != expected_lyrics_model):
            raise RuntimeError(f'{node} {phase}: role guard, schema or operating mode does not match')
    elif phase == 'migration-and-replica':
        if obs.get('history') != guard['history']:
            raise RuntimeError(f'{node}: migrated Flyway rows differ from the approved artifact')
        if node == 'A':
            gtid = obs.get('primaryGtidSha256')
            migrated = [r['version'] for r in future_history]
            if TRANSITIONS.get(target) == str(start) and (obs.get('ddlLockHeldDuringMigration') is not True
                    or obs.get('ddlLockName') != 'qf_singer_schema_migration'
                    or type(obs.get('ddlLockConnectionId')) is not int or obs['ddlLockConnectionId'] <= 0):
                raise RuntimeError(f'Primary V{target} migration lacks its exclusive DDL session receipt')
            if (not isinstance(gtid, str) or not re.fullmatch('[0-9a-f]{64}', gtid)
                    or obs.get('readOnly') is not False
                    or obs.get('migratedVersions') != migrated):
                raise RuntimeError('Primary migration receipt is incomplete')
            return gtid
        if (obs.get('readOnly') is not True or obs.get('gtidCaughtUp') is not True
                or not primary_gtid or obs.get('primaryGtidSha256') != primary_gtid
                or obs.get('migratedVersions') != []):
            raise RuntimeError('Replica has not applied the exact primary migration watermark')
    elif phase in ('verify-a', 'verify-b', 'verify-worker-b', 'verify-old-a', 'verify-old-b', 'verify-old-worker-b', 'accept'):
        reopened = payment_new_orders and (login_only or (action == 'deploy' and phase in ('verify-b', 'accept')))
        if obs.get('paymentPaused') is not (not reopened) or obs.get('lyricsModel') != expected_lyrics_model:
            raise RuntimeError(f'{node} {phase}: operating mode changed')
    return primary_gtid



def require_drained(alb, node, *, allow_unhealthy_target=False):
    result = subprocess.check_output([sys.executable, '-B', str(alb), 'status'], text=True)
    m = re.search(r'^members (.+?) unhealthy (.+?) unused-at-zero ', result, re.MULTILINE)
    peer = 'B' if node == 'A' else 'A'
    allowed_faults = {node} if allow_unhealthy_target else set()
    if (not m or ast.literal_eval(m[1]) != {node: (0, 'Available'), peer: (100, 'Available')}
            or set(ast.literal_eval(m[2])) - allowed_faults):
        raise RuntimeError('Target must be drained and peer healthy before service changes')


def public_canary(folder, plan, token):
    readonly_canary.verify_plan(folder, plan)
    runner = folder / 'public-canary.py'
    checked_file(runner, plan['publicCanarySha256'])
    start = dt.datetime.now(dt.timezone.utc)
    env = dict(os.environ, QF_RELEASE_COMMIT=plan['sourceCommit'], QF_JAR_SHA256=plan['jarSha256'],
               QF_LOCK_OWNER=token, QF_RELEASE_NODE='A')
    if readonly_canary.mode(plan) == readonly_canary.LOGIN:
        env['QF_LOGIN_CANARY_RUNNER'] = str(Path(__file__).with_name('singer_login_canary.py').resolve())
    output = subprocess.check_output([sys.executable, '-B', str(runner)], cwd=folder, env=env,
                                     timeout=1200, text=True)
    receipt = json.loads(output.strip().splitlines()[-1])
    expected = dict(sourceCommit=plan['sourceCommit'], jarSha256=plan['jarSha256'], owner=token,
                    node='A', officialHost='cheerfulmusic.com', status='PASS')
    if any(receipt.get(key) != value for key, value in expected.items()):
        raise RuntimeError('Public A canary does not identify this release and window')
    began, ended = (dt.datetime.fromisoformat(receipt[key].replace('Z', '+00:00'))
                    for key in ('startedAt', 'completedAt'))
    if not start - dt.timedelta(seconds=5) <= began <= ended <= dt.datetime.now(dt.timezone.utc) + dt.timedelta(seconds=5):
        raise RuntimeError('Public A canary receipt is outside the active window')
    mode = readonly_canary.mode(plan)
    for key in (('requestId', 'creationId') if mode == 'full' else ('requestId',)):
        if not isinstance(receipt.get(key), str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,100}', receipt[key]):
            raise ValueError('Invalid A canary identifier: ' + key)
    payment_step = 'ordersOpen' if plan.get('paymentNewOrders') is True else 'ordersClosed'
    if receipt.get('paymentNewOrders', False) is not plan.get('paymentNewOrders', False):
        raise RuntimeError('Public A canary purchase policy differs from the release plan')
    if mode == readonly_canary.SMOKE:
        readonly_canary.verify_smoke(plan, receipt)
        return receipt
    if mode == readonly_canary.LOGIN:
        readonly_canary.verify_login_receipt(plan, receipt)
        return receipt
    if mode == readonly_canary.MODE:
        readonly_canary.verify_receipt(plan, receipt, ended)
        return receipt
    if receipt.get('mode', 'live') != 'live':
        raise RuntimeError('Expected a full live A canary')
    required = ('login', payment_step, 'twoUserIsolation', 'lyricsSaved', 'generation', 'refreshRecovery',
                'playback', 'download', 'singleDebit')
    if any(receipt.get('steps', {}).get(key, {}).get('status') != 'PASS' for key in required):
        raise RuntimeError('Public A canary did not complete all core checks')
    return receipt


def phase_lyrics_model(plan, phase):
    if phase in ('verify-writer-guards', 'verify-post-migration-guards', 'verify-old-a', 'verify-old-b', 'verify-old-worker-b'):
        return approved_lyrics_model({'expectedLyricsModel': plan.get('previousLyricsModel', approved_lyrics_model(plan))})
    return approved_lyrics_model(plan)


def execute_phase(action, phase, plan, folder, token, guard=None, *, worker_only=False, recovery_peer_only=False):
    lyrics_model = phase_lyrics_model(plan, phase)
    recovered = recovery_database(action, phase, guard)
    login_only = readonly_canary.mode(plan) == readonly_canary.LOGIN
    if login_only and phase not in window_phases(action, plan):
        raise ValueError('Phase is outside the continuous login release scope')
    if recovery_peer_only and (not login_only or action != 'rollback' or phase != 'verify-rollback-compatibility'):
        raise ValueError('Peer-only recovery check is restricted to login rollback')
    hooks = {'stage-both': ('stage-upload.py', 'stageUploadSha256'),
             'drain-a': ('seed-affinity.py', 'seedAffinitySha256')} if action in ('prestage', 'deploy') else {}
    if phase in hooks:
        name, key = hooks[phase]
        checked_file(folder / name, plan[key])
        subprocess.run([sys.executable, '-B', str(folder / name)], cwd=folder, check=True, timeout=900,
                       env=dict(os.environ, QF_RELEASE_COMMIT=plan['sourceCommit'], QF_LOCK_OWNER=token,
                                QF_JAR_SHA256=plan['jarSha256'], QF_RELEASE_REF=MAIN_RELEASE_REF,
                                QF_RELEASE_MAIN_MODE='ancestor' if 'operatorCommit' in plan else 'tip',
                                QF_RELEASE_OPERATOR_COMMIT=plan.get('operatorCommit', plan['sourceCommit'])))
    if phase in ALB_STEPS:
        verb, node = ALB_STEPS[phase]
        alb = Path(plan['albController'])
        checked_file(alb, plan['albSha256'])
        for command in ['dry-' + verb, verb]:
            subprocess.run([sys.executable, '-B', str(alb), command, node], check=True)
        return
    wb = Path(plan['workbench'])
    checked_file(wb, plan['workbenchSha256'])
    if phase in RESTORE or phase in SWITCH:
        jobs = [(node, role_packet(plan, node, phase)) for node in TARGETS[phase]]
    else:
        jobs = [(node, path.read_text()) for node, path in packets(folder, action, phase, plan)]
    if recovery_peer_only:
        jobs = [(node, body) for node, body in jobs if node == 'B']
    canary = public_canary(folder, plan, token) if phase == 'verify-public-a' else None
    watermark = None
    primary_gtid = None
    for node, body in jobs:
        isolated_worker = (plan.get('workerBeforePublicA') is True and
                           ((action == 'deploy' and phase in ('drain-worker', 'switch-worker-b'))
                            or (worker_only and phase in ('drain-worker', 'restore-worker-b'))))
        if isolated_worker:
            alb = Path(plan['albController'])
            checked_file(alb, plan['albSha256'])
            live = subprocess.check_output([sys.executable, '-B', str(alb), 'status'], text=True)
            match = re.search(r'^members (.+?) unhealthy (.+?) unused-at-zero ', live, re.MULTILINE)
            if (not match or ast.literal_eval(match[1]) != {'A': (1, 'Available'), 'B': (100, 'Available')}
                    or ast.literal_eval(match[2])):
                raise RuntimeError('Worker-only canary requires two healthy unchanged API weights')
        elif phase in RESTORE or phase.startswith(('switch-', 'drain-worker')):
            alb = Path(plan['albController'])
            checked_file(alb, plan['albSha256'])
            if login_only and phase in RESTORE:
                require_drained(alb, node, allow_unhealthy_target=True)
            else:
                require_drained(alb, node)
        # Only validated identifiers are interpolated. Credentials are resolved by Workbench.
        if canary:
            mode = readonly_canary.mode(plan)
            create = ' QF_CANARY_CREATION_ID=' + canary['creationId'] if mode == 'full' else ''
            body = f'export QF_CANARY_REQUEST_ID={canary["requestId"]} QF_CANARY_MODE={mode}{create}\n' + body
        if watermark:
            body = 'export A_GTID_WATERMARK=' + watermark + '\n' + body
        if recovered:
            version, mode = recovered
            body = f'export QF_DB_EXPECT_VERSION={version} QF_DB_GUARD_MODE={mode}\n' + body
        script = ('set -eu\n' + f'export QF_RELEASE_COMMIT={plan["sourceCommit"]} QF_LOCK_OWNER={token} '
                  + f'QF_RELEASE_NODE={node} QF_JAR_SHA256={plan["jarSha256"]}\n' + body)
        cmd = [str(wb), 'exec', '-r', 'us-east-1', '-i', NODES[node], '-o', 'json',
               '--profile', plan['profile'], '--timeout', str(plan['timeoutSeconds']), '-c', script]
        run = subprocess.run(cmd, stdout=subprocess.PIPE, check=True, timeout=plan['timeoutSeconds'] + 120)
        reply = json.loads(run.stdout)
        # CLI transport success alone is insufficient. Each packet verifies its own postconditions.
        if reply.get('exit_code') != 0:
            raise RuntimeError(f'{node} {phase}: remote process failed')
        receipt = json.loads(reply.get('stdout', reply.get('output', '')).strip().splitlines()[-1])
        expected = {'node': node, 'phase': phase, 'sourceCommit': plan['sourceCommit'],
                    'jarSha256': plan['jarSha256'], 'owner': token, 'status': 'PASS'}
        if any(receipt.get(k) != v for k, v in expected.items()):
            raise RuntimeError(f'{node} {phase}: missing bound receipt')
        observations = receipt.get('observations')
        if not isinstance(observations, dict) or not observations:
            raise RuntimeError(f'{node} {phase}: empty observation evidence')
        if login_only and phase not in RESTORE and phase not in SWITCH:
            readonly_canary.verify_login_continuity(plan, observations, node, rollback=action == 'rollback')
            if phase == 'backup-and-restore-drill':
                readonly_canary.verify_login_backup(plan, observations, node)
        if phase == 'backup-and-restore-drill' and plan.get('releaseMode') in ('fast', 'standard'):
            if observations.get('appSha256') != plan['rollback'][node]['api']['previousJarSha256'] or not observations.get('runtimeBackup'):
                raise RuntimeError(f'{node}: missing backup of the observed runtime')
            if node == 'A' and observations.get('databaseRestore') != plan['verifiedDatabaseBackup']:
                raise RuntimeError('A: verified database snapshot evidence differs')
        if isolated_worker and phase == 'drain-worker' and (
                observations.get('newWorkIntakePaused') is not True or observations.get('drained') is not True):
            raise RuntimeError('B worker is still accepting or owns unfinished work')
        if phase in ('verify-writer-guards', 'migration-and-replica') and node == 'A':
            watermark = observations.get('aGtidWatermark', '')
            if not re.fullmatch(r'[0-9a-fA-F:,-]{36,16000}', watermark):
                raise RuntimeError('Missing A replication watermark')
        if canary and (observations.get('requestId') != canary['requestId']
                       or observations.get('matchedOnCandidateA') is not True):
            raise RuntimeError('Official request was not witnessed by the candidate on A')
        if phase in ('verify-a', 'verify-b', 'accept') and login_only:
            readonly_canary.verify_login_runtime(plan, observations)
        if canary and readonly_canary.mode(plan) == readonly_canary.LOGIN:
            readonly_canary.verify_login_node(plan, observations)
        if canary and readonly_canary.mode(plan) == readonly_canary.MODE:
            readonly_canary.verify_node(observations, canary)
        if canary and readonly_canary.mode(plan) == readonly_canary.SMOKE:
            readonly_canary.check_no_writes(observations)
            if observations.get('witnessedPhases') != ['begin', 'end']:
                raise RuntimeError('Candidate A did not witness the public smoke requests')
        if guard is not None:
            role_model = lyrics_model
            if (phase == 'verify-rollback-compatibility' and guard.get('targetVersion') == '93'
                    and guard.get('installedBaseline')):
                # A failed canary can leave different API versions on A and B.
                active = observations.get('appSha256')
                if active == guard['observedWithJarSha256']:
                    role_model = phase_lyrics_model(plan, 'verify-old-a')
                elif active != plan['jarSha256']:
                    raise RuntimeError(f'{node}: unexpected running API during rollback')
            primary_gtid = check_transition_observations(phase, node, observations, guard, primary_gtid,
                                                        action=action, payment_new_orders=plan.get('paymentNewOrders', False),
                                                        login_only=login_only, expected_lyrics_model=role_model)
        print(json.dumps({**expected, 'observations': observations}), flush=True)

def revert_failed_a(plan, folder, repo, token, guard, worker_was_switched):
    login_only = readonly_canary.mode(plan) == readonly_canary.LOGIN
    steps = () if login_only else ('pause-new-requests',)
    if login_only and worker_was_switched:
        raise RuntimeError('Login release must never switch the worker')
    if guard and guard.get('targetVersion') == '93' and guard.get('installedBaseline'):
        steps += ('verify-rollback-compatibility',)
    if worker_was_switched:
        steps += ('drain-worker', 'restore-worker-b', 'verify-old-worker-b')
    steps += ('drain-a',)
    if login_only:
        steps += ('verify-rollback-compatibility',)
    steps += ('restore-api-and-web-a', 'verify-old-a')
    alb = Path(plan['albController'])
    checked_file(alb, plan['albSha256'])
    for phase in steps:
        if owner(repo) != token:
            raise RuntimeError('Lost release lock before A rollback')
        if login_only and phase == 'drain-a':
            try:
                require_drained(alb, 'A', allow_unhealthy_target=True)
                continue
            except RuntimeError:
                pass
        recovery = {'recovery_peer_only': True} if login_only and phase == 'verify-rollback-compatibility' else {}
        execute_phase('rollback', phase, plan, folder, token, guard, worker_only=worker_was_switched, **recovery)
    require_drained(alb, 'A')
    for command in ('dry-restore', 'restore'):
        subprocess.run([sys.executable, '-B', str(alb), command, 'A'], check=True)


MAIN_RELEASE_REF = 'refs/heads/main'
OPERATOR_FILES = ('singer-release.py', 'release_mutex.py', 'release_gate.py', 'singer_rollback_node.py', 'entry_cache.py',
                  'singer_readonly_canary.py', 'release_profile.py')


def approved_operator(plan, commit):
    if 'operatorCommit' not in plan:
        return commit
    operator = plan.get('operatorCommit')
    if (not isinstance(operator, str) or not re.fullmatch('[0-9a-f]{40}', operator)
            or not isinstance(plan.get('productionCommit'), str) or not re.fullmatch('[0-9a-f]{40}', plan['productionCommit'])
            or plan.get('releaseMode') not in LEVELS):
        raise ValueError('An independent release requires pinned candidate, production and operator commits')
    return operator


def verify_remote_main(repo, commit, operator=None):
    try:
        advertised = git(repo, 'ls-remote', '--exit-code', '--refs', 'origin', MAIN_RELEASE_REF)
    except RuntimeError as error:
        raise RuntimeError('Cannot verify remote main') from error
    main, _, ref = advertised.partition('\t')
    if ref != MAIN_RELEASE_REF or not re.fullmatch('[0-9a-f]{40}', main):
        raise RuntimeError('Cannot verify remote main')
    if operator is None:
        if main != commit:
            raise RuntimeError('Remote main differs from the verified candidate')
        return
    try:
        git(repo, '--no-replace-objects', 'cat-file', '-e', main + '^{commit}')
    except RuntimeError:
        git(repo, 'fetch', '--no-tags', 'origin', MAIN_RELEASE_REF)
    for approved in (commit, operator):
        try:
            git(repo, '--no-replace-objects', 'merge-base', '--is-ancestor', approved, main)
        except RuntimeError as error:
            raise ValueError('Independent candidate and operator commits must be integrated into origin/main') from error


def verify_operator(repo, commit, plan, action):
    operator = approved_operator(plan, commit)
    independent = 'operatorCommit' in plan
    git_object_args = ('--no-replace-objects',) if independent else ()
    if action in ('deploy', 'prestage'):
        verify_remote_main(repo, commit, operator if independent else None)
    names = (*OPERATOR_FILES, 'singer_login_canary.py') if readonly_canary.mode(plan) == readonly_canary.LOGIN else OPERATOR_FILES
    for name in names:
        script = Path(__file__).with_name(name)
        expected = git(repo, *git_object_args, 'rev-parse', operator + ':scripts/' + name)
        mode = '--no-filters' if independent else '--path=scripts/' + name
        if git(repo, 'hash-object', mode, str(script)) != expected:
            raise ValueError('Operator code differs from the approved commit: ' + name)
    return operator


def run(args):
    pkg = args.package.resolve(strict=True)
    commit = (pkg / 'source-commit.txt').read_text().strip()
    if not re.fullmatch('[0-9a-f]{40}', commit):
        raise ValueError('Invalid source commit')
    evidence = pkg / 'release-contract.json'
    contract = verify_contract(pkg / 'app.jar', evidence, args.contract_sha256, commit)
    if args.action == 'inspect':
        print(json.dumps({'sourceCommit': commit, 'jarSha256': contract['jarSha256'],
                          'contractSha256': args.contract_sha256, 'phases': PHASES}, indent=2))
        return
    if args.plan is None or not args.plan_sha256:
        raise ValueError('An independently approved, digest-pinned release plan is required')
    plan_bytes = args.plan.read_bytes()
    if hashlib.sha256(plan_bytes).hexdigest() != args.plan_sha256:
        raise ValueError('An independently approved, digest-pinned release plan is required')
    plan = json.loads(plan_bytes)
    if (plan['sourceCommit'], plan['contractSha256'], plan['topology']) != (commit, args.contract_sha256, 'us-api-a-b-worker-b'):
        raise ValueError('Plan target or artifact differs from approved candidate')
    if args.action not in plan['approvedActions'] or (args.action in ('deploy','prestage') and plan['blockers']):
        raise ValueError('Action is blocked by this release plan')
    if plan.get('jarSha256') != contract['jarSha256']:
        raise ValueError('Plan JAR differs from this package')
    if type(plan.get('paymentNewOrders', False)) is not bool:
        raise ValueError('paymentNewOrders must be a boolean')
    approved_lyrics_model(plan)
    folder = args.plan.resolve().parent
    login_only = readonly_canary.mode(plan) == readonly_canary.LOGIN
    phases = window_phases(args.action, plan)
    if login_only:
        readonly_canary.verify_login_window(plan)
    guard = None
    if args.action in ('deploy', 'prestage'):
        readonly_canary.verify_plan(folder, plan)
    if args.action == 'deploy':
        print(json.dumps(check_entry_cache(pkg, folder, plan)), flush=True)
        checked_file(folder / 'public-canary.py', plan['publicCanarySha256'])
        checked_file(folder / 'seed-affinity.py', plan['seedAffinitySha256'])
        if 'rollback' not in plan['approvedActions']:
            raise ValueError('A deploy window must include compatible rollback')
        recovery = (('verify-rollback-compatibility', 'verify-old-a') if login_only else ('pause-new-requests', 'verify-old-a'))
        if plan.get('writerGuardMode') == 'transition-v91-v93':
            recovery += ('verify-rollback-compatibility',)
        for phase in recovery:
            list(packets(folder, 'rollback', phase, plan))
    if args.action in ('prestage', 'deploy'):
        checked_file(folder / 'stage-upload.py', plan['stageUploadSha256'])
    if login_only or args.action in ('deploy', 'rollback') or (args.action == 'prestage' and contract['migrationContract'].get('paypalCheckoutCancellationVersion') == '86'):
        guard = verify_writer_transition(folder, plan, contract, pkg / 'app.jar')
        verify_rollback_proof(folder, plan, guard)
        if login_only and (guard['windowStartVersion'] != '87' or guard['targetVersion'] != '87'
                           or guard.get('installedGuard') is not True or guard.get('installedBaseline')):
            raise ValueError('A continuous login release cannot change writer guards or migrate data')
        if args.action == 'rollback' and guard['windowStartVersion'] != guard['targetVersion']:
            if not guard.get('installedBaseline'):
                raise ValueError('Rollback must preserve the canonical target schema and its records')
            # Reuse the approved old JAR proof; the rollback baseline must observe the reached schema and dual guard.
            guard = {**guard, 'windowStartVersion':guard['targetVersion']}
    # Reject missing, stale or partial packets before a lock or any production operation.
    checked_file(Path(plan['workbench']), plan['workbenchSha256'])
    for phase in phases:
        if phase in ALB_STEPS:
            checked_file(Path(plan['albController']), plan['albSha256'])
        elif phase in RESTORE or phase in SWITCH:
            for node in TARGETS[phase]:
                role_packet(plan, node, phase)
        else:
            list(packets(folder, args.action, phase, plan))
    repo = args.repo.resolve(strict=True)
    if git(repo, 'rev-parse', commit + '^{commit}') != commit:
        raise ValueError('Candidate unavailable in operator repository')
    operator = verify_operator(repo, commit, plan, args.action)
    if args.action in ('deploy', 'prestage'):
        if 'productionCommit' in plan or 'releaseMode' in plan:
            requested = plan['releaseMode']
            classification = profile(repo, plan['productionCommit'], commit)
            if login_only:
                readonly_canary.verify_login_artifact_scope(classification)
            if requested not in LEVELS or LEVELS.index(requested) < LEVELS.index(classification['mode']):
                raise ValueError('Approved release mode is below the calculated minimum')
            previous = inspect_artifact(pkg / 'rollback-app.jar')
            if previous['sourceCommit'] != classification['productionCommit'] or any(
                role.get('previousJarSha256') != previous['jarSha256']
                for pinned in plan['rollback'].values() for role in pinned.values()
            ):
                raise ValueError('Calculated risk does not match the pinned rollback baseline')
            if requested in ('fast', 'standard') and args.action == 'deploy':
                snapshot = plan['verifiedDatabaseBackup']
                completed = dt.datetime.fromisoformat(snapshot['completedAt'].replace('Z', '+00:00'))
                earliest = dt.datetime.fromisoformat(plan['acceptedBackupSince'].replace('Z', '+00:00'))
                if (classification['databaseChanges'] or guard['windowStartVersion'] != guard['targetVersion']
                        or not earliest <= completed <= dt.datetime.now(dt.timezone.utc)
                        or snapshot.get('stage') != 'ISOLATED_RESTORE_PASS'
                        or snapshot.get('allRowValuesExact') is not True
                        or snapshot.get('productionSocketAccess') is not False
                        or not all(HEX64.fullmatch(snapshot.get(k, '')) for k in ('manifestSha256', 'cipherSha256'))):
                    raise ValueError('Fast and standard releases require a current verified database backup and no schema changes')
            print(json.dumps({'releaseProfile': classification, 'approvedMode': requested}), flush=True)
    with window(repo, commit, args.action) as token:
        for phase in phases:
            if owner(repo) != token:
                raise RuntimeError('Production lock lost')
            if args.action in ('deploy', 'prestage'):
                verify_remote_main(repo, commit, operator if 'operatorCommit' in plan else None)
            if digest(args.plan) != args.plan_sha256:
                raise RuntimeError('Release inputs changed during execution')
            print(args.action, phase, flush=True)
            started = time.monotonic()
            passed = False
            try:
                execute_phase(args.action, phase, plan, folder, token, guard)
                passed = True
            except (RuntimeError, ValueError, LookupError, TypeError, OSError, subprocess.SubprocessError) as error:
                if args.action == 'deploy' and phase in ('verify-a', 'verify-public-a'):
                    revert_failed_a(plan, folder, repo, token, guard,
                                    phase == 'verify-public-a' and plan.get('workerBeforePublicA') is True)
                    outcome = ('A acceptance stopped. Compatible A restored.' if login_only else
                               'A acceptance stopped. Compatible A restored, new requests remain paused.')
                    raise RuntimeError(outcome) from error
                raise
            finally:
                print(json.dumps({'phaseTiming': phase, 'status': 'PASS' if passed else 'FAIL',
                                  'seconds': round(time.monotonic() - started, 3),
                                  'owner': token, 'sourceCommit': commit, 'releaseRef': MAIN_RELEASE_REF,
                                  'operatorCommit': operator}), flush=True)


if __name__ == '__main__':
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('action', choices=['inspect', *PHASES])
    p.add_argument('--package', required=True, type=Path)
    p.add_argument('--contract-sha256', required=True)
    p.add_argument('--repo', type=Path, default=Path(__file__).resolve().parents[1])
    p.add_argument('--plan', type=Path)
    p.add_argument('--plan-sha256')
    if len(sys.argv) > 1 and sys.argv[1] in ('lock-status', 'close-settled-window'):
        q = argparse.ArgumentParser()
        q.add_argument('operation')
        q.add_argument('--repo', type=Path, default=Path(__file__).resolve().parents[1])
        q.add_argument('--owner')
        lock = q.parse_args()
        if lock.operation == 'lock-status':
            print(owner(lock.repo) or 'FREE')
        else:
            release(lock.repo, lock.owner)
    else:
        run(p.parse_args())
