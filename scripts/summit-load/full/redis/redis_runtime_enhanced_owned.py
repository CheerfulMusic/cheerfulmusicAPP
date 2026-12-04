"""Explicit, synthetic-only Redis runtime for the already-built owned WSL fixture.

Import OwnedRedis from the controlled C runner. The default CLI only prints a plan.
No system hosts, proxy, firewall, trust store or other WSL registrations are changed.
"""
import argparse
import hashlib
import json
import re
from pathlib import Path
import socket
import ssl
import subprocess
import threading
import time
import import_probe as base

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


class OwnedRedis:
    def __init__(self, evidence_directory, fixture, port, fixture_sha, guard_sha):
        fields = {"format", "runId", "runDir", "preparedRootfsSha256", "registrationGuid",
                  "serverSha256", "clientSha256", "nsenterSha256"}
        base.require(set(fixture) == fields and fixture["format"] == "qf-owned-redis-fixture-v2",
                     "Fresh pinned Redis fixture descriptor required")
        base.configure(fixture["runDir"], fixture["runId"], fixture["preparedRootfsSha256"])
        self.registration_id = fixture["registrationGuid"].lower()
        base.require(re.fullmatch(r"\{[a-f0-9-]{36}\}", self.registration_id)
                     and self.registration_id != "{00000000-0000-0000-0000-000000000000}",
                     "Observed WSL registration GUID required")
        base.require(type(port) is int and 1024 <= port <= 65535 and port != 6379, "Isolated TLS port required")
        self.port = port
        self.fixture_sha, self.guard_sha = fixture_sha, guard_sha
        self.server_sha, self.client_sha = fixture["serverSha256"], fixture["clientSha256"]
        self.nsenter_sha = fixture["nsenterSha256"]
        base.require(all(re.fullmatch(r"[a-f0-9]{64}", v) for v in
                         (self.fixture_sha, self.guard_sha, self.server_sha, self.client_sha, self.nsenter_sha)),
                     "Independent fixture binary and source pins required")
        self.directory = Path(evidence_directory).resolve()
        base.require(self.directory.drive.lower() == 'd:', 'Evidence must stay on D drive')
        base.require(not self.directory.exists(), 'Use a new runtime evidence directory')
        self.proc = None
        self.stream = None
        self.stop_event = threading.Event()
        self.monitor = None
        self.failure = None
        self.credentials = None
        self.sequence = 0
        self.closed = False
        self.started = False
        self.before = None
        self.registration = None
        self.close_lock = threading.Lock()
        self.cleanup_done = threading.Event()
        self.cleanup_error = None
        self.receipt = {'format': 'qf-owned-redis-runtime-v1', 'run': base.RUN,
                        'commands': [], 'events': [], 'status': 'NOT_STARTED',
                        'kernelEgressIsolation': False, 'productionData': False}
        self.prefix = ['wsl.exe', '-d', base.NAME, '-u', 'root', '--exec', 'env', '-i',
                       'PATH=/usr/sbin:/usr/bin:/sbin:/bin', 'HOME=/root', 'QF_REDIS_TLS_PORT=' + str(self.port)]

    def command(self, label, argv, timeout=60, cleanup=False):
        self.sequence += 1
        label = 'runtime-' + self.directory.name + '-' + str(self.sequence) + '-' + label
        return base.run_command(label, argv, self.receipt, timeout,
                                enforce_memory_floor=not cleanup)

    def owned(self):
        entry = base.owned_registration()
        base.require(entry['registryId'].lower() == self.registration_id, 'Owned distro registration GUID changed')
        if self.registration is not None:
            base.require(entry == self.registration, 'Owned distro registration changed during this session')
        return entry

    def cleanup_command(self, label, argv, timeout):
        # Stopping the owned distro must not depend on opening or writing an evidence log.
        self.owned()
        result = subprocess.run(argv, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL, timeout=timeout,
                                creationflags=subprocess.CREATE_NO_WINDOW)
        self.receipt['commands'].append({'label': label, 'exitCode': result.returncode,
                                         'cleanupWithoutLogDependency': True})
        return result.returncode

    def start(self):
        base.require(not self.started and not self.closed, 'This controller cannot be reused')
        base.require(base.memory() >= 3 * 1024**3, 'Insufficient runtime memory headroom')
        self.before = base.distributions()
        self.registration = self.owned()
        with socket.socket() as s:
            s.settimeout(.2)
            base.require(s.connect_ex(('127.0.0.1', self.port)) != 0, 'Redis fixture port is busy')
        self.directory.mkdir(parents=True, exist_ok=False)
        self.started = True
        self.receipt['startedUtc'] = base.utc()
        try:
            code, owner = self.command('owner', self.prefix + ['/bin/cat', '/opt/qf-ha/owner.id'])
            base.require(code == 0 and owner.strip() == base.RUN, 'Owned distro marker differs')
            share = Path(r'\\wsl.localhost') / base.NAME / 'opt' / 'qf-ha'
            base.require(sha(share / 'fixture-redis-enhanced.sh') == self.fixture_sha, 'Fixture script differs')
            base.require(sha(share / 'delegation_guard.sh') == self.guard_sha, 'Delegation guard differs')
            base.require(sha(share / 'source/redis-8.2.11/src/redis-server') == self.server_sha,
                         'Built Redis binary differs')
            base.require(sha(share / 'source/redis-8.2.11/src/redis-cli') == self.client_sha,
                         'Built Redis client binary differs')
            code, _ = self.command('delegation', self.prefix + ['/bin/sh', '/opt/qf-ha/delegation_guard.sh', base.RUN, self.nsenter_sha])
            base.require(code == 0, 'Private controller delegation failed')
            self.stream = (self.directory / 'serve.log').open('xb')
            self.proc = subprocess.Popen(self.prefix + ['/bin/sh', '/opt/qf-ha/fixture-redis-enhanced.sh',
                                         'serve', '--execute', base.RUN], stdin=subprocess.DEVNULL,
                                         stdout=self.stream, stderr=subprocess.STDOUT,
                                         creationflags=subprocess.CREATE_NO_WINDOW)
            self.monitor = threading.Thread(target=self._watch, name='owned-redis-watch', daemon=False)
            self.monitor.start()
            deadline = time.monotonic() + 45
            while True:
                base.require(not self.closed and not self.failure, 'Owned Redis startup was stopped')
                base.require(self.proc.poll() is None, 'Owned Redis exited before readiness')
                base.require(base.memory() >= 2 * 1024**3, 'Host memory floor reached')
                if b'READY_LOCAL_TLS_ONLY' in (self.directory / 'serve.log').read_bytes():
                    break
                base.require(time.monotonic() < deadline, 'Owned Redis startup timed out')
                time.sleep(.2)
            run = share / 'run'
            ca = (run / 'ca.crt').read_bytes()
            (self.directory / 'ca.crt').write_bytes(ca)
            # Only synthetic fixture credentials. Kept in this Python process, never in the receipt.
            password = (run / 'app.password').read_text().strip()
            base.require(len(password) == 48 and all(c in '0123456789abcdef' for c in password),
                         'Unexpected synthetic credential format')
            credentials = {'host': '127.0.0.1', 'port': self.port,
                           'username': 'qftest_' + base.RUN, 'password': password,
                           'caFile': str(self.directory / 'ca.crt'), 'serverName': 'localhost'}
            self._finish_readiness(credentials, ca)
            return self
        except BaseException as error:
            self.failure = type(error).__name__ + ': ' + str(error)
            self.receipt['startupFailure'] = self.failure
            self.close()
            raise

    def _finish_readiness(self, credentials, ca):
        with self.close_lock:
            base.require(not self.closed and not self.failure, 'Owned Redis stopped before TLS readiness')
        self._strict_tls_ping(credentials)
        with self.close_lock:
            base.require(not self.closed and not self.failure, 'Owned Redis stopped during TLS readiness')
            self.credentials = credentials
            self.receipt['status'] = 'READY'
            self.receipt['readyUtc'] = base.utc()
            self.receipt['windowsStrictTlsAndAuthenticatedPing'] = True
            self.receipt['caSha256'] = hashlib.sha256(ca).hexdigest()

    def _strict_tls_ping(self, credentials):
        context = ssl.create_default_context(cafile=credentials['caFile'])
        with socket.create_connection(('127.0.0.1', self.port), timeout=4) as raw:
            with context.wrap_socket(raw, server_hostname='localhost') as secure:
                secure.settimeout(4)
                parts = [b'AUTH', credentials['username'].encode(), credentials['password'].encode()]
                payload = b'*3\r\n' + b''.join(b'$' + str(len(p)).encode() + b'\r\n' + p + b'\r\n' for p in parts)
                secure.sendall(payload)
                reader = secure.makefile('rb')
                base.require(reader.readline(256) == b'+OK\r\n', 'Synthetic Redis authentication failed')
                secure.sendall(b'*1\r\n$4\r\nPING\r\n')
                base.require(reader.readline(256) == b'+PONG\r\n', 'Synthetic Redis PING failed')

    def _watch(self):
        while not self.stop_event.wait(.5):
            try:
                base.require(base.memory() >= 2 * 1024**3, 'Host memory floor reached')
                base.require(self.proc.poll() is None, 'Redis lifetime ended')
            except BaseException as error:
                self.failure = type(error).__name__ + ': ' + str(error)
                self.receipt['runtimeFailure'] = self.failure
                self.close(from_monitor=True)
                return

    def check(self):
        base.require(self.receipt['status'] == 'READY' and not self.failure and not self.closed,
                     'Owned Redis is not ready')

    def connection(self):
        self.check()
        return dict(self.credentials)

    def close(self, from_monitor=False):
        with self.close_lock:
            owns_cleanup = not self.closed
            if owns_cleanup:
                self.closed = True
        if not owns_cleanup:
            # A main-thread __exit__ must wait if the monitor already owns cleanup.
            # A monitor losing this race returns so the main owner can join it.
            if not from_monitor:
                base.require(self.cleanup_done.wait(timeout=140), 'Owned Redis cleanup did not finish')
                if self.cleanup_error is not None:
                    raise self.cleanup_error
            return
        self.stop_event.set()
        if not self.started:
            self.cleanup_done.set()
            return
        cleanup_error = None
        try:
            try:
                self.owned()
                if self.proc is not None and self.proc.poll() is None:
                    code = self.cleanup_command('stop', self.prefix + ['/bin/sh', '/opt/qf-ha/fixture-redis-enhanced.sh',
                                           'stop', '--execute', base.RUN], 45)
                    self.receipt['stopExit'] = code
                    try:
                        self.proc.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        self.receipt['serveExitBeforeTerminate'] = None
            except BaseException as error:
                self.receipt['gracefulStopError'] = type(error).__name__
            # Scope verified again before terminating only this new test distro.
            self.owned()
            code = self.cleanup_command('terminate', ['wsl.exe', '--terminate', base.NAME], 60)
            base.require(code == 0, 'Owned distro termination failed')
            if self.proc is not None:
                self.proc.wait(timeout=15)
            base.require(base.distributions() == self.before, 'WSL registration set changed')
            with socket.socket() as probe:
                probe.settimeout(.3)
                base.require(probe.connect_ex(('127.0.0.1', self.port)) != 0, 'Fixture port still open')
            self.receipt['cleanup'] = 'OWNED_DISTRO_STOPPED_PORT_CLOSED'
        except BaseException as error:
            cleanup_error = error
            self.cleanup_error = error
            self.failure = self.failure or type(error).__name__ + ': cleanup failed'
            self.receipt['cleanupErrorType'] = type(error).__name__
        finally:
            try:
                self.credentials = None
                if self.monitor is not None and self.monitor.ident is not None and not from_monitor:
                    self.monitor.join(timeout=3)
                if self.stream is not None:
                    self.stream.close()
                self.receipt['finishedUtc'] = base.utc()
                self.receipt['serveExit'] = self.proc.poll() if self.proc is not None else None
                self.receipt['status'] = 'FAILED' if self.failure else 'CLOSED'
                log = self.directory / 'serve.log'
                if log.exists():
                    self.receipt['serveLogSha256'] = sha(log)
                (self.directory / 'RUNTIME.json').write_text(json.dumps(self.receipt, indent=2) + '\n')
            except BaseException as evidence_error:
                self.cleanup_error = cleanup_error = cleanup_error or evidence_error
            finally:
                self.cleanup_done.set()
        if cleanup_error is not None:
            raise cleanup_error

    def __enter__(self):
        return self.start()

    def __exit__(self, *args):
        self.close()


def main():
    parser = argparse.ArgumentParser()
    parser.parse_args()
    print(json.dumps({"mode": "PLAN_ONLY", "production": False, "startsServices": False,
                      "execution": "Provide a fresh Redis fixture descriptor to the capacity runner"}))


if __name__ == '__main__':
    main()
