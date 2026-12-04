"""Offline preparation draft. Default prints a plan; never runs WSL or downloads."""
import argparse
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import re
import tarfile

HERE = Path(__file__).resolve().parent


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def sha(p):
    with p.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()


def main():
    a = argparse.ArgumentParser()
    a.add_argument('--prepare-local-rootfs', action='store_true')
    a.add_argument('--rootfs', type=Path)
    a.add_argument('--redis-source', type=Path)
    a.add_argument('--run-id')
    a.add_argument('--session-budget-seconds', type=int)
    a.add_argument("--work-root", required=True, type=Path)
    args = a.parse_args()
    pins = json.loads((HERE / 'SOURCE-PINS.json').read_text(encoding='utf-8'))
    if not args.prepare_local_rootfs:
        print(json.dumps({'status': 'DRAFT_PLAN_ONLY', 'sources': pins,
                          'writes': False, 'network': False, 'wsl': False}, indent=2))
        return
    require(re.fullmatch(r'r[0-9a-f]{12}', args.run_id or '') is not None, 'RUN_ID')
    require(args.session_budget_seconds is not None and 60 <= args.session_budget_seconds <= 7200,
            'EXPLICIT_REVIEWED_TOTAL_SESSION_BUDGET_REQUIRED')
    for path, pin in [(args.rootfs, pins['rootfs']), (args.redis_source, pins['redis'])]:
        require(path is not None and path.is_file(), 'CACHED_ARCHIVE_REQUIRED')
        require(path.resolve().drive.lower() == 'd:', 'ARCHIVES_MUST_BE_ON_D')
        require(sha(path) == pin['sha256'], 'APPROVED_SOURCE_SHA_MISMATCH')
    workspace = args.work_root
    require(workspace.drive.lower() == "d:" and workspace.resolve(strict=True) == workspace
            and workspace.is_dir(), 'CANONICAL_D_WORK_ROOT_REQUIRED')
    require(args.run_id != "rb976ef9a43de", "FRESH_REDIS_OWNER_REQUIRED")
    root = workspace / args.run_id
    require(root.parent.drive.lower() == 'd:' and not root.exists(), 'FRESH_D_RUN_REQUIRED')
    root.mkdir(parents=True)
    require(root.resolve() == root and root.drive.lower() == 'd:', 'LINKED_RUN_PATH')
    name = 'qf-ha-redis-' + args.run_id
    additions = {
        'etc/wsl.conf': b'[automount]\nenabled=false\n[interop]\nenabled=false\nappendWindowsPath=false\n[boot]\nsystemd=false\n',
        'opt/qf-ha/owner.id': (args.run_id + '\n').encode(),
        'opt/qf-ha/session-budget.seconds': (str(args.session_budget_seconds) + '\n').encode(),
        'opt/qf-ha/fixture.sh': (HERE / 'fixture.sh').read_bytes(),
        'opt/qf-ha/capability_probe.sh': (HERE / 'capability_probe.sh').read_bytes(),
        'opt/qf-ha/redis-source.tar.gz': args.redis_source.read_bytes(),
    }
    prepared = root / 'prepared-rootfs.tar'
    with tarfile.open(args.rootfs, 'r:gz') as src, tarfile.open(prepared, 'w') as dst:
        seen = set()
        for entry in src:
            path = PurePosixPath(entry.name)
            require(not path.is_absolute() and '..' not in path.parts, 'UNSAFE_ROOTFS_NAME')
            normalized = str(path)
            require(normalized not in seen, 'DUPLICATE_ROOTFS_NAME')
            seen.add(normalized)
            require(not normalized.startswith('opt/qf-ha'), 'EXISTING_TEST_OWNER')
            if normalized == 'etc/wsl.conf':
                continue
            dst.addfile(entry, src.extractfile(entry) if entry.isfile() else None)
        for filename, body in additions.items():
            t = tarfile.TarInfo(filename)
            t.size, t.uid, t.gid, t.mtime = len(body), 0, 0, 0
            t.mode = 0o700 if filename.endswith('.sh') else 0o600
            dst.addfile(t, io.BytesIO(body))
    result = {'status': 'PREPARED_NOT_IMPORTED', 'run': args.run_id, 'distro': name,
              'installDirectory': str(root / 'distro'), 'preparedRootfs': str(prepared),
              'preparedSha256': sha(prepared), 'sourcePins': pins,
              'reviewedSessionBudgetSeconds': args.session_budget_seconds,
              'bootstrapRequiresSeparateReviewOfReadOnlyProbe': True,
              'nextCommandsForCoordinatorReview': [
                  ['wsl.exe', '--import', name, str(root / 'distro'), str(prepared), '--version', '2'],
                  ['wsl.exe', '-d', name, '-u', 'root', '--exec', 'env', '-i',
                   'PATH=/usr/sbin:/usr/bin:/sbin:/bin', 'HOME=/root',
                   '/bin/sh', '/opt/qf-ha/capability_probe.sh']],
              'bootstrapCommandAfterScopeReview':
                  ['wsl.exe', '-d', name, '-u', 'root', '--exec', 'env', '-i',
                   'PATH=/usr/sbin:/usr/bin:/sbin:/bin', 'HOME=/root',
                   '/bin/sh', '/opt/qf-ha/fixture.sh', 'bootstrap', '--execute', args.run_id],
              'cleanup': 'Never global wsl --shutdown. Verify owner/run/registry BasePath before terminating or unregistering only this new distro.'}
    (root / 'PLAN.json').write_text(json.dumps(result, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    main()
