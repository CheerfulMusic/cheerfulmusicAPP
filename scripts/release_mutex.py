"""A cross-machine production window. The remote ref survives client and host loss."""
from contextlib import contextmanager
import subprocess
import uuid


LOCK = 'refs/heads/ops/singer-production-lock'


def git(repo, *args, message=None):
    run = subprocess.run(['git', *args], cwd=repo, input=message, text=True,
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if run.returncode:
        raise RuntimeError('Git ' + args[0] + ' failed. Check remote access and the production lock.')
    return run.stdout.strip()


def owner(repo):
    rows = git(repo, 'ls-remote', '--refs', 'origin', LOCK).splitlines()
    return rows[0].split()[0] if rows else None


def release(repo, token):
    if not token or owner(repo) != token:
        raise RuntimeError('Production lock owner changed. Inspect the active operation.')
    git(repo, 'push', '--force-with-lease=' + LOCK + ':' + token, 'origin', ':' + LOCK)


@contextmanager
def window(repo, commit, operation, *, prepare=None):
    if owner(repo):
        raise RuntimeError('A production window is already open. Check its owner and receipts.')
    # A unique object prevents same-SHA callers from sharing a lock, even within one second.
    tree = git(repo, 'rev-parse', commit + '^{tree}')
    token = git(repo, '-c', 'user.name=CheerfulMusic release', '-c', 'user.email=release@localhost',
                'commit-tree', tree, '-p', commit, message=f'{operation} {commit} {uuid.uuid4()}\n')
    git(repo, 'push', '--force-with-lease=' + LOCK + ':', 'origin', token + ':' + LOCK)
    print('Production lock owner', token, flush=True)
    if owner(repo) != token:
        raise RuntimeError('Lock publication was not confirmed by the read endpoint')
    try:
        if prepare is not None:
            prepare()
    except BaseException:
        # Preparation only stages artifacts. No remote release job has been started.
        release(repo, token)
        raise
    try:
        yield token
    except BaseException:
        # A remote command or systemd job may still be running after a lost connection.
        print('Production lock retained. Reconcile both nodes and remote jobs before recovery.', flush=True)
        raise
    else:
        release(repo, token)
