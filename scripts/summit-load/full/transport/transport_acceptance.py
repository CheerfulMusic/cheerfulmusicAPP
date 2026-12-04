"""Synthetic Windows transport preflight. Default is plan only; no WSL or database.

Certificate API reference: pyca/cryptography tag 50.0.2, docs/x509/tutorial.rst.
The negative SAN listener is separate from the strictly validated supplier stub.
"""
import argparse
import base64
import contextlib
import ctypes
from datetime import datetime, timedelta, timezone
import hashlib
from http.server import BaseHTTPRequestHandler, HTTPServer
import importlib.metadata
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import threading
import time

HERE = Path(__file__).resolve().parent
FIXTURE = HERE
JAVA = None
HOSTS = ('api.kie.ai', 'api.acemusic.ai', 'media.summit.invalid')
PINS = {
    'provider_stub.py': '48cab90114f9ebf61c2e640650d93fa3565017011556c7c0f393e06fd69caff9',
    'windows_provider_stub.py': '12e4250d4dbeae4653cfd581a0b9cccbd6a68593eba8e6e2d1fbea0ce7d3589d',
    'windows_connect_proxy.py': 'b25c890bd1fa5a139c75ea9eab76d6a242366e025dc875c971f55b29d376722e',
    'WindowsTransportSmoke.java': '0063bcb970506f4ca70c26fdf05feaff4c819d213b9a8a18e59827a958425116',
}
PORTS = (55180, 55181, 55182, 55183)
STORE_PASS = 'synthetic-public-ca-only'


def require(condition, code):
    if not condition:
        raise RuntimeError(code)


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def write(path, value):
    Path(path).write_text(json.dumps(value, indent=2) + '\n', encoding='utf-8')


def utc():
    return datetime.now(timezone.utc).isoformat()


class Memory(ctypes.Structure):
    _fields_ = [('length', ctypes.c_ulong), ('load', ctypes.c_ulong)] + [
        (key, ctypes.c_ulonglong) for key in ('totalPhys', 'availPhys', 'totalPageFile',
        'availPageFile', 'totalVirtual', 'availVirtual', 'availExtendedVirtual')]


def memory():
    value = Memory()
    value.length = ctypes.sizeof(value)
    require(ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(value)), 'MEMORY_OBSERVATION_FAILED')
    return value.availPhys


def port_closed(port):
    with socket.socket() as client:
        client.settimeout(.2)
        return client.connect_ex(('127.0.0.1', port)) != 0


def protect_directory(path, env):
    code = r"""
$ErrorActionPreference='Stop'
$p=$env:QF_TRANSPORT_NEW_DIRECTORY
$sid=[Security.Principal.WindowsIdentity]::GetCurrent().User
$system=[Security.Principal.SecurityIdentifier]::new('S-1-5-18')
$acl=[Security.AccessControl.DirectorySecurity]::new()
$acl.SetOwner($sid)
$acl.SetAccessRuleProtection($true,$false)
foreach($who in @($sid,$system)) {
  $rule=[Security.AccessControl.FileSystemAccessRule]::new($who,'FullControl','ContainerInherit,ObjectInherit','None','Allow')
  $acl.AddAccessRule($rule)
}
Set-Acl -LiteralPath $p -AclObject $acl
"""
    system_root = env.get('SYSTEMROOT') or env.get('SystemRoot')
    require(system_root, 'SYSTEMROOT_REQUIRED')
    command = [str(Path(system_root) / 'System32/WindowsPowerShell/v1.0/powershell.exe'),
               '-NoProfile', '-NonInteractive', '-EncodedCommand',
               base64.b64encode(code.encode('utf-16-le')).decode('ascii')]
    result = subprocess.run(command, env={**env, 'QF_TRANSPORT_NEW_DIRECTORY': str(path)},
                            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                            stderr=subprocess.DEVNULL, timeout=20, creationflags=subprocess.CREATE_NO_WINDOW)
    require(result.returncode == 0, 'PRIVATE_DACL_SETUP_FAILED')


