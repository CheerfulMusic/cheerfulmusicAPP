"""Read-only transport dependencies and owned loopback listener utilities."""
from __future__ import annotations

from contextlib import ExitStack, suppress
from datetime import datetime, timezone
import hashlib
import importlib
import json
import os
from pathlib import Path
import selectors
import socket
import socketserver
import ssl
import sys
import threading
import time

LOOPBACK = "127.0.0.1"
TRANSPORT_DIGESTS = {
    "provider_stub.py": "48cab90114f9ebf61c2e640650d93fa3565017011556c7c0f393e06fd69caff9",
    "windows_provider_stub.py": "12e4250d4dbeae4653cfd581a0b9cccbd6a68593eba8e6e2d1fbea0ce7d3589d",
    "windows_connect_proxy.py": "b25c890bd1fa5a139c75ea9eab76d6a242366e025dc875c971f55b29d376722e",
    "WindowsTransportSmoke.java": "0063bcb970506f4ca70c26fdf05feaff4c819d213b9a8a18e59827a958425116",
}


def load_transport(directory: Path):
    directory = directory.resolve(strict=True)
    for name, expected in TRANSPORT_DIGESTS.items():
        path = directory / name
        if path.resolve(strict=True) != path or hashlib.sha256(path.read_bytes()).hexdigest() != expected:
            raise ValueError("reviewed_transport_pin_mismatch")
    sys.path.insert(0, str(directory))
    try:
        modules = []
        for name in ("provider_stub", "windows_provider_stub", "windows_connect_proxy"):
            loaded = importlib.import_module(name)
            if Path(loaded.__file__).resolve(strict=True) != directory / (name + ".py"):
                raise ValueError("reviewed_transport_import_mismatch")
            modules.append(loaded)
        return tuple(modules)
    finally:
        sys.path.pop(0)


def private_inputs(args, acl, event_name):
    run = acl.run_directory(args.run_dir)
    certs = tuple(acl.run_path(run, name) for name in (args.tls_ca, args.tls_cert, args.tls_key))
    if len(set(certs)) != 3:
        raise ValueError("distinct_CA_leaf_and_key_files_required")
    event_file = acl.run_path(run, Path(event_name), new_file=True)
    acl.private_run_inputs(run, certs, event_file)
    return run, certs, event_file


def fixture_tls(ca_file: Path, cert_file: Path, key_file: Path, *, host: str, sni_required: bool):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes

    authorities = x509.load_pem_x509_certificates(ca_file.read_bytes())
    leaves = x509.load_pem_x509_certificates(cert_file.read_bytes())
    if len(authorities) != 1 or len(leaves) != 1:
        raise ValueError("one_CA_and_one_leaf_required")
    ca, leaf = authorities[0], leaves[0]
    if not ca.extensions.get_extension_for_class(x509.BasicConstraints).value.ca:
        raise ValueError("invalid_fixture_CA")
    if any(isinstance(ext.value, x509.BasicConstraints) and ext.value.ca for ext in leaf.extensions):
        raise ValueError("fixture_leaf_is_CA")
    names = list(leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value)
    name_type = x509.DNSName if sni_required else x509.IPAddress
    if len(names) != 1 or not isinstance(names[0], name_type) or str(names[0].value) != host:
        raise ValueError("unexpected_fixture_leaf_SAN")
    ca.verify_directly_issued_by(ca)
    leaf.verify_directly_issued_by(ca)
    now = datetime.now(timezone.utc)
    if any(not cert.not_valid_before_utc <= now <= cert.not_valid_after_utc for cert in (ca, leaf)):
        raise ValueError("fixture_certificate_not_current")

    def observe_sni(connection, offered, context):
        if (offered or "").lower() != host and (sni_required or offered):
            return ssl.ALERT_DESCRIPTION_UNRECOGNIZED_NAME
        connection.fixture_sni = offered.lower() if offered else None
        return None

    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(str(cert_file), str(key_file), password=lambda: b"")
    context.sni_callback = observe_sni
    return context, leaf.fingerprint(hashes.SHA256()).hex()


def emit(mode: str, **fields) -> None:
    print(json.dumps({"mode": mode, "kernelEgressIsolation": False, **fields}, sort_keys=True), flush=True)


class BoundedServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = False
    daemon_threads = False
    timeout = .2

    def __init__(self, port, handler, state, maximum, tls=None):
        self.state = state
        self.tls = tls
        self.slots = threading.BoundedSemaphore(maximum)
        self.request_queue_size = maximum
        self.lock = threading.Lock()
        self.stop = threading.Event()
        self.connections = set()
        self.refusals = 0
        self.transport_errors = 0
        super().__init__((LOOPBACK, port), handler, bind_and_activate=False)

    def server_bind(self):
        self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()

    def process_request(self, request, address):
        if self.stop.is_set() or address[0] != LOOPBACK or not self.slots.acquire(blocking=False):
            self.refusals += 1
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, address):
        try:
            super().process_request_thread(request, address)
        finally:
            self.slots.release()

    def finish_request(self, request, address):
        if self.tls is None:
            return self._serve(request, address, handshake=False)
        with self.tls.wrap_socket(request, server_side=True, do_handshake_on_connect=False) as secure:
            self._serve(secure, address, handshake=True)

    def _serve(self, request, address, *, handshake):
        with self.lock:
            if self.stop.is_set():
                return
            self.connections.add(request)
        try:
            if handshake:
                request.settimeout(5)
                request.do_handshake()
            request.settimeout(15)
            super().finish_request(request, address)
        finally:
            with self.lock:
                self.connections.discard(request)

    def handle_error(self, request, address):
        with self.lock:
            self.transport_errors += 1

    def signal_stop(self):
        self.stop.set()
        with self.lock:
            channels = tuple(self.connections)
        for channel in channels:
            with suppress(OSError):
                channel.shutdown(socket.SHUT_RDWR)


def serve_pair(shared, acl, run, event_file, services, controller, stop_name, maximum, seconds, **ready_fields):
    stop_file = run / stop_name
    if os.path.lexists(stop_file):
        raise ValueError("stale_stop_file")
    sink = shared.EventSink(event_file, directory_check=lambda path: path, new_file_check=acl.require_private_acl)
    controller.events = sink
    try:
        with ExitStack() as active:
            mux = active.enter_context(selectors.DefaultSelector())
            servers = []
            try:
                # Register ownership before bind/activate. Accept stays in this
                # owner thread; only bounded per-connection handlers use threads.
                for port, handler, tls in services:
                    server = active.enter_context(BoundedServer(port, handler, controller, maximum, tls))
                    servers.append(server)
                    server.server_bind()
                    server.server_activate()
                    mux.register(server, selectors.EVENT_READ)
                emit("SERVING", listeners=[f"{LOOPBACK}:{port}" for port, _, _ in services], **ready_fields)
                end = time.monotonic() + seconds
                while time.monotonic() < end and not os.path.lexists(stop_file) and not sink.failed.is_set():
                    for ready, _ in mux.select(timeout=.2):
                        ready.fileobj.handle_request()
            except KeyboardInterrupt:
                pass
            finally:
                for server in servers:
                    server.signal_stop()
        emit("FIXTURE_FAILED" if sink.failed.is_set() else "STOPPED",
             eventLedgerOk=not sink.failed.is_set(), counts=dict(controller.counts),
             connectionRefusals=sum(server.refusals for server in servers),
             transportErrors=sum(server.transport_errors for server in servers))
        return int(sink.failed.is_set()) * 2
    finally:
        sink.close()


def common_arguments(parser):
    parser.add_argument("--serve", action="store_true")
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--run-dir", type=Path)
    parser.add_argument("--transport-dir", type=Path)
    parser.add_argument("--tls-ca", type=Path)
    parser.add_argument("--tls-cert", type=Path)
    parser.add_argument("--tls-key", type=Path)
    parser.add_argument("--max-connections", type=int, default=48)
    parser.add_argument("--run-seconds", type=int, default=1800)
    return parser.parse_args()


def explicit_windows_run(args) -> bool:
    if not args.serve and not args.execute:
        return False
    if not (args.serve and args.execute and args.run_dir and args.transport_dir
            and all((args.tls_ca, args.tls_cert, args.tls_key)) and sys.platform == "win32"
            and 1 <= args.max_connections <= 96 and 1 <= args.run_seconds <= 7200):
        raise ValueError("explicit_bounded_windows_fixture_inputs_required")
    return True
