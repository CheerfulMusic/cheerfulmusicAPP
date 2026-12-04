#!/usr/bin/env python3
"""Windows-only fixture CONNECT gateway. Default plan performs no socket I/O.

Config in the pre-created run directory:
{"format":"qf-summit-windows-connect-v1","runId":"example-run","syntheticOnly":true,
 "listenPort":55180,"stubPorts":{"api.kie.ai:443":55181,"api.acemusic.ai:443":55181,
 "media.summit.invalid:443":55181},"maxConnections":32,"idleSeconds":45,"runSeconds":1800}

Launch with --serve --execute --run-dir <directory> --config <file-in-directory>.
Capture stdout as JSONL. An existing windows-connect.stop blocks launch, and creating
that file during the run gracefully closes the listener and its owned tunnels.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
import json
from pathlib import Path
import re
import select
import socket
import sys
from threading import BoundedSemaphore, Event, Lock
import time

LOOPBACK = "127.0.0.1"
AUTHORITIES = frozenset(("api.kie.ai:443", "api.acemusic.ai:443", "media.summit.invalid:443"))
HEADER_LIMIT = 8192
BUFFER_LIMIT = 64 * 1024
TICK = 0.25
REQUEST = re.compile(rb"CONNECT ([!-~]{1,128}) HTTP/1\.[01]")
FIELD = re.compile(rb"[!#$%&'*+.^_`|~0-9A-Za-z-]+")
FIELD_VALUE = re.compile(rb"[\x09\x20-\x7e]*")
FORBIDDEN_FIELDS = {b"authorization", b"proxy-authorization", b"content-length",
                    b"transfer-encoding", b"trailer", b"upgrade"}
RESPONSES = {
    400: "Bad Request", 403: "Forbidden", 405: "Method Not Allowed",
    408: "Request Timeout", 431: "Request Header Fields Too Large",
    502: "Bad Gateway", 503: "Service Unavailable",
}
LOG_LOCK = Lock()


class Rejected(Exception):
    def __init__(self, code: int, result: str):
        self.code = code
        self.result = result


@dataclass(frozen=True)
class Config:
    listen_port: int
    stub_ports: dict[str, int]
    max_connections: int
    idle_seconds: int
    run_seconds: int


@dataclass
class ByteCounts:
    to_stub: int = 0
    to_client: int = 0


def emit(**event: object) -> None:
    with LOG_LOCK:
        print(json.dumps(event, separators=(",", ":"), sort_keys=True), flush=True)


def bounded_int(value: object, lower: int, upper: int) -> int:
    if type(value) is not int or not lower <= value <= upper:
        raise ValueError("out-of-bounds integer")
    return value


def load_config(run_arg: Path, config_arg: Path) -> tuple[Path, Config]:
    run = run_arg.resolve(strict=True)
    file = config_arg.resolve(strict=True)
    if (not run.is_dir() or not file.is_file() or not file.is_relative_to(run)
            or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,79}", run.name)
            or file.stat().st_size > 8192):
        raise ValueError("invalid run directory or config")
    def unique_object(fields):
        result = dict(fields)
        if len(result) != len(fields):
            raise ValueError("duplicate config key")
        return result

    row = json.loads(file.read_text(encoding="utf-8-sig"), object_pairs_hook=unique_object)
    required = {"format", "runId", "syntheticOnly", "listenPort", "stubPorts"}
    optional = {"maxConnections", "idleSeconds", "runSeconds"}
    if (not isinstance(row, dict) or not required <= row.keys() <= required | optional
            or row["format"] != "qf-summit-windows-connect-v1" or row["runId"] != run.name
            or row["syntheticOnly"] is not True):
        raise ValueError("invalid synthetic config schema")
    ports = row["stubPorts"]
    if not isinstance(ports, dict) or set(ports) != AUTHORITIES:
        raise ValueError("config must fix exactly the three TLS authorities")
    listen = bounded_int(row["listenPort"], 49152, 65535)
    targets = {authority:bounded_int(port, 49152, 65535) for authority, port in ports.items()}
    if listen in targets.values():
        raise ValueError("a stub cannot point to the CONNECT listener")
    return run, Config(listen, targets, bounded_int(row.get("maxConnections", 32), 1, 96),
                       bounded_int(row.get("idleSeconds", 45), 5, 180),
                       bounded_int(row.get("runSeconds", 1800), 1, 7200))


def parse_connect(head: bytes) -> str:
    lines = head.split(b"\r\n")
    if not lines[0].startswith(b"CONNECT "):
        raise Rejected(405, "connect_required")
    match = REQUEST.fullmatch(lines[0])
    if not match:
        raise Rejected(400, "bad_request_line")
    authority = match[1].decode("ascii")
    if authority not in AUTHORITIES:
        raise Rejected(403, "authority_denied")
    expected = authority.encode("ascii")
    host_fields = []
    for line in lines[1:]:
        field, colon, value = line.partition(b":")
        if not colon or not FIELD.fullmatch(field) or not FIELD_VALUE.fullmatch(value):
            raise Rejected(400, "bad_header")
        key = field.lower()
        if key in FORBIDDEN_FIELDS:
            raise Rejected(400, "connect_body_or_credentials")
        if key == b"host":
            host_fields.append(value.strip(b" \t"))
    # JDK URLConnection omits the default port in Host even though CONNECT includes it.
    if len(host_fields) != 1 or host_fields[0] not in (expected, expected.split(b":", 1)[0]):
        raise Rejected(400, "host_mismatch")
    return authority


def read_connect(client: socket.socket, stop: Event) -> tuple[str, bytes]:
    end = time.monotonic()+4
    header = bytearray()
    client.settimeout(TICK)
    while not stop.is_set() and time.monotonic() < end:
        try:
            block = client.recv(4096)
        except socket.timeout:
            continue
        if not block:
            raise Rejected(400, "missing_header")
        header.extend(block)
        marker = header.find(b"\r\n\r\n")
        if marker >= 0:
            if marker > HEADER_LIMIT:
                raise Rejected(431, "header_limit")
            return parse_connect(bytes(header[:marker])), bytes(header[marker+4:])
        if len(header) > HEADER_LIMIT+3:
            raise Rejected(431, "header_limit")
    if stop.is_set():
        raise Rejected(503, "stopping")
    raise Rejected(408, "header_timeout")


def send_error(client: socket.socket, status: int) -> None:
    try:
        client.settimeout(TICK)
        client.sendall(
            f"HTTP/1.1 {status} {RESPONSES[status]}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encode("ascii")
        )
    except OSError:
        pass


def tunnel(client: socket.socket, stub: socket.socket, prefix: bytes, counts: ByteCounts,
           stop: Event, idle_seconds: int) -> str:
    links = {client:stub, stub:client}
    pending = {client:bytearray(), stub:bytearray(prefix)}
    readers = set(links)
    write_ended = set()
    last_io = time.monotonic()
    for endpoint in links:
        endpoint.setblocking(False)
    while not stop.is_set():
        for endpoint in links:
            if links[endpoint] not in readers and not pending[endpoint] and endpoint not in write_ended:
                try:
                    endpoint.shutdown(socket.SHUT_WR)
                except OSError:
                    pass
                write_ended.add(endpoint)
        if not readers and not any(pending.values()):
            return "closed"
        if time.monotonic()-last_io >= idle_seconds:
            return "idle_timeout"

        want_read = [endpoint for endpoint in readers if len(pending[links[endpoint]]) < BUFFER_LIMIT]
        want_write = [endpoint for endpoint in links if pending[endpoint]]
        readable, writable, errors = select.select(want_read, want_write, list(links), TICK)
        if errors:
            return "tunnel_io"
        for endpoint in writable:
            try:
                written = endpoint.send(pending[endpoint])
            except BlockingIOError:
                continue
            if not written:
                return "tunnel_io"
            del pending[endpoint][:written]
            if endpoint is stub:
                counts.to_stub += written
            else:
                counts.to_client += written
            last_io = time.monotonic()
        for endpoint in readable:
            destination = pending[links[endpoint]]
            try:
                block = endpoint.recv(BUFFER_LIMIT-len(destination))
            except BlockingIOError:
                continue
            if block:
                destination.extend(block)
                last_io = time.monotonic()
            else:
                readers.remove(endpoint)
    return "stopping"


def worker(client: socket.socket, n: int, config: Config, slots: BoundedSemaphore, stop: Event) -> None:
    authority = None
    counts = ByteCounts()
    result = "socket_io"
    try:
        with client:
            try:
                authority, prefix = read_connect(client, stop)
                if stop.is_set():
                    raise Rejected(503, "stopping")
                with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as stub:
                    stub.settimeout(2)
                    try:
                        # Only this literal can be used as an outbound address. No redirect or retry.
                        stub.connect((LOOPBACK, config.stub_ports[authority]))
                    except OSError:
                        raise Rejected(502, "stub_unavailable") from None
                    client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                    result = tunnel(client, stub, prefix, counts, stop, config.idle_seconds)
            except Rejected as denied:
                result = denied.result
                send_error(client, denied.code)
            except OSError:
                result = "socket_io"
    finally:
        slots.release()
        emit(event="connection", connection=n,
             host=authority.split(":", 1)[0] if authority else None,
             toStubBytes=counts.to_stub, toClientBytes=counts.to_client, result=result)


def serve(run: Path, config: Config) -> None:
    if sys.platform != "win32":
        raise ValueError("Windows runtime required")
    stop_path = run/"windows-connect.stop"
    if stop_path.exists():
        raise ValueError("stale stop file")
    stopped = Event()
    slots = BoundedSemaphore(config.max_connections)
    deadline = time.monotonic()+config.run_seconds
    number = 0
    with ThreadPoolExecutor(max_workers=config.max_connections) as workers:
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as listener:
                listener.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                listener.bind((LOOPBACK, config.listen_port))
                listener.listen(config.max_connections)
                listener.settimeout(TICK)
                emit(event="ready", bind=LOOPBACK, listenPort=config.listen_port, kernelEgressIsolation=False)
                while time.monotonic()<deadline and not stop_path.exists():
                    try:
                        client, address = listener.accept()
                    except socket.timeout:
                        continue
                    number += 1
                    if address[0] != LOOPBACK or not slots.acquire(blocking=False):
                        with client:
                            send_error(client, 503)
                        emit(event="connection", connection=number, host=None,
                             toStubBytes=0, toClientBytes=0, result="capacity_or_nonlocal")
                        continue
                    try:
                        workers.submit(worker, client, number, config, slots, stopped)
                    except BaseException:
                        slots.release()
                        client.close()
                        raise
        except KeyboardInterrupt:
            pass
        finally:
            stopped.set()
    emit(event="stopped", kernelEgressIsolation=False)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serve", action="store_true")
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--run-dir", type=Path)
    parser.add_argument("--config", type=Path)
    args = parser.parse_args()
    if not args.serve and not args.execute:
        emit(event="plan", authorities=sorted(AUTHORITIES), kernelEgressIsolation=False)
        return 0
    if not (args.serve and args.execute and args.run_dir and args.config):
        parser.error("serve requires --serve --execute --run-dir --config")
    try:
        run, config = load_config(args.run_dir,args.config)
        serve(run, config)
    except (OSError, ValueError) as error:
        emit(event="failed", result=type(error).__name__, kernelEgressIsolation=False)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())