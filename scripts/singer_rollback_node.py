"""Switch only release-owned API/Worker drop-ins and the public web configuration.

Run by the US coordinator on an already drained node. The sole inputs are hash-bound
files in the release snapshot. Readiness is checked again before any traffic returns.
"""
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time


UNITS = Path('/etc/systemd/system')
PROC = Path('/proc')
WEB = Path('/etc/nginx/qf-singer-us-origin-v1/nginx.conf')
APP_ROOT = Path('/data/qf-singer-formal-app-v1')
STAGING = Path('/data/qf-release-staging')


def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def apply_version(plan, node, role, commit, *, forward, run=subprocess.run):
    unit = 'qf-singer-' + role + '-prod.service'
    if role not in ('worker', 'api') or (role == 'worker' and node != 'B'):
        raise ValueError('Unknown service role')
    prefix = 'candidate' if forward else 'previous'
    jar = Path(plan[prefix + 'Jar'])
    if (not re.fullmatch('[0-9a-f]{40}', commit) or jar.name != 'app.jar'
            or jar.resolve() != jar or jar.parent.parent != APP_ROOT
            or sha(jar) != plan[prefix + 'JarSha256']):
        raise ValueError('Approved application artifact unavailable or changed')
    drop_dir = UNITS / (unit + '.d')
    if not plan['files']:
        raise ValueError('Missing snapshot of release-owned files')
    seen = set()
    prepared = []
    for item in plan['files']:
        path = Path(item['path'])
        if (not (path.parent == drop_dir and re.fullmatch(r'[A-Za-z0-9_.-]+\.conf', path.name)
                 or role == 'api' and path == WEB) or path in seen or path.resolve() != path):
            raise ValueError('Unexpected or duplicate runtime file')
        seen.add(path)
        before = item['beforeSha256']  # null means the candidate introduced a new drop-in
        if not re.fullmatch('[0-9a-f]{64}', item['candidateSha256']) or (before is None and path == WEB):
            raise ValueError('Invalid rollback fingerprint')
        snapshot = STAGING / commit / 'rollback' / role
        old = snapshot / path.name
        if before is not None and (old.resolve() != old or sha(old) != before):
            raise ValueError('Rollback snapshot digest changed')
        target_sha = before
        source = old if before else None
        if 'rollbackSha256' in item:
            target_sha = item['rollbackSha256']
            source = snapshot / 'compatible' / path.name
            if (not isinstance(target_sha, str) or not re.fullmatch('[0-9a-f]{64}', target_sha)
                    or source.resolve() != source or sha(source) != target_sha):
                raise ValueError('Unverified rollback configuration for the compatible application')
        current = sha(path) if path.exists() else None
        allowed = {before, item['candidateSha256'], target_sha}
        if path == WEB:
            for paused in item.get('pausedSha256', []):
                if not re.fullmatch('[0-9a-f]{64}', paused):
                    raise ValueError('Invalid paused origin configuration fingerprint')
                allowed.add(paused)
        if current not in allowed:
            raise ValueError('A release-owned file changed independently: ' + path.name)
        if forward:
            source = STAGING / commit / 'activate' / role / path.name
            target_sha = item['candidateSha256']
            if source.resolve() != source or sha(source) != target_sha:
                raise ValueError('Staged candidate configuration differs from its approved digest')
        if current != target_sha:
            prepared.append((path, source))
    if WEB in seen:
        pid = run(['systemctl', 'show', 'qf-singer-us-origin', '-p', 'MainPID', '--value'],
                  check=True, stdout=subprocess.PIPE).stdout.decode().strip()
        if not pid.isdigit() or int(pid) < 1:
            raise ValueError('No active nginx process')
        nginx = os.readlink(PROC / pid / 'exe')
        staged_web = next((source for path, source in prepared if path == WEB), WEB)
        run([nginx, '-t', '-c', str(staged_web)], check=True)
    # All files are validated before the first replacement, including on retry.
    for path, old in prepared:
        if old is None:
            path.unlink()
        else:
            mode = old.stat()
            fd, temporary = tempfile.mkstemp(dir=path.parent, prefix='.qf-rollback-')
            try:
                with os.fdopen(fd, 'wb') as output, old.open('rb') as original:
                    shutil.copyfileobj(original, output)
                    os.fchmod(output.fileno(), mode.st_mode & 0o777)
                    os.fchown(output.fileno(), mode.st_uid, mode.st_gid)
                    output.flush()
                    os.fsync(output.fileno())
                os.replace(temporary, path)
            finally:
                if os.path.exists(temporary):
                    os.unlink(temporary)
    if WEB in seen:
        run([nginx, '-t', '-c', str(WEB)], check=True)
    run(['systemctl', 'daemon-reload'], check=True)
    run(['systemctl', 'restart', unit], check=True, timeout=180)
    # Type=simple can return before Java opens its JAR. Keep the node drained
    # while waiting for the current service PID to hold the approved artifact.
    for attempt in range(60):
        run(['systemctl', 'is-active', '--quiet', unit], check=True)
        pid = run(['systemctl', 'show', unit, '-p', 'MainPID', '--value'], check=True,
                  stdout=subprocess.PIPE).stdout.decode().strip()
        if not pid.isdigit() or int(pid) < 1:
            raise RuntimeError('Restarted service has no active PID')
        try:
            if any(fd.exists() and os.path.samefile(fd, jar) for fd in (PROC / pid / 'fd').iterdir()):
                break
        except FileNotFoundError:
            pass
        if attempt == 59:
            raise RuntimeError('Restarted service does not hold the approved JAR')
        time.sleep(1)
    if WEB in seen:
        run(['systemctl', 'reload', 'qf-singer-us-origin'], check=True)
    return {'unit': unit, 'pid': int(pid), 'openJarSha256': sha(jar),
            'restoredConfigCount': len(prepared), 'verifiedConfigCount': len(seen), 'webReloaded': WEB in seen}


def restore(plan, node, role, commit, run=subprocess.run):
    return apply_version(plan, node, role, commit, forward=False, run=run)
