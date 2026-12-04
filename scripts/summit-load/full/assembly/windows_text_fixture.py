#!/usr/bin/env python3
"""Synthetic Responses TLS (55200) and its one-authority CONNECT entry (55201)."""
from __future__ import annotations

import argparse
from collections import Counter
import hmac
from http.server import BaseHTTPRequestHandler
import json
import os
import re
import socket
from socketserver import BaseRequestHandler
import sys
import threading
import time
import uuid

if __name__ == "__main__":
    sys.dont_write_bytecode = True

from fixture_runtime import (
    LOOPBACK, common_arguments, emit, explicit_windows_run, fixture_tls,
    load_transport, private_inputs, serve_pair,
)

TEXT_HOST = "api.openai.com"
AUTHORITY = TEXT_HOST + ":443"
TLS_PORT = int(os.environ.get("QF_TEST_TEXT_TLS_PORT", "55200"))
CONNECT_PORT = int(os.environ.get("QF_TEST_TEXT_CONNECT_PORT", "55201"))
MARKER = re.compile(r"SUMMITC-[0-9a-f]{32}(?![0-9a-f])")
HEADER_NAME = re.compile(rb"[A-Za-z0-9!#$%&'*+.^_|~-]+")
HEADER_VALUE = re.compile(rb"[\x09\x20-\x7e]*")
TOKEN = re.compile(r"SYNTHETIC_ONLY_[A-Za-z0-9_-]{16,96}")
DENIED_CONNECT = {b"authorization", b"proxy-authorization", b"content-length", b"transfer-encoding",
                  b"trailer", b"upgrade"}
DELAY_MS = {"DRAFT": 140, "REVIEW": 180}
LYRICS = (
    "[Verse 1]\nQuiet drums along the lane\nDraw a silver line through rain\n"
    "Footsteps wake the sleeping street\nEvery window takes the beat\n"
    "[Chorus]\nRaise the sound and let it glide\nCarry morning side by side\n"
    "When the last light leaves the sky\nKeep the rhythm passing by\n"
    "[Verse 2]\nPaper lanterns turn in place\nEvening moves at measured pace\n"
    "[Chorus]\nRaise the sound and let it glide\nCarry morning side by side"
)
DRAFT = {
    "title": "Summit Fixture Song", "lyrics": LYRICS,
    "plan": {"requirements": "", "suggestedArrangement": "Piano and acoustic guitar",
             "negativeTags": "", "summaryZh": "", "summaryEn": "Synthetic acoustic pop",
             "vocalGender": "AUTO"},
}


class Denied(ValueError):
    def __init__(self, status, code):
        super().__init__(code)
        self.status, self.code = status, code


def parse_connect(head: bytes) -> None:
    first, *headers = head.split(b"\r\n")
    if not first.startswith(b"CONNECT "):
        raise Denied(405, "connect_required")
    if first not in (b"CONNECT api.openai.com:443 HTTP/1.0", b"CONNECT api.openai.com:443 HTTP/1.1"):
        raise Denied(403, "authority_denied")
    host_values = []
    for line in headers:
        name, colon, value = line.partition(b":")
        if not colon or not HEADER_NAME.fullmatch(name) or not HEADER_VALUE.fullmatch(value):
            raise Denied(400, "bad_header")
        name = name.lower()
        if name in DENIED_CONNECT:
            raise Denied(400, "connect_body_or_credentials")
        if name == b"host":
            host_values.append(value.strip(b" \t"))
    if len(host_values) != 1 or host_values[0] not in (b"api.openai.com", b"api.openai.com:443"):
        raise Denied(400, "target_host_mismatch")