def certificates(run):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID, ExtendedKeyUsageOID
    now = datetime.now(timezone.utc)

    def ca(label):
        key = ec.generate_private_key(ec.SECP256R1())
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, label)])
        cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now-timedelta(minutes=5)).not_valid_after(now+timedelta(hours=3))
                .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
                .add_extension(x509.KeyUsage(True, False, False, False, False, True, True, False, False), critical=True)
                .sign(key, hashes.SHA256()))
        return key, cert

    issuer_key, issuer = ca('Summit synthetic transport CA')
    _, unrelated = ca('Unrelated synthetic negative CA')
    (run/'ca.pem').write_bytes(issuer.public_bytes(serialization.Encoding.PEM))
    (run/'unrelated-ca.pem').write_bytes(unrelated.public_bytes(serialization.Encoding.PEM))
    for label, names in [('leaf', HOSTS), ('wrong-san', ('wrong.summit.invalid',))]:
        key = ec.generate_private_key(ec.SECP256R1())
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, names[0])])
        cert = (x509.CertificateBuilder().subject_name(subject).issuer_name(issuer.subject)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now-timedelta(minutes=5)).not_valid_after(now+timedelta(hours=2))
                .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
                .add_extension(x509.SubjectAlternativeName([x509.DNSName(name) for name in names]), critical=False)
                .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
                .sign(issuer_key, hashes.SHA256()))
        (run/(label+'.pem')).write_bytes(cert.public_bytes(serialization.Encoding.PEM))
        (run/(label+'-key.pem')).write_bytes(key.private_bytes(serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    # CA signing keys are never written. These leaf keys are synthetic and remain in the private run.


class Runner:
    def __init__(self, run, env, report):
        self.run, self.env, self.report = run, env, report
        self.children = []
        self.deadline = time.monotonic()+240

    def check(self):
        require(time.monotonic() < self.deadline, 'TRANSPORT_240_SECOND_BUDGET')
        require(memory() >= 2*1024**3, 'HOST_MEMORY_FLOOR')
        require(shutil.disk_usage('D:/').free >= 1024**3, 'DISK_FLOOR')

    def start(self, label, argv, env=None):
        self.check()
        log = self.run/(label+'.log')
        stream = log.open('xb')
        process = None
        row = {'label': label, 'pid': None, 'startedUtc': utc(), 'exitCode': None}
        try:
            process = subprocess.Popen(argv, env=env or self.env, cwd=self.run, stdin=subprocess.DEVNULL,
                stdout=stream, stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            row['pid'] = process.pid
            entry = (process, stream, log, row)
            self.children.append(entry)
            self.report['processes'].append(row)
            return entry
        except BaseException:
            if process is not None:
                # Registration itself can fail or be interrupted after Popen succeeded.
                self.finish((process, stream, log, row))
            else:
                stream.close()
            raise

    def finish(self, entry):
        process, stream, log, row = entry
        if row.get('cleanupFinalized') and process.poll() is not None:
            return
        failure = None
        try:
            if process.poll() is None:
                subprocess.run(['taskkill.exe', '/PID', str(process.pid), '/T', '/F'],
                    stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                    timeout=15, creationflags=subprocess.CREATE_NO_WINDOW)
            process.wait(timeout=15)
        except BaseException as error:
            failure = error
            row['cleanupFailureType'] = type(error).__name__
        finally:
            row['exitCode'] = process.poll()
            row['stillAlive'] = row['exitCode'] is None
            if not row['stillAlive']:
                row.setdefault('finishedUtc', utc())
            try:
                stream.close()
                row['logSha256'] = sha(log)
            except BaseException as log_error:
                failure = failure or log_error
                row['logFinalizationErrorType'] = type(log_error).__name__
            row['cleanupFinalized'] = failure is None and not row['stillAlive']
        if failure is not None:
            raise failure

    def command(self, label, argv, timeout=60):
        entry = self.start(label, argv)
        process = entry[0]
        deadline = time.monotonic()+timeout
        try:
            while process.poll() is None:
                self.check()
                require(time.monotonic() < deadline, 'CHILD_TIMEOUT:'+label)
                time.sleep(.1)
        finally:
            self.finish(entry)
        require(process.returncode == 0, 'CHILD_FAILED:'+label)
        return entry[2].read_text(encoding='utf-8', errors='replace')

    def ready(self, entry, text):
        deadline = time.monotonic()+30
        while text not in entry[2].read_text(encoding='utf-8', errors='replace'):
            self.check()
            require(entry[0].poll() is None, 'SERVICE_EARLY_EXIT:'+entry[3]['label'])
            require(time.monotonic() < deadline, 'SERVICE_NOT_READY:'+entry[3]['label'])
            time.sleep(.1)

    def stop_service(self, entry, marker):
        (self.run/marker).touch(exist_ok=False)
        try:
            entry[0].wait(timeout=15)
        finally:
            self.finish(entry)
        require(entry[0].returncode == 0, 'SERVICE_STOP_FAILED')

    def close(self):
        failures = []
        for entry in reversed(self.children):
            try:
                self.finish(entry)
            except BaseException as error:
                failures.append(type(error).__name__)
        require(not failures, 'OWNED_CHILD_CLEANUP_FAILED')


@contextlib.contextmanager
def negative_san_listener(run, report):
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            report['negativeSanHttpRequests'] += 1
            self.send_response(418)
            self.send_header('Content-Length', '0')
            self.end_headers()
        def log_message(self, *_):
            pass
    class Server(HTTPServer):
        allow_reuse_address = False
        def server_bind(self):
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            super().server_bind()
        def get_request(self):
            raw, address = self.socket.accept()
            raw.settimeout(3)
            try:
                return context.wrap_socket(raw, server_side=True), address
            except BaseException:
                raw.close()
                raise
        def handle_error(self, *_):
            pass
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(run/'wrong-san.pem', run/'wrong-san-key.pem')
    server = None
    thread = None
    started = threading.Event()
    stop = threading.Event()
    try:
        server = Server(('127.0.0.1', 55183), Handler)
        server.timeout = .2
        def serve():
            started.set()
            while not stop.is_set():
                try:
                    server.handle_request()
                except OSError:
                    if not stop.is_set():
                        raise
        thread = threading.Thread(target=serve, daemon=False)
        thread.start()
        require(started.wait(3), 'NEGATIVE_TLS_THREAD_START_TIMEOUT')
        client = ssl.create_default_context(cafile=run/'ca.pem')
        with socket.create_connection(('127.0.0.1', 55183), timeout=3) as raw:
            with client.wrap_socket(raw, server_hostname='wrong.summit.invalid') as secure:
                secure.sendall(b'GET / HTTP/1.0\r\nHost: wrong.summit.invalid\r\n\r\n')
                require(b' 418 ' in secure.recv(512), 'NEGATIVE_CERT_POSITIVE_CONTROL_FAILED')
        report['negativeSanPositiveControl'] = True
        yield
    finally:
        # No shutdown() wait on a serve_forever() event when thread startup failed.
        stop.set()
        if server is not None:
            server.server_close()
        if thread is not None:
            if thread.ident is None:
                started.wait(1)
            if thread.ident is not None:
                thread.join(timeout=5)
            require(not thread.is_alive(), 'NEGATIVE_TLS_THREAD_NOT_CLOSED')


def execute(work_root):
    require(work_root.drive.casefold() == "d:" and work_root.resolve(strict=True) == work_root
            and work_root.is_dir(), "TRANSPORT_CANONICAL_D_WORK_ROOT")
    require(sys.platform == 'win32', 'WINDOWS_REQUIRED')
    require(importlib.metadata.version('cryptography') == '50.0.2', 'CRYPTOGRAPHY_VERSION_CHANGED')
    require(memory() >= 3*1024**3, 'START_MEMORY_HEADROOM')
    for port in PORTS:
        require(port_closed(port), 'PORT_ALREADY_OWNED:'+str(port))
    run = work_root/(datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')+'-'+secrets.token_hex(4))
    require(run.resolve().drive.lower() == 'd:', 'D_DRIVE_REQUIRED')
    run.mkdir(parents=True, exist_ok=False)
    env = {k: v for k, v in os.environ.items() if k.upper() in {
        'SYSTEMROOT','WINDIR','COMSPEC','PATHEXT','PATH','NUMBER_OF_PROCESSORS','PROCESSOR_ARCHITECTURE','OS'}}
    report = {'format':'qf-windows-transport-acceptance-v1','startedUtc':utc(),'status':'RUNNING',
              'kernelEgressIsolation':False,'actualProviderAdaptersTested':False,'redisTested':False,
              'processes':[],'sourcePins':PINS,'negativeSanHttpRequests':0}
    runner = Runner(run, env, report)
    failed = None
    try:
        protect_directory(run, env)
        report['privateDirectoryAclEstablished'] = True
        for name in ('tmp', 'home'):
            (run/name).mkdir()
        env.update(TEMP=str(run/'tmp'), TMP=str(run/'tmp'), HOME=str(run/'home'), USERPROFILE=str(run/'home'),
                   APPDATA=str(run/'home'), LOCALAPPDATA=str(run/'home'), PYTHONDONTWRITEBYTECODE='1')
        certificates(run)
        for name in ('ca', 'unrelated-ca'):
            runner.command('keytool-'+name, [str(JAVA/'keytool.exe'), '-J-Xmx128m', '-importcert', '-noprompt',
                '-alias','fixture-ca','-file',str(run/(name+'.pem')),'-keystore',str(run/(name+'.p12')),
                '-storetype','PKCS12','-storepass',STORE_PASS])
        (run/'hosts.txt').write_text(''.join('203.0.113.1 '+host+'\n' for host in HOSTS), encoding='ascii')
        (run/'hosts-direct.txt').write_text((run/'hosts.txt').read_text()+'127.0.0.1 connect-direct-probe.summit.invalid\n', encoding='ascii')
        provider_env = dict(env)
        for name in ('KIE_PRIMARY','KIE_MUSIC_B','KIE_MUSIC_C','ACE'):
            provider_env['QF_TEST_'+name+'_TOKEN'] = 'SYNTHETIC_ONLY_'+secrets.token_hex(16)
        provider = runner.start('provider', [sys.executable,'-B',str(FIXTURE/'windows_provider_stub.py'),
            '--serve','--execute','--run-dir',str(run),'--port','55181','--tls-ca','ca.pem',
            '--tls-cert','leaf.pem','--tls-key','leaf-key.pem','--events-out','provider-events.jsonl',
            '--profile-id','application-capacity-ceiling-v1','--run-seconds','180'], provider_env)
        runner.ready(provider, 'SERVING_SYNTHETIC_FIXTURE')

        def proxy(label, port, media_port):
            config = {'format':'qf-summit-windows-connect-v1','runId':run.name,'syntheticOnly':True,
                      'listenPort':port,'stubPorts':{host+':443':media_port if host == HOSTS[2] else 55181 for host in HOSTS},
                      'maxConnections':16,'idleSeconds':10,'runSeconds':180}
            file = run/(label+'.json')
            write(file, config)
            entry = runner.start(label, [sys.executable,'-B',str(FIXTURE/'windows_connect_proxy.py'),
                '--serve','--execute','--run-dir',str(run),'--config',str(file)])
            runner.ready(entry, '"event":"ready"')
            return entry

        def smoke(label, mode, port, store='ca', direct=False):
            log = runner.command(label, [str(JAVA/'java.exe'),'-Xmx192m','-XX:ActiveProcessorCount=2',
                '-Djava.io.tmpdir='+str(run/'tmp'),'-Duser.home='+str(run/'home'),
                '-Djdk.net.hosts.file='+str(run/('hosts-direct.txt' if direct else 'hosts.txt')),
                '-Djavax.net.ssl.trustStore='+str(run/(store+'.p12')),'-Djavax.net.ssl.trustStoreType=PKCS12',
                '-Djavax.net.ssl.trustStorePassword='+STORE_PASS,
                '-Dhttp.proxyHost=127.0.0.1','-Dhttps.proxyHost=127.0.0.1',
                '-Dhttp.proxyPort='+str(port),'-Dhttps.proxyPort='+str(port),'-Dhttp.nonProxyHosts=',
                '-Djava.net.useSystemProxies=false',str(FIXTURE/'WindowsTransportSmoke.java'),
                '--execute',mode,str(run),str(port)])
            report[label] = next(json.loads(line) for line in log.splitlines() if line.startswith('{"stage"'))

        good = proxy('proxy-good', 55180, 55181)
        smoke('good', 'good', 55180)
        smoke('wrong-ca', 'bad-cert', 55180, 'unrelated-ca')
        with negative_san_listener(run, report):
            negative = proxy('proxy-negative', 55182, 55183)
            smoke('wrong-san', 'bad-cert', 55182)
            require(report['negativeSanHttpRequests'] == 1, 'WRONG_SAN_REACHED_HTTP')
        # Both proxy instances honor the same run-local stop marker.
        runner.stop_service(good, 'windows-connect.stop')
        negative[0].wait(timeout=15)
        runner.finish(negative)
        require(negative[0].returncode == 0 and port_closed(55180) and port_closed(55182), 'PROXY_STOP_NOT_PROVEN')
        smoke('proxy-down', 'proxy-down', 55180, direct=True)
        runner.stop_service(provider, 'windows-provider.stop')
        report['status'] = 'TRANSPORT_PASS'
    except BaseException as error:
        failed = error
        report.update(status='FAIL', failureType=type(error).__name__,
                      failureCode=str(error) if isinstance(error, RuntimeError) else 'UNEXPECTED_ERROR')
    finally:
        try:
            runner.close()
        except BaseException as cleanup:
            failed = failed or cleanup
            report.update(status='FAIL', cleanupFailureType=type(cleanup).__name__)
        port_states = {}
        for port in PORTS:
            try:
                port_states[str(port)] = port_closed(port)
            except BaseException:
                port_states[str(port)] = 'UNKNOWN'
        report['portClosedReadback'] = port_states
        report['portsClosed'] = all(value is True for value in port_states.values())
        if not report['portsClosed']:
            failed = failed or RuntimeError('OWNED_TRANSPORT_PORT_STILL_OPEN_OR_UNKNOWN')
            report['status'] = 'FAIL'
        report['finishedUtc'] = utc()
        write(run/'RESULT.json', report)
    print(json.dumps({'status':report['status'],'report':str(run/'RESULT.json'),'sha256':sha(run/'RESULT.json')}))
    if failed is not None:
        raise RuntimeError('TRANSPORT_ACCEPTANCE_FAILED_SEE_PRIVATE_REPORT') from None


def main():
    global JAVA
    parser = argparse.ArgumentParser()
    parser.add_argument('--execute', action='store_true')
    parser.add_argument("--work-root", type=Path)
    parser.add_argument("--java-bin", type=Path)
    args = parser.parse_args()
    for name, expected in PINS.items():
        require(sha(FIXTURE/name) == expected, 'FIXTURE_SOURCE_CHANGED:'+name)
    if not args.execute:
        print(json.dumps({'status':'PLAN_ONLY','ports':PORTS,'sourcePins':PINS,'kernelEgressIsolation':False,
                          'startsServices':False,'defaultCredentialRead':False,'WSL':False,'database':False}))
        return
    require(args.work_root is not None and args.java_bin is not None, "TRANSPORT_EXPLICIT_PATHS_REQUIRED")
    JAVA = args.java_bin.resolve(strict=True)
    require(JAVA == args.java_bin and JAVA.is_dir() and JAVA.drive.casefold() == "d:", "TRANSPORT_CANONICAL_JAVA_BIN")
    execute(args.work_root)


if __name__ == '__main__':
    main()
