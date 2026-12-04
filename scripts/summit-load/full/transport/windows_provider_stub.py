#!/usr/bin/env python3
"""Windows loopback TLS supplier fixture. Default invocation is plan-only.

Run with --serve --execute, an existing private --run-dir, a high --port, the
run-local --tls-ca, --tls-cert, --tls-key, and a new --events-out JSONL path.
Use --profile-id to select the unchanged supplier delays. An optional
--fault-plan is a qf-summit-provider-faults-v1 JSON document bound to the run
directory name. Create windows-provider.stop in that directory to stop.
"""
from __future__ import annotations

import argparse
import base64
import json
import os
from pathlib import Path
import re
import socket
import ssl
import stat
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone
from http.server import ThreadingHTTPServer

if __name__ == "__main__":
    sys.dont_write_bytecode = True

from provider_stub import (
    CreateFault,
    HOSTS,
    PROFILE_IDS,
    EventSink,
    FixtureState,
    Handler,
    load_tokens,
    parse_fault_plan,
    scenario_profile,
)

LOOPBACK = "127.0.0.1"
STOP_FILE = "windows-provider.stop"
SMOKE_PATH = "/__qf_transport_smoke"
HANDSHAKE_SECONDS = 5
REQUEST_IDLE_SECONDS = 15

# The actual on-disk DACL is read with the OS. An inherited allow ACE is
# acceptable only if it names the running user or LocalSystem.
CHECK_DACL = r"""
$ErrorActionPreference = 'Stop'
try {
    $current = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    $allowed = @($current, 'S-1-5-18')
    $paths = ConvertFrom-Json -InputObject $env:QF_WINDOWS_STUB_ACL_PATHS
    foreach ($path in $paths) {
        $acl = Get-Acl -LiteralPath $path
        $owner = $acl.GetOwner([Security.Principal.SecurityIdentifier]).Value
        if ($owner -notin $allowed) { exit 3 }
        $sd = [Security.AccessControl.RawSecurityDescriptor]::new(
            $acl.GetSecurityDescriptorBinaryForm(), 0)
        if ($null -eq $sd.DiscretionaryAcl) { exit 3 }
        $currentCanAccess = $false
        foreach ($ace in $sd.DiscretionaryAcl) {
            if ($ace.AceType -eq [Security.AccessControl.AceType]::AccessDenied) { continue }
            if ($ace.AceType -ne [Security.AccessControl.AceType]::AccessAllowed) { exit 3 }
            if ($ace.SecurityIdentifier.Value -notin $allowed) { exit 3 }
            if ($ace.SecurityIdentifier.Value -eq $current -and $ace.AccessMask -ne 0 -and
                -not $ace.AceFlags.HasFlag([Security.AccessControl.AceFlags]::InheritOnly)) {
                $currentCanAccess = $true
            }
        }
        if (-not $currentCanAccess) { exit 3 }
    }
} catch { exit 4 }
exit 0
"""


class Refused(ValueError):
    """A startup refusal with a fixed, non-sensitive reason."""


def emit(mode: str, **fields: object) -> None:
    print(json.dumps({"mode": mode, "kernelEgressIsolation": False, **fields}, sort_keys=True), flush=True)


def checked_path(path: Path, *, directory: bool) -> Path:
    info = path.lstat()
    kind = stat.S_ISDIR if directory else stat.S_ISREG
    if not kind(info.st_mode) or info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
        raise Refused("run_paths_must_be_regular_local_entries")
    return path


def run_directory(value: Path) -> Path:
    candidate = value.absolute()
    if (not re.fullmatch(r"[A-Za-z]:", candidate.drive)
            or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,79}", candidate.name)):
        raise Refused("private_local_run_directory_required")
    result = checked_path(candidate, directory=True).resolve(strict=True)
    if result != candidate:
        raise Refused("run_directory_must_use_its_resolved_path")
    return result


