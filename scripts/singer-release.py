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

from release_gate import us_v84_history, verify_contract
from release_mutex import git, owner, release, window
from entry_cache import verify as verify_entry_cache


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


def window_phases(action, plan):
    phases = PHASES[action]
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
    registered = plan.get('writerGuardMode') == 'registered-v84'
    baseline = '84' if registered else '78'
    if (guard.get('sourceCommit') != plan['sourceCommit'] or guard.get('candidateJarSha256') != plan['jarSha256']
            or (guard.get('baselineVersion'), guard.get('targetVersion')) != (baseline, '84')
            or guard.get('history') != us_v84_history(jar, contract)):
        raise ValueError('Writer guard does not match the approved V78 to V84 artifact')
    checked_file(path.with_name('FinalWriterJdbcGate.class'), guard['newGuardSha256'])
    checked_file(path.with_name('jdbc-artifacts.json'), guard['manifestSha256'])
    registry = json.loads(path.with_name('jdbc-artifacts.json').read_text())
    if registry.get('FinalWriterJdbcGate.class') != guard['newGuardSha256']:
        raise ValueError('Writer guard registry differs from the approved class')
    start = plan.get('observedSchemaVersion')
    if start not in (guard['baselineVersion'], guard['targetVersion']):
        raise ValueError('Window must pin an observed canonical V78 or V84 baseline')
    return {**guard, 'windowStartVersion': start, 'installedV84': registered}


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


def check_transition_observations(phase, node, obs, guard, primary_gtid):
    upgrade = guard['windowStartVersion'] == '78'
    initial_history = guard['history'][:1] if upgrade else guard['history']
    if phase == 'baseline':
        if obs.get('history') != initial_history:
            raise RuntimeError(f'{node}: actual database baseline differs from the approved window')
    elif phase == 'quiesce-writers' and not guard.get('installedV84'):
        if (obs.get('writesPaused') is not True or obs.get('newWorkIntakePaused') is not True
                or type(obs.get('inFlightWrites')) is not int or obs['inFlightWrites'] != 0
                or obs.get('paymentPaused') is not True):
            raise RuntimeError(f'{node}: writes have not quiesced')
    elif phase == 'quiesce-writers':
        if (obs.get('newWorkIntakePaused') is not True or obs.get('paymentPaused') is not True
                or type(obs.get('inFlightWrites')) is not int or obs['inFlightWrites'] != 0):
            raise RuntimeError(f'{node}: new paid intake or pending dispatch is active')
    elif phase in ('verify-writer-guards', 'verify-post-migration-guards', 'verify-rollback-compatibility'):
        before = phase == 'verify-writer-guards'
        roles = ['api'] if node == 'A' else ['api', 'worker']
        if (obs.get('history') != (initial_history if before else guard['history'])
                or obs.get('guardSha256') != guard['newGuardSha256']
                or obs.get('guardManifestSha256') != guard['manifestSha256']
                or obs.get('verifiedRoles') != roles or obs.get('paymentPaused') is not True
                or obs.get('lyricsModel') != 'gpt-6.1-sol'):
            raise RuntimeError(f'{node} {phase}: role guard, schema or operating mode does not match')
    elif phase == 'migration-and-replica':
        if obs.get('history') != guard['history']:
            raise RuntimeError(f'{node}: migrated Flyway rows differ from the approved artifact')
        if node == 'A':
            gtid = obs.get('primaryGtidSha256')
            migrated = [r['version'] for r in guard['history'][1:]] if upgrade else []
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
        if obs.get('paymentPaused') is not True or obs.get('lyricsModel') != 'gpt-6.1-sol':
            raise RuntimeError(f'{node} {phase}: operating mode changed')
    return primary_gtid



def require_drained(alb, node):
    result = subprocess.check_output([sys.executable, '-B', str(alb), 'status'], text=True)
    m = re.search(r'^members (.+?) unhealthy (.+?) unused-at-zero ', result, re.MULTILINE)
    peer = 'B' if node == 'A' else 'A'
    if (not m or ast.literal_eval(m[1]) != {node: (0, 'Available'), peer: (100, 'Available')}
            or ast.literal_eval(m[2])):
        raise RuntimeError('Target must be drained and peer healthy before service changes')


def public_canary(folder, plan, token):
    runner = folder / 'public-canary.py'
    checked_file(runner, plan['publicCanarySha256'])
    start = dt.datetime.now(dt.timezone.utc)
    env = dict(os.environ, QF_RELEASE_COMMIT=plan['sourceCommit'], QF_JAR_SHA256=plan['jarSha256'],
               QF_LOCK_OWNER=token, QF_RELEASE_NODE='A')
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
    for key in ('requestId', 'creationId'):
        if not isinstance(receipt.get(key), str) or not re.fullmatch(r'[A-Za-z0-9_-]{1,100}', receipt[key]):
            raise ValueError('Invalid A canary identifier: ' + key)
    required = ('login', 'ordersClosed', 'twoUserIsolation', 'lyricsSaved', 'generation', 'refreshRecovery',
                'playback', 'download', 'singleDebit')
    if any(receipt.get('steps', {}).get(key, {}).get('status') != 'PASS' for key in required):
        raise RuntimeError('Public A canary did not complete all core checks')
    return receipt


