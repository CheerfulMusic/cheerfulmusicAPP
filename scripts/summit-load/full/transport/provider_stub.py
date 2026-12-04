#!/usr/bin/env python3
"""Opt-in TLS supplier/media fixture. Default invocation is plan-only."""
from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import math
import os
from pathlib import Path
import re
import socket
import subprocess
import ssl
import stat
import sys
import threading
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit
import wave
import io

HOSTS = {"api.kie.ai", "api.acemusic.ai", "media.summit.invalid"}
MARKER = re.compile(r"SUMMITC-[0-9a-f]{32}(?![0-9a-f])")
TOKEN = re.compile(r"SYNTHETIC_ONLY_[A-Za-z0-9_-]{16,96}")
PROFILE_IDS = {"application-capacity-ceiling-v1", "supplier-feasibility-90s-v1"}

TASK_ID = re.compile(r"qfkie-[0-9]{12}|t_[0-9a-f]{32}")
FAULT_MODES = {"accept-then-single502", "accept-then-response-drop"}
KIE_OPERATIONS = {
    "ai-music-api/generate": "ordinary",
    "ai-music-api/upload-and-cover-audio": "reference",
    "ai-music-api/replace-section": "section",
}


@dataclass(frozen=True)
class CreateFault:
    provider: str
    account_alias: str
    correlation_id: str
    mode: str


def parse_fault_plan(document: object, run_id: str) -> tuple[CreateFault, ...]:
    if (not isinstance(document, dict)
            or set(document) != {"format", "runId", "rules"}
            or document["format"] != "qf-summit-provider-faults-v1"
            or document["runId"] != run_id or not isinstance(document["rules"], list)
            or len(document["rules"]) > 32):
        raise ValueError("invalid provider fault plan")
    seen = set()
    result = []
    aliases = {"kie": {"primary", "b", "c"}, "ace": {"ace"}}
    for entry in document["rules"]:
        if not isinstance(entry, dict) or set(entry) != {"provider", "accountAlias", "correlationId", "mode"}:
            raise ValueError("invalid provider fault rule")
        provider, alias = entry["provider"], entry["accountAlias"]
        marker, mode = entry["correlationId"], entry["mode"]
        if (not all(isinstance(value, str) for value in (provider, alias, marker, mode))
                or alias not in aliases.get(provider, ())
                or not MARKER.fullmatch(marker) or marker in seen or mode not in FAULT_MODES):
            raise ValueError("fault rule must name one synthetic order and one valid account")
        seen.add(marker)
        result.append(CreateFault(provider, alias, marker, mode))
    return tuple(result)


def scenario_profile(profile_id: str) -> dict:
    contract = json.loads(Path(__file__).with_name("contract.json").read_text(encoding="utf-8-sig"))
    profile = next((row for row in contract["providerSimulationProfiles"] if row["profileId"] == profile_id), None)
    if (profile is None or profile.get("zeroDelayAllowed") is not False
            or min(int(profile.get(key, 0)) for key in ("createDelayMs", "queryRoundTripDelayMs",
                       "completionAfterSubmitMs", "audioFetchDelayMs")) <= 0):
        raise ValueError("fixed nonzero synthetic provider delays are required")
    return profile


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def private_file(path: Path, private: bool = False) -> Path:
    if path.is_symlink() or not path.is_file():
        raise ValueError("required file must be regular and not a symlink")
    if private and stat.S_IMODE(path.stat().st_mode) & 0o077:
        raise ValueError("private file permissions are too broad")
    return path.resolve()


def private_directory(path: Path) -> Path:
    if path.is_symlink() or not path.is_dir():
        raise ValueError("event directory must be a real directory")
    if stat.S_IMODE(path.stat().st_mode) & 0o077:
        raise ValueError("event directory must be private (0700 or stricter)")
    return path.resolve()


def make_wav(frequency: int = 440) -> bytes:
    sample_rate = 8000
    sample_count = 8000
    output = io.BytesIO()
    with wave.open(output, "wb") as audio:
        audio.setnchannels(1)
        audio.setsampwidth(2)
        audio.setframerate(sample_rate)
        samples = bytearray()
        for index in range(sample_count):
            value = int(5000 * math.sin(2 * math.pi * frequency * index / sample_rate))
            samples.extend(value.to_bytes(2, "little", signed=True))
        audio.writeframes(bytes(samples))
    return output.getvalue()