def read_connect(client, stopping):
    deadline = time.monotonic() + 4
    buffer = bytearray()
    client.settimeout(.25)
    while not stopping.is_set() and time.monotonic() < deadline:
        try:
            packet = client.recv(4096)
        except socket.timeout:
            continue
        if not packet:
            raise Denied(400, "missing_header")
        buffer.extend(packet)
        end = buffer.find(b"\r\n\r\n")
        if end >= 0:
            if end > 8192:
                raise Denied(431, "header_limit")
            parse_connect(bytes(buffer[:end]))
            return bytes(buffer[end + 4:])
        if len(buffer) > 8195:
            raise Denied(431, "header_limit")
    raise Denied(503 if stopping.is_set() else 408, "stopping" if stopping.is_set() else "header_timeout")


class TextController:
    def __init__(self, transport, token, model):
        self.transport = transport
        self.token = token
        self.model = model
        self.counts = Counter()
        self.lock = threading.Lock()

    def record(self, action, **fields):
        row = {"format": "qf-summit-text-fixture-event-v1", "action": action,
               "host": TEXT_HOST, "monotonicNs": time.monotonic_ns(), **fields}
        self.events.write(row)
        with self.lock:
            self.counts[(fields.get("stage") or action) + ":" + str(fields.get("httpStatus"))] += 1


class TextConnect(BaseRequestHandler):
    def handle(self):
        state = self.server.state
        support = state.transport
        counts = support.ByteCounts()
        status, reason = None, "socket_error"
        try:
            prefix = read_connect(self.request, self.server.stop)
            if self.server.stop.is_set():
                raise Denied(503, "stopping")
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as downstream:
                downstream.settimeout(2)
                try:
                    downstream.connect((LOOPBACK, TLS_PORT))
                except OSError:
                    raise Denied(502, "fixture_unavailable") from None
                self.request.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                status = 200
                reason = support.tunnel(self.request, downstream, prefix, counts, self.server.stop, 30)
        except Denied as denied:
            status, reason = denied.status, denied.code
            support.send_error(self.request, status)
        except OSError:
            pass
        finally:
            state.record("connect", httpStatus=status, reason=reason,
                         toFixtureBytes=counts.to_stub, toClientBytes=counts.to_client)


def request_stage(payload, model):
    if (not isinstance(payload, dict) or payload.get("model") != model
            or payload.get("stream") is not False or payload.get("store") is not False):
        raise Denied(400, "fixture_responses_contract")
    text = payload.get("text")
    fmt = text.get("format") if isinstance(text, dict) else None
    messages = payload.get("input")
    if not isinstance(fmt, dict) or not isinstance(messages, list) or len(messages) != 1:
        raise Denied(400, "fixture_responses_shape")
    message = messages[0]
    if not isinstance(message, dict) or message.get("role") != "user" or not isinstance(message.get("content"), str):
        raise Denied(400, "fixture_text_only")
    content = message["content"]
    try:
        material = json.loads(content)
    except ValueError:
        raise Denied(400, "fixture_material_json") from None
    if not isinstance(material, dict):
        raise Denied(400, "fixture_material_object")
    if fmt.get("type") == "json_schema" and fmt.get("name") == "song_lyrics" and fmt.get("strict") is True:
        stage = "DRAFT"
    elif fmt.get("type") == "text" and {"originalMaterial", "candidate"} <= material.keys():
        stage = "REVIEW"
    else:
        raise Denied(400, "unsupported_fixture_responses_stage")
    markers = set(MARKER.findall(content))
    if len(markers) != 1:
        raise Denied(400, "exactly_one_synthetic_correlation_required")
    return stage, next(iter(markers))


def completed_response(stage, receipt, marker):
    verse, first_line, remaining = LYRICS.split("\n", 2)
    lyrics = f"{verse}\n{first_line} {marker}\n{remaining}"
    result = json.dumps({**DRAFT, "lyrics": lyrics}, ensure_ascii=True) if stage == "DRAFT" else lyrics
    return {"id": receipt, "status": "completed",
            "usage": {"input_tokens": 250, "output_tokens": 180, "total_tokens": 430},
            "output": [{"type": "message", "role": "assistant", "status": "completed",
                        "content": [{"type": "output_text", "text": result}]}]}