def execute_phase(action, phase, plan, folder, token, guard=None, *, worker_only=False):
    hooks = {'stage-both': ('stage-upload.py', 'stageUploadSha256'),
             'drain-a': ('seed-affinity.py', 'seedAffinitySha256')} if action in ('prestage', 'deploy') else {}
    if phase in hooks:
        name, key = hooks[phase]
        checked_file(folder / name, plan[key])
        subprocess.run([sys.executable, '-B', str(folder / name)], cwd=folder, check=True, timeout=900,
                       env=dict(os.environ, QF_RELEASE_COMMIT=plan['sourceCommit'], QF_LOCK_OWNER=token,
                                QF_JAR_SHA256=plan['jarSha256']))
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
            require_drained(alb, node)
        # Only validated identifiers are interpolated. Credentials are resolved by Workbench.
        if canary:
            body = (f'export QF_CANARY_REQUEST_ID={canary["requestId"]} QF_CANARY_CREATION_ID={canary["creationId"]}\n'
                    + body)
        if watermark:
            body = 'export A_GTID_WATERMARK=' + watermark + '\n' + body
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
        if guard is not None:
            primary_gtid = check_transition_observations(phase, node, observations, guard, primary_gtid)
        print(json.dumps({**expected, 'observations': observations}), flush=True)

def revert_failed_a(plan, folder, repo, token, guard, worker_was_switched):
    steps = ('pause-new-requests',)
    if worker_was_switched:
        steps += ('drain-worker', 'restore-worker-b', 'verify-old-worker-b')
    steps += ('drain-a', 'restore-api-and-web-a', 'verify-old-a')
    for phase in steps:
        if owner(repo) != token:
            raise RuntimeError('Lost release lock before A rollback')
        execute_phase('rollback', phase, plan, folder, token, guard, worker_only=worker_was_switched)
    alb = Path(plan['albController'])
    checked_file(alb, plan['albSha256'])
    require_drained(alb, 'A')
    for command in ('dry-restore', 'restore'):
        subprocess.run([sys.executable, '-B', str(alb), command, 'A'], check=True)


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
    if args.plan is None or not args.plan_sha256 or digest(args.plan) != args.plan_sha256:
        raise ValueError('An independently approved, digest-pinned release plan is required')
    plan = json.loads(args.plan.read_text())
    if (plan['sourceCommit'], plan['contractSha256'], plan['topology']) != (commit, args.contract_sha256, 'us-api-a-b-worker-b'):
        raise ValueError('Plan target or artifact differs from approved candidate')
    if args.action not in plan['approvedActions'] or (args.action in ('deploy','prestage') and plan['blockers']):
        raise ValueError('Action is blocked by this release plan')
    if plan.get('jarSha256') != contract['jarSha256']:
        raise ValueError('Plan JAR differs from this package')
    folder = args.plan.resolve().parent
    guard = None
    if args.action == 'deploy':
        print(json.dumps(check_entry_cache(pkg, folder, plan)), flush=True)
        checked_file(folder / 'public-canary.py', plan['publicCanarySha256'])
        checked_file(folder / 'seed-affinity.py', plan['seedAffinitySha256'])
        if 'rollback' not in plan['approvedActions']:
            raise ValueError('A deploy window must include compatible rollback')
        for phase in ('pause-new-requests', 'verify-old-a'):
            list(packets(folder, 'rollback', phase, plan))
    if args.action in ('prestage', 'deploy'):
        checked_file(folder / 'stage-upload.py', plan['stageUploadSha256'])
    if args.action in ('deploy', 'rollback'):
        guard = verify_writer_transition(folder, plan, contract, pkg / 'app.jar')
        verify_rollback_proof(folder, plan, guard)
        if args.action == 'rollback' and guard['windowStartVersion'] != '84':
            raise ValueError('This rollback must preserve canonical V84 and its records')
    # Reject missing, stale or partial packets before a lock or any production operation.
    checked_file(Path(plan['workbench']), plan['workbenchSha256'])
    for phase in window_phases(args.action, plan):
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
    for name in ('singer-release.py', 'release_mutex.py', 'release_gate.py', 'singer_rollback_node.py', 'entry_cache.py'):
        script = Path(__file__).with_name(name)
        expected = git(repo, 'rev-parse', commit + ':scripts/' + name)
        if git(repo, 'hash-object', '--path=scripts/' + name, str(script)) != expected:
            raise ValueError('Operator code differs from the candidate: ' + name)
    if args.action in ('deploy', 'prestage'):
        git(repo, 'fetch', '--all')
        if git(repo, 'rev-parse', 'refs/remotes/origin/main') != commit:
            raise ValueError('Fetched origin/main differs from verified candidate')
    with window(repo, commit, args.action) as token:
        for phase in window_phases(args.action, plan):
            if owner(repo) != token:
                raise RuntimeError('Production lock lost')
            if args.action in ('deploy', 'prestage') and git(repo, 'ls-remote', '--exit-code', 'origin', 'refs/heads/main').split()[0] != commit:
                raise RuntimeError('Remote main moved. Stop and verify the new candidate.')
            if digest(args.plan) != args.plan_sha256:
                raise RuntimeError('Release inputs changed during execution')
            print(args.action, phase, flush=True)
            try:
                execute_phase(args.action, phase, plan, folder, token, guard)
            except (RuntimeError, ValueError, subprocess.CalledProcessError) as error:
                if args.action == 'deploy' and phase in ('verify-a', 'verify-public-a'):
                    revert_failed_a(plan, folder, repo, token, guard,
                                    phase == 'verify-public-a' and plan.get('workerBeforePublicA') is True)
                    raise RuntimeError('A acceptance stopped. Compatible A restored, new requests remain paused.') from error
                raise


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