def run_path(run: Path, argument: Path, *, new_file: bool = False) -> Path:
    path = argument if argument.is_absolute() else run / argument
    if not path.is_relative_to(run):
        raise Refused("files_must_be_inside_the_run_directory")
    relative = path.relative_to(run).parts
    if not relative or any(part in (".", "..") or part.endswith((".", " ")) or ":" in part for part in relative):
        raise Refused("invalid_run_file_path")
    for parent in reversed(path.parents):
        if parent.is_relative_to(run):
            checked_path(parent, directory=True)
    if not new_file:
        return checked_path(path, directory=False)
    if os.path.lexists(path):
        raise Refused("event_file_must_be_new")
    return path


def require_private_acl(*paths: Path) -> None:
    system_root = os.environ.get("SystemRoot")
    if not system_root:
        raise Refused("windows_system_powershell_required")
    executable = Path(system_root, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
    encoded = base64.b64encode(CHECK_DACL.encode("utf-16-le")).decode("ascii")
    child_env = dict(os.environ, QF_WINDOWS_STUB_ACL_PATHS=json.dumps([str(path) for path in paths]))
    for name in ("QF_TEST_KIE_PRIMARY_TOKEN", "QF_TEST_KIE_MUSIC_B_TOKEN",
                 "QF_TEST_KIE_MUSIC_C_TOKEN", "QF_TEST_ACE_TOKEN"):
        child_env.pop(name, None)
    result = subprocess.run([str(executable), "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded],
                            env=child_env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                            stderr=subprocess.DEVNULL, timeout=20, check=False,
                            creationflags=subprocess.CREATE_NO_WINDOW)
    if result.returncode:
        raise Refused("windows_dacl_not_verified_for_current_user_and_system")


def private_run_inputs(run: Path, inputs: tuple[Path, ...], event_file: Path) -> None:
    entries = {run, *inputs}
    for path in (*inputs, event_file):
        entries.update(parent for parent in path.parents if parent.is_relative_to(run))
    require_private_acl(*sorted(entries))


def unique_json_object(fields: list[tuple[str, object]]) -> dict:
    result = dict(fields)
    if len(result) != len(fields):
        raise Refused("duplicate_fault_file_field")
    return result


def load_faults(path: Path | None, run_id: str) -> tuple[CreateFault, ...]:
    if path is None:
        return ()
    if path.stat().st_size > 16 * 1024:
        raise Refused("fault_file_too_large")
    try:
        document = json.loads(path.read_text(encoding="utf-8-sig"), object_pairs_hook=unique_json_object)
        return parse_fault_plan(document, run_id)
    except ValueError as exc:
        raise Refused("invalid_run_bound_fault_file") from exc


def observe_sni(client: ssl.SSLSocket, name: str | None, context: ssl.SSLContext) -> int | None:
    observed = name.lower() if name else None
    if observed not in HOSTS:
        return ssl.ALERT_DESCRIPTION_UNRECOGNIZED_NAME
    client.fixture_sni = observed
    return None


def tls_context(ca_path: Path, cert_path: Path, key_path: Path) -> tuple[ssl.SSLContext, str, str]:
    from cryptography import x509
    from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
    from cryptography.hazmat.primitives import hashes

    ca_certificates = x509.load_pem_x509_certificates(ca_path.read_bytes())
    leaf_certificates = x509.load_pem_x509_certificates(cert_path.read_bytes())
    if len(ca_certificates) != 1 or len(leaf_certificates) != 1:
        raise Refused("one_private_ca_and_one_leaf_required")
    ca, leaf = ca_certificates[0], leaf_certificates[0]
    try:
        if not ca.extensions.get_extension_for_class(x509.BasicConstraints).value.ca:
            raise Refused("fixture_ca_required")
        leaf_constraints = [item.value for item in leaf.extensions if isinstance(item.value, x509.BasicConstraints)]
        if leaf_constraints and leaf_constraints[0].ca:
            raise Refused("fixture_leaf_cannot_be_a_ca")
        sans = list(leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value)
        if (len(sans) != len(HOSTS) or any(not isinstance(name, x509.DNSName) for name in sans)
                or {name.value.lower() for name in sans} != HOSTS):
            raise Refused("fixture_certificate_exact_san_required")
        ca.verify_directly_issued_by(ca)
        leaf.verify_directly_issued_by(ca)
    except Refused:
        raise
    except (x509.ExtensionNotFound, InvalidSignature, UnsupportedAlgorithm, ValueError) as exc:
        raise Refused("private_fixture_certificate_validation_failed") from exc
    now = datetime.now(timezone.utc)
    if any(not cert.not_valid_before_utc <= now <= cert.not_valid_after_utc for cert in (ca, leaf)):
        raise Refused("fixture_certificate_not_current")

    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(str(cert_path), str(key_path), password=lambda: b"")
    context.sni_callback = observe_sni
    return context, ca.fingerprint(hashes.SHA256()).hex(), leaf.fingerprint(hashes.SHA256()).hex()


def normalized_request_host(values: list[str]) -> str:
    if len(values) != 1:
        return ""
    authority = values[0].lower()
    host = authority.removesuffix(":443")
    return host if host in HOSTS else ""


class WindowsHandler(Handler):
    def _host(self) -> str:
        return normalized_request_host(self.headers.get_all("Host", []))

    def parse_request(self) -> bool:
        if not super().parse_request():
            return False
        host = self._host()
        if not host or host != getattr(self.connection, "fixture_sni", None):
            now = time.monotonic_ns()
            self._record("transport", "host_sni_mismatch", None, None, None, None, 421, None, now, now)
            self._json(421, {"error": "fixture_host_sni_mismatch"})
            return False
        return True

    def handle_expect_100(self) -> bool:
        self._json(417, {"error": "fixture_expect_not_supported"})
        return False

    def do_GET(self) -> None:
        if self.path != SMOKE_PATH:
            super().do_GET()
            return
        host, sni = self._host(), self.connection.fixture_sni
        now = time.monotonic_ns()
        self._record("transport", "transport_smoke", None, None, None, None, 204, "observed", now, now)
        self._send(204, extra={"X-QF-Smoke-Host": host, "X-QF-Smoke-SNI": sni})


class WindowsProviderServer(ThreadingHTTPServer):
    allow_reuse_address = False
    daemon_threads = False
    timeout = 0.25

    def __init__(self, port: int, context: ssl.SSLContext, state: FixtureState, max_connections: int):
        self.context = context
        self.fixture_state = state
        self.slots = threading.BoundedSemaphore(max_connections)
        self.activity = threading.Lock()
        self.connections: set[ssl.SSLSocket] = set()
        self.closing = False
        self.transport_errors = 0
        self.connection_refusals = 0
        self.request_queue_size = max_connections
        super().__init__((LOOPBACK, port), WindowsHandler)

    def server_bind(self) -> None:
        self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()

    def process_request(self, request, address) -> None:
        if address[0] != LOOPBACK or not self.slots.acquire(blocking=False):
            self.connection_refusals += 1
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, address) -> None:
        try:
            super().process_request_thread(request, address)
        finally:
            self.slots.release()

    def finish_request(self, request, address) -> None:
        with self.context.wrap_socket(request, server_side=True, do_handshake_on_connect=False) as secure:
            with self.activity:
                if self.closing:
                    return
                self.connections.add(secure)
            try:
                secure.settimeout(HANDSHAKE_SECONDS)
                secure.do_handshake()
                secure.settimeout(REQUEST_IDLE_SECONDS)
                super().finish_request(secure, address)
            finally:
                with self.activity:
                    self.connections.discard(secure)

    def handle_error(self, request, address) -> None:
        with self.activity:
            self.transport_errors += 1

    def server_close(self) -> None:
        with self.activity:
            self.closing = True
            connections = tuple(self.connections)
        for connection in connections:
            try:
                connection.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        super().server_close()


def parser_for_cli() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serve", action="store_true")
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--run-dir", type=Path)
    parser.add_argument("--port", type=int)
    parser.add_argument("--tls-ca", type=Path)
    parser.add_argument("--tls-cert", type=Path)
    parser.add_argument("--tls-key", type=Path)
    parser.add_argument("--events-out", type=Path)
    parser.add_argument("--profile-id", choices=sorted(PROFILE_IDS))
    parser.add_argument("--fault-plan", type=Path)
    parser.add_argument("--max-connections", type=int, default=48)
    parser.add_argument("--run-seconds", type=int, default=1800)
    return parser


def main() -> int:
    parser = parser_for_cli()
    args = parser.parse_args()
    if not args.serve and not args.execute:
        emit("PLAN_ONLY", bindHost=LOOPBACK, portRange=[49152, 65535], tlsHosts=sorted(HOSTS),
             profiles=sorted(PROFILE_IDS), syntheticOnly=True)
        return 0
    required = (args.run_dir, args.port, args.tls_ca, args.tls_cert, args.tls_key, args.events_out, args.profile_id)
    if not (args.serve and args.execute and all(required)):
        parser.error("serve requires --serve --execute --run-dir --port --tls-ca --tls-cert --tls-key --events-out --profile-id")
    if sys.platform != "win32":
        emit("NOT_STARTED", reason="windows_required")
        return 2
    if not (49152 <= args.port <= 65535 and 1 <= args.max_connections <= 96 and 1 <= args.run_seconds <= 7200):
        emit("NOT_STARTED", reason="fixture_port_or_runtime_limit_out_of_bounds")
        return 2

    started = False
    try:
        run = run_directory(args.run_dir)
        stop_file = run / STOP_FILE
        if os.path.lexists(stop_file):
            raise Refused("stop_file_already_present")
        ca = run_path(run, args.tls_ca)
        cert = run_path(run, args.tls_cert)
        key = run_path(run, args.tls_key)
        event_file = run_path(run, args.events_out, new_file=True)
        fault_file = run_path(run, args.fault_plan) if args.fault_plan else None
        inputs = (ca, cert, key) if fault_file is None else (ca, cert, key, fault_file)
        if len(set(inputs)) != len(inputs):
            raise Refused("fixture_input_files_must_be_distinct")
        private_run_inputs(run, inputs, event_file)
        faults = load_faults(fault_file, run.name)
        tokens, ace_token = load_tokens()
        profile = scenario_profile(args.profile_id)
        context, ca_pin, cert_pin = tls_context(ca, cert, key)
        sink = EventSink(event_file, directory_check=lambda path: path, new_file_check=require_private_acl)
        try:
            state = FixtureState(profile, tokens, ace_token, sink, faults)
            with WindowsProviderServer(args.port, context, state, args.max_connections) as server:
                started = True
                emit("SERVING_SYNTHETIC_FIXTURE", bind=f"{LOOPBACK}:{args.port}", runId=run.name,
                     profileId=profile["profileId"], caDerSha256=ca_pin, certificateDerSha256=cert_pin,
                     faultRuleCount=len(faults), maxConnections=args.max_connections, eventsOut=event_file.name,
                     wavBytes=len(state.wav), wavSha256=state.wav_sha256, trackSha256=state.track_digests)
                deadline = time.monotonic() + args.run_seconds
                try:
                    while time.monotonic() < deadline and not os.path.lexists(stop_file) and not sink.failed.is_set():
                        server.handle_request()
                except KeyboardInterrupt:
                    pass
            if sink.failed.is_set():
                emit("FIXTURE_FAILED", reason="event_ledger_not_durable")
                return 2
            emit("STOPPED", upstreamCreates=state.sequence, unappliedFaults=len(state.faults),
                 connectionRefusals=server.connection_refusals, transportErrors=server.transport_errors)
        finally:
            sink.close()
        return 0
    except (Refused, ImportError, OSError, ValueError, RuntimeError, subprocess.SubprocessError) as exc:
        emit("FIXTURE_FAILED" if started else "NOT_STARTED",
             reason=str(exc) if isinstance(exc, Refused) else type(exc).__name__)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