class TextResponses(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    def reply(self, status, payload, receipt=None):
        data = json.dumps(payload, separators=(",", ":")).encode("ascii")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        if receipt:
            self.send_header("x-request-id", receipt)
        self.end_headers()
        self.close_connection = True
        self.wfile.write(data)

    def handle_expect_100(self):
        self.reply(417, {"error": "fixture_expect_not_supported"})
        return False

    def do_POST(self):
        state = self.server.state
        stage = marker = None
        try:
            hosts = self.headers.get_all("Host", [])
            if hosts not in ([TEXT_HOST], [AUTHORITY]) or getattr(self.connection, "fixture_sni", "") != TEXT_HOST:
                raise Denied(421, "fixture_host_sni_mismatch")
            if self.path != "/v1/responses":
                raise Denied(404, "fixture_route_not_found")
            supplied = self.headers.get_all("Authorization", [])
            if len(supplied) != 1 or not hmac.compare_digest(supplied[0].encode("latin-1"), ("Bearer " + state.token).encode("ascii")):
                raise Denied(401, "fixture_auth_denied")
            lengths = self.headers.get_all("Content-Length", [])
            if (self.headers.get_all("Transfer-Encoding", []) or len(lengths) != 1
                    or not re.fullmatch(r"[0-9]{1,6}", lengths[0]) or not 2 <= int(lengths[0]) <= 262144):
                raise Denied(400, "fixture_body_bound")
            length = int(lengths[0])
            raw = self.rfile.read(length)
            if len(raw) != length:
                raise Denied(400, "fixture_body_incomplete")
            stage, marker = request_stage(json.loads(raw), state.model)
        except (Denied, ValueError) as failure:
            code, reason = (failure.status, failure.code) if isinstance(failure, Denied) else (400, "fixture_json_invalid")
            state.record("responses_rejected", httpStatus=code, reason=reason)
            self.reply(code, {"error": reason})
            return
        time.sleep(DELAY_MS[stage] / 1000)
        receipt = "synthtext-" + uuid.uuid4().hex
        state.record("responses_wire", stage=stage, correlationId=marker, receiptId=receipt,
                     httpStatus=200, sni=TEXT_HOST, delayMs=DELAY_MS[stage])
        self.reply(200, completed_response(stage, receipt, marker), receipt)

    def do_GET(self):
        self.reply(405, {"error": "fixture_post_required"})


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    args = common_arguments(parser)
    try:
        if not explicit_windows_run(args):
            emit("PLAN_ONLY", proxy=f"{LOOPBACK}:{CONNECT_PORT}", tls=f"{LOOPBACK}:{TLS_PORT}",
                 upstreamAuthority=AUTHORITY, delayMs=DELAY_MS, syntheticOnly=True)
            return 0
        support, acl, transport = load_transport(args.transport_dir)
        run, certs, events = private_inputs(args, acl, "text-fixture-events.jsonl")
        token = os.environ.get("QF_TEST_TEXT_TOKEN", "")
        model = os.environ.get("QF_TEST_TEXT_MODEL", "")
        if not TOKEN.fullmatch(token) or not re.fullmatch(r"[A-Za-z0-9_./:-]{1,100}", model):
            raise ValueError("synthetic_text_token_and_model_required")
        tls, leaf_sha = fixture_tls(*certs, host=TEXT_HOST, sni_required=True)
        state = TextController(transport, token, model)
        return serve_pair(support, acl, run, events, ((TLS_PORT, TextResponses, tls), (CONNECT_PORT, TextConnect, None)),
                          state, "text-fixture.stop", args.max_connections, args.run_seconds,
                          leafDerSha256=leaf_sha, delayMs=DELAY_MS, syntheticOnly=True)
    except Exception as failure:
        emit("REFUSED_OR_FAILED", failureType=type(failure).__name__)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