class EventSink:
    def __init__(self, path: Path, directory_check=private_directory, new_file_check=None):
        parent = directory_check(path.parent)
        target = parent / path.name
        if target.exists() or target.is_symlink():
            raise ValueError("event file must be new; refusing overwrite")
        flags = os.O_CREAT | os.O_EXCL | os.O_WRONLY
        if hasattr(os, "O_NOFOLLOW"):
            flags |= os.O_NOFOLLOW
        descriptor = os.open(target, flags, 0o600)
        try:
            if new_file_check is not None:
                new_file_check(target)
            self.stream = os.fdopen(descriptor, "a", encoding="utf-8", buffering=1)
        except BaseException:
            os.close(descriptor)
            raise
        self.lock = threading.Lock()
        self.failed = threading.Event()
        self.path = target

    def write(self, row: dict) -> None:
        payload = json.dumps(row, sort_keys=True, separators=(",", ":"), ensure_ascii=True)
        with self.lock:
            if self.failed.is_set():
                raise OSError("provider event sink already failed")
            try:
                self.stream.write(payload + "\n")
                self.stream.flush()
                os.fsync(self.stream.fileno())
            except OSError:
                self.failed.set()
                raise

    def close(self) -> None:
        with self.lock:
            self.stream.close()


class FixtureState:
    def __init__(self, profile: dict, token_aliases: dict[str, str], ace_token: str, events: EventSink,
                 faults: tuple[CreateFault, ...] = ()):
        self.profile = profile
        self.faults = {fault.correlation_id: fault for fault in faults}
        self.token_aliases = token_aliases
        self.ace_token = ace_token
        self.events = events
        self.lock = threading.RLock()
        self.wallMonoDeltaNs = time.time_ns() - time.monotonic_ns()
        self.sequence = 0
        self.tasks: dict[str, dict] = {}
        self.tracks = {1: make_wav(), 2: make_wav(554)}
        self.track_digests = {number: hashlib.sha256(wav).hexdigest() for number, wav in self.tracks.items()}
        self.wav = self.tracks[1]
        self.wav_sha256 = self.track_digests[1]

    def create_task(self, provider: str, alias: str, scope: str, correlation: str | None,
                    idempotency_digest: str | None, operation: str) -> tuple[dict, str | None]:
        with self.lock:
            # Each wire submission creates a distinct job, including repeated ACE keys.
            self.sequence += 1
            number = self.sequence
            if provider == "kie":
                task_id = f"qfkie-{number:012d}"
            else:
                task_id = f"t_{number:032x}"
            self.tasks[task_id] = {"provider": provider, "alias": alias, "scope": scope,
                                   "correlationId": correlation, "createdMonoNs": time.monotonic_ns(),
                                   "idempotencyKeySha256": idempotency_digest,
                                   "operation": operation,
                                   "trackCount": 2 if provider == "kie" and operation != "section" else 1}
            fault = self.faults.get(correlation)
            mode = None
            if fault and (fault.provider, fault.account_alias) == (provider, alias):
                mode = fault.mode
                del self.faults[correlation]
            return {"taskId": task_id, **self.tasks[task_id]}, mode

    def get_task(self, task_id: str | None) -> dict | None:
        with self.lock:
            value = self.tasks.get(task_id)
            return dict(value) if value else None

    def record(self, provider: str, action: str, alias: str | None, scope: str | None,
               correlation: str | None, task_id: str | None, status: int | None, state: str | None,
               received_mono: int, started_mono: int, idempotency_digest: str | None = None,
               *, request_host: str | None = None, tls_sni: str | None = None,
               upstream_committed: bool = False, fault: str | None = None,
               operation: str | None = None, track_number: int | None = None) -> None:
        received_utc = datetime.fromtimestamp((received_mono + self.wallMonoDeltaNs) / 1_000_000_000,
                                              timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")
        row = {"format": "qf-summit-provider-event-v1", "receivedUtc": received_utc,
               "receivedMonoNs": received_mono, "completedMonoNs": time.monotonic_ns(),
               "handlerStartedMonoNs": started_mono, "provider": provider, "action": action,
               "accountAlias": alias, "scope": scope,
               "correlationId": correlation if correlation and MARKER.fullmatch(correlation) else None,
               "syntheticTaskId": task_id if task_id and TASK_ID.fullmatch(task_id) else None,
               "httpStatus": status, "responseState": state, "delayProfile": self.profile["profileId"],
               "requestHost": request_host if request_host in HOSTS else None,
               "tlsSni": tls_sni if tls_sni in HOSTS else None,
               "upstreamCommitted": upstream_committed}
        if fault:
            row["injectedFault"] = fault
        if operation:
            row["operation"] = operation
        if track_number is not None:
            row["trackNumber"] = track_number
            row["trackSha256"] = self.track_digests[track_number]
        if idempotency_digest:
            row["idempotencyKeySha256"] = idempotency_digest
        self.events.write(row)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "QFSyntheticFixture"
    sys_version = ""

    def log_message(self, fmt: str, *args) -> None:
        # Never print request targets, headers, request bodies, or provider credentials.
        return

    @property
    def state(self) -> FixtureState:
        return self.server.fixture_state  # type: ignore[attr-defined]

    def _host(self) -> str:
        return self.headers.get("Host", "").lower().removesuffix(":443")

    def _record(self, *args, **kwargs) -> None:
        self.state.record(*args, request_host=self._host(),
                          tls_sni=getattr(self.connection, "fixture_sni", None), **kwargs)

    def _provider_for_host(self) -> str:
        return {"api.kie.ai": "kie", "api.acemusic.ai": "ace",
                "media.summit.invalid": "media"}.get(self._host(), "unknown")

    def _auth(self, provider: str) -> tuple[str | None, str | None]:
        value = self.headers.get("Authorization", "")
        if not value.startswith("Bearer "):
            return None, None
        supplied = value[7:]
        if not TOKEN.fullmatch(supplied):
            return None, None
        if provider == "kie":
            for alias, expected in self.state.token_aliases.items():
                if hmac.compare_digest(supplied, expected):
                    scopes = {"primary": "primary", "b": "music-b", "c": "music-c"}
                    return alias, scopes[alias]
        if provider == "ace" and hmac.compare_digest(supplied, self.state.ace_token):
            return "ace", "ace"
        return None, None

    def _body(self) -> tuple[dict | None, str | None]:
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if length < 2 or length > 1_000_000:
                return None, None
            raw = self.rfile.read(length)
            parsed = json.loads(raw)
            if not isinstance(parsed, dict):
                return None, None
            marker = None
            stack = [parsed]
            while stack:
                item = stack.pop()
                if isinstance(item, dict):
                    stack.extend(item.values())
                elif isinstance(item, list):
                    stack.extend(item)
                elif isinstance(item, str):
                    for match in MARKER.finditer(item):
                        if marker and marker != match.group(0):
                            return None, None
                        marker = match.group(0)
            return parsed, marker
        except (ValueError, UnicodeDecodeError, json.JSONDecodeError):
            return None, None

    def _send(self, status: int, payload: bytes = b"", content_type: str = "application/json",
              extra: dict[str, str] | None = None, head_only: bool = False) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        if status != 204:
            self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        for key, value in (extra or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if not head_only and payload:
            self.wfile.write(payload)
        self.close_connection = True

    def _json(self, status: int, value: dict, extra: dict[str, str] | None = None) -> None:
        self._send(status, json.dumps(value, separators=(",", ":")).encode("utf-8"), extra=extra)

    def _delay(self, key: str) -> int:
        milliseconds = int(self.state.profile[key])
        time.sleep(milliseconds / 1000)
        return milliseconds

    def do_POST(self) -> None:
        received = time.monotonic_ns()
        started = time.monotonic_ns()
        provider = self._provider_for_host()
        alias, scope = self._auth(provider)
        parsed, correlation = self._body()
        if alias is None or parsed is None:
            self._record(provider, "create", alias, scope, correlation, None, 401 if alias is None else 400,
                              None, received, started)
            self._json(401 if alias is None else 400, {"error": "fixture_request_rejected"})
            return
        if provider == "kie" and self.path == "/api/v1/jobs/createTask":
            model = parsed.get("model")
            operation = KIE_OPERATIONS.get(model) if isinstance(model, str) else None
            if operation is not None and isinstance(parsed.get("input"), dict):
                self._accepted_create(provider, alias, scope, correlation, operation, None, received, started)
                return
        elif provider == "ace" and self.path == "/v1/tasks":
            if parsed.get("capability") == "song_generate" and isinstance(parsed.get("params"), dict):
                idem = self.headers.get("Idempotency-Key", "")
                digest = hashlib.sha256(idem.encode("utf-8")).hexdigest() if idem else None
                self._accepted_create(provider, alias, scope, correlation, "ordinary", digest, received, started)
                return
        else:
            self._record(provider, "unknown", alias, scope, correlation, None, 404, None, received, started)
            self._json(404, {"error": "fixture_route_not_found"})
            return
        self._record(provider, "create", alias, scope, correlation, None, 400, "invalid_fixture_request",
                     received, started)
        self._json(400, {"error": "fixture_request_rejected"})

    def _accepted_create(self, provider, alias, scope, correlation, operation, key_digest, received, started):
        task, fault = self.state.create_task(provider, alias, scope or "", correlation, key_digest, operation)
        self._delay("createDelayMs")
        status = 200 if provider == "kie" else 202
        if fault == "accept-then-single502":
            status = 502
        elif fault == "accept-then-response-drop":
            status = None

        # The durable fixture ledger must succeed before any response or deliberate drop.
        self._record(provider, "create", alias, scope, correlation, task["taskId"], status,
                     "accepted", received, started, key_digest, upstream_committed=True,
                     fault=fault, operation=operation)
        if fault == "accept-then-single502":
            self._json(502, {"error": "fixture_receipt_unavailable"})
        elif fault == "accept-then-response-drop":
            self.close_connection = True
            try:
                self.connection.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        elif provider == "kie":
            self._json(200, {"code": 200, "msg": "success", "data": {"taskId": task["taskId"]}})
        else:
            self._json(202, {"task_id": task["taskId"]})

    def do_GET(self) -> None:
        received = time.monotonic_ns()
        started = time.monotonic_ns()
        provider = self._provider_for_host()
        path = urlsplit(self.path)
        alias, scope = self._auth(provider)

        if self._serve_track(provider, path.path, received, started):
            return
        if alias is None:
            self._record(provider, "query", None, None, None, None, 401, None, received, started)
            self._json(401, {"error": "fixture_auth_rejected"})
            return
        if provider == "kie" and path.path == "/api/v1/jobs/recordInfo":
            task_id = parse_qs(path.query).get("taskId", [""])[0]
            task = self.state.get_task(task_id)
            if not task or task["provider"] != "kie" or task["alias"] != alias:
                self._record(provider, "query", alias, scope, None, task_id or None, 404, None,
                                  received, started)
                self._json(404, {"code": 404, "msg": "task_not_found"})
                return
            self._delay("queryRoundTripDelayMs")
            elapsed_ms = (time.monotonic_ns() - task["createdMonoNs"]) / 1_000_000
            complete = elapsed_ms >= int(self.state.profile["completionAfterSubmitMs"])
            response_state = "success" if complete else "generating"
            self._record(provider, "query", alias, scope, task["correlationId"], task_id,
                              200, response_state, received, started)
            if complete:
                tracks = [{"id": f"{task_id}-track-{number}", "duration": 1.0,
                           "audioUrl": f"https://media.summit.invalid/audio/{task_id}/{number}.wav"}
                          for number in range(1, task["trackCount"] + 1)]
                result = {"resultObject": {"lyricsData": tracks}}
            else:
                result = {}
            self._json(200, {"code": 200, "msg": "success", "data": {"taskId": task_id,
                             "state": response_state, "resultJson": result}})
            return
        if provider == "ace" and re.fullmatch(r"/v1/tasks/t_[0-9a-f]{32}", path.path):
            task_id = path.path.rsplit("/", 1)[-1]
            task = self.state.get_task(task_id)
            if not task or task["provider"] != "ace" or task["alias"] != alias:
                self._record(provider, "query", alias, scope, None, task_id, 404, None,
                                  received, started)
                self._json(404, {"error": "task_not_found"})
                return
            self._delay("queryRoundTripDelayMs")
            elapsed_ms = (time.monotonic_ns() - task["createdMonoNs"]) / 1_000_000
            complete = elapsed_ms >= int(self.state.profile["completionAfterSubmitMs"])
            response_state = "succeeded" if complete else "running"
            self._record(provider, "query", alias, scope, task["correlationId"], task_id,
                              200, response_state, received, started)
            result = {"songs": [{"audio_url": f"https://api.acemusic.ai/v1/dl/{task_id}-track-1",
                                  "duration_sec": 1.0}]} if complete else {"songs": []}
            self._json(200, {"task_id": task_id, "status": response_state, "result": result})
            return
        self._record(provider, "unknown", alias, scope, None, None, 404, None, received, started)
        self._json(404, {"error": "fixture_route_not_found"})

    def do_HEAD(self) -> None:
        received = time.monotonic_ns()
        provider = self._provider_for_host()
        if not self._serve_track(provider, urlsplit(self.path).path, received, received, head_only=True):
            self._record(provider, "unknown", None, None, None, None, 404, None, received, received)
            self._send(404, head_only=True)

    def _serve_track(self, provider, path, received, started, *, head_only=False) -> bool:
        if provider == "media" and path.startswith("/audio/"):
            match = re.fullmatch(r"/audio/(qfkie-[0-9]{12})/([12])\.wav", path)
            route = "kie"
        elif provider == "ace" and path.startswith("/v1/dl/"):
            match = re.fullmatch(r"/v1/dl/(t_[0-9a-f]{32})-track-(1)", path)
            route = "ace"
        else:
            return False
        task_id, number = (match[1], int(match[2])) if match else (None, 0)
        task = self.state.get_task(task_id)
        action = "audio_head" if head_only else "audio"
        if not task or task["provider"] != route or number > task["trackCount"]:
            self._record(provider, action, None, None, None, task_id, 404, None, received, started)
            self._send(404, head_only=head_only)
        elif head_only:
            self._record(provider, action, task["alias"], task["scope"], task["correlationId"], task_id,
                         200, None, received, started, track_number=number)
            self._send(200, self.state.tracks[number], "audio/wav", {"Accept-Ranges": "bytes"}, head_only=True)
        else:
            self._audio_response(provider, task["alias"], task["scope"], task_id, task["correlationId"],
                                 received, started, number)
        return True

    def _audio_response(self, provider, alias, scope, task_id, correlation, received, started, track_number):
        self._delay("audioFetchDelayMs")
        data = self.state.tracks[track_number]
        value = self.headers.get("Range", "")
        status = 200
        headers = {"Accept-Ranges": "bytes", "ETag": '"' + self.state.track_digests[track_number] + '"'}
        body = data
        if value:
            bounds = self._range_bounds(value, len(data))
            if bounds is None:
                self._record(provider, "audio", alias, scope, correlation, task_id, 416, None, received, started)
                self._send(416, extra={"Content-Range": f"bytes */{len(data)}"})
                return
            left, right = bounds
            body = data[left:right + 1]
            status = 206
            headers["Content-Range"] = f"bytes {left}-{right}/{len(data)}"
        self._record(provider, "audio", alias, scope, correlation, task_id, status, None, received, started,
                     track_number=track_number)
        self._send(status, body, "audio/wav", headers)


    @staticmethod
    def _range_bounds(value: str, size: int) -> tuple[int, int] | None:
        match = re.fullmatch(r"bytes=([0-9]{0,18})-([0-9]{0,18})", value.strip())
        if match is None:
            return None
        first, last = match.groups()
        if first:
            start = int(first)
            end = min(int(last), size - 1) if last else size - 1
            return (start, end) if start <= end else None
        suffix = int(last) if last else 0
        return (max(0, size - suffix), size - 1) if suffix else None


def load_tokens() -> tuple[dict[str, str], str]:
    values = {"primary": os.environ.get("QF_TEST_KIE_PRIMARY_TOKEN", ""),
              "b": os.environ.get("QF_TEST_KIE_MUSIC_B_TOKEN", ""),
              "c": os.environ.get("QF_TEST_KIE_MUSIC_C_TOKEN", ""),
              "ace": os.environ.get("QF_TEST_ACE_TOKEN", "")}
    if any(not TOKEN.fullmatch(value) for value in values.values()):
        raise ValueError("all test provider credentials must be synthetic-only environment values")
    if len(set(values.values())) != len(values):
        raise ValueError("synthetic fixture tokens must be distinct")
    return {key: values[key] for key in ("primary", "b", "c")}, values["ace"]


def check_certificate(cert_path: Path, key_path: Path) -> tuple[Path, Path, str]:
    cert = private_file(cert_path)
    key = private_file(key_path, private=True)
    decoded = ssl._ssl._test_decode_cert(str(cert))
    sans = {name.lower() for kind, name in decoded.get("subjectAltName", []) if kind == "DNS"}
    if sans != HOSTS:
        raise ValueError("fixture TLS certificate must exactly cover the three approved DNS names")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(str(cert), str(key))
    return cert, key, hashlib.sha256(cert.read_bytes()).hexdigest()


def parser_for_cli() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serve", action="store_true", help="explicitly start the isolated TLS fixture")
    parser.add_argument("--hosts-file", type=Path)
    parser.add_argument("--events-out", type=Path)
    parser.add_argument("--tls-cert", type=Path)
    parser.add_argument("--tls-key", type=Path)
    parser.add_argument("--artifact", type=Path)
    parser.add_argument("--commit")
    parser.add_argument("--jar-sha256")
    parser.add_argument("--repo", type=Path)
    parser.add_argument("--v76-receipt", type=Path)
    parser.add_argument("--v76-sha256")
    parser.add_argument("--namespace-receipt", type=Path)
    parser.add_argument("--namespace-sha256")
    parser.add_argument("--authorization", type=Path)
    parser.add_argument("--profile-id", choices=sorted(PROFILE_IDS))
    return parser


def main() -> int:
    parser = parser_for_cli()
    args = parser.parse_args()
    if not args.serve:
        contract = json.loads(Path(__file__).with_name("contract.json").read_text(encoding="utf-8-sig"))
        print(json.dumps({"mode": "PLAN_ONLY", "profiles": contract.get("providerSimulationProfiles", []),
                          "wouldNotDo": ["bind a socket", "read request credentials", "write event logs",
                                         "call external suppliers", "change DNS or firewall"]}, indent=2))
        return 0
    required = ("hosts_file", "events_out", "tls_cert", "tls_key", "artifact", "commit", "jar_sha256",
                "repo", "v76_receipt", "v76_sha256", "namespace_receipt", "namespace_sha256", "authorization",
                "profile_id")
    missing = [name for name in required if getattr(args, name) is None]
    if missing:
        parser.error("--serve requires all artifact, V76, namespace, resource authorization, TLS and log inputs")
    try:
        import network_fence
        import preflight

        gate = argparse.Namespace(**vars(args), check=True)
        preflight.check(gate)
        network_fence.verify(args.hosts_file)
        cert, key, cert_sha = check_certificate(args.tls_cert, args.tls_key)
        tokens, ace_token = load_tokens()
        profile = scenario_profile(args.profile_id)
        sink = EventSink(args.events_out)
        state = FixtureState(profile, tokens, ace_token, sink)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(str(cert), str(key))
        server = ThreadingHTTPServer(("203.0.113.1", 443), Handler)
        server.daemon_threads = True
        server.fixture_state = state  # type: ignore[attr-defined]
        server.socket = context.wrap_socket(server.socket, server_side=True)
        print(json.dumps({"mode": "SERVING_SYNTHETIC_FIXTURE", "bind": "203.0.113.1:443",
                          "networkNamespaceInode": os.stat("/proc/self/ns/net").st_ino,
                          "certificateSha256": cert_sha, "providerAliases": ["primary", "b", "c", "ace"],
                          "delayProfile": profile["profileId"], "fixedDelayMs": {
                              "create": profile["createDelayMs"], "queryRtt": profile["queryRoundTripDelayMs"],
                              "completionAfterSubmit": profile["completionAfterSubmitMs"],
                              "audioFetch": profile["audioFetchDelayMs"]},
                          "wavBytes": len(state.wav), "wavSha256": state.wav_sha256,
                          "eventPath": str(sink.path)}, sort_keys=True), flush=True)
        try:
            server.serve_forever(poll_interval=0.2)
        except KeyboardInterrupt:
            pass
        finally:
            server.shutdown()
            server.server_close()
            sink.close()
        return 0
    except (OSError, ValueError, RuntimeError, ssl.SSLError, json.JSONDecodeError,
            subprocess.SubprocessError) as exc:
        print(json.dumps({"mode": "NOT_STARTED", "reason": type(exc).__name__}), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
