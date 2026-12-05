import subprocess
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from release_mutex import git, owner, release, window


class ReleaseMutexTest(unittest.TestCase):
    def setUp(self):
        self.tmp = self.enterContext(tempfile.TemporaryDirectory())
        self.origin = Path(self.tmp) / 'production.git'
        subprocess.run(['git', 'init', '--quiet', '--bare', '-b', 'main', self.origin], check=True)
        self.clients = []
        for name in ['operator-a', 'operator-b']:
            path = Path(self.tmp) / name
            subprocess.run(['git', 'clone', '--quiet', self.origin, path], check=True, capture_output=True)
            if not self.clients:
                git(path, '-c', 'user.email=test@localhost', '-c', 'user.name=Test',
                    'commit', '--allow-empty', '-m', 'candidate')
                git(path, 'push', 'origin', 'main')
            self.clients.append(path)
        self.commit = git(self.clients[0], 'rev-parse', 'HEAD')

    def test_two_clones_contend_for_same_commit(self):
        start = threading.Barrier(2)
        other_attempted = threading.Event()
        def compete(repo):
            start.wait(10)
            try:
                with window(repo, self.commit, 'deploy') as token:
                    self.assertTrue(other_attempted.wait(10))
                    self.assertEqual(owner(repo), token)
                    return 'acquired'
            except RuntimeError:
                other_attempted.set()
                return 'refused'
        with ThreadPoolExecutor(2) as pool:
            self.assertCountEqual(pool.map(compete, self.clients), ['acquired', 'refused'])
        self.assertIsNone(owner(self.clients[1]))
        self.assertEqual(git(self.clients[0], 'ls-remote', 'origin', 'refs/heads/main').split()[0], self.commit)

    def test_crash_holds_window_and_stale_owner_cannot_unlock(self):
        a, b = self.clients
        with self.assertRaises(TimeoutError):
            with window(a, self.commit, 'rollback') as token:
                raise TimeoutError('remote phase unresolved')
        with self.assertRaises(RuntimeError):
            with window(b, self.commit, 'deploy'):
                self.fail('active window was bypassed')
        with self.assertRaises(RuntimeError):
            release(b, self.commit)
        self.assertEqual(owner(b), token)
        release(a, token)
        with window(b, self.commit, 'pause') as next_owner:
            self.assertNotEqual(next_owner, token)
            with self.assertRaises(RuntimeError):
                release(a, token)

    def test_preparation_failure_releases_window_before_any_remote_job_starts(self):
        a, b = self.clients
        def prepare():
            self.assertIsNotNone(owner(a))
            raise RuntimeError('candidate changed')
        with self.assertRaisesRegex(RuntimeError, 'candidate changed'):
            with window(a, self.commit, 'deploy', prepare=prepare):
                self.fail('deployment started after preparation failed')
        self.assertIsNone(owner(b))
        with window(b, self.commit, 'retry'):
            self.assertIsNotNone(owner(b))
