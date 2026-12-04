#!/usr/bin/env python3
"""Private loopback OSS V1 subset (55300) and signed HTTPS CDN fixture (55301)."""
from __future__ import annotations

import argparse
import base64
from collections import Counter
from dataclasses import dataclass
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler
import os
import re
import sys
import threading
import time
from urllib.parse import urlsplit
import uuid

if __name__ == "__main__":
    sys.dont_write_bytecode = True

from fixture_runtime import (
    LOOPBACK, common_arguments, emit, explicit_windows_run, fixture_tls,
    load_transport, private_inputs, serve_pair,
)

OSS_PORT = int(os.environ.get("QF_TEST_OSS_PORT", "55300"))
CDN_PORT = int(os.environ.get("QF_TEST_CDN_PORT", "55301"))
MAX_BYTES = 1024 * 1024
PREFIX = "/qingfeng/audio/"
OBJECT = re.compile(PREFIX + r"([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\.(?:wav|mp3))")
TOKEN = re.compile(r"SYNTHETIC_ONLY_[A-Za-z0-9_-]{16,96}")
BUCKET = re.compile(r"[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
SIGNED_QUERY = re.compile(r"auth_key=([0-9]{1,12})-([0-9a-f]{32})-0-([0-9a-f]{32})")
OSS_CONFIG_SUFFIXES = ("bucket", "endpoint", "region", "access-key-id", "access-key-secret")


def sanitized_environment():
    for suffix in OSS_CONFIG_SUFFIXES:
        alias = suffix.replace("-", "_").upper()
        for name in (f"OSS_{alias}", f"QINGFENG_OSS_{alias}"):
            if os.environ.get(name, "").strip():
                raise ValueError("inherited_OSS_configuration")
    for name in ("ALIBABA_CLOUD_ACCESS_KEY_ID", "ALIBABA_CLOUD_ACCESS_KEY_SECRET", "ALIBABA_CLOUD_SECURITY_TOKEN",
                 "ALICLOUD_ACCESS_KEY", "ALICLOUD_SECRET_KEY"):
        if os.environ.get(name, "").strip():
            raise ValueError("inherited_cloud_credentials")


def canonical_oss(method, headers, bucket, path, query):
    values = {}
    for name, value in headers.items():
        name = name.lower()
        if name in values and (name.startswith("x-oss-") or name in ("date", "content-type", "content-md5", "authorization")):
            raise ValueError("duplicate_signature_header")
        values[name] = value.strip()
    vendor = "".join(f"{name}:{values[name]}\n" for name in sorted(values) if name.startswith("x-oss-"))
    resource = "/" + bucket + path + ("?" + query if query else "")
    canonical = "\n".join((method, values.get("content-md5", ""), values.get("content-type", ""),
                            values.get("date", ""))) + "\n" + vendor + resource
    return values, canonical.encode("utf-8")


def valid_oss(method, headers, bucket, path, query, access_id, secret):
    if query and (query != "objectMeta" or method not in ("GET", "HEAD")):
        return False
    try:
        values, canonical = canonical_oss(method, headers, bucket, path, query)
    except ValueError:
        return False
    signature = base64.b64encode(hmac.digest(secret.encode("ascii"), canonical, "sha1"))
    expected = ("OSS " + access_id + ":").encode("ascii") + signature
    return hmac.compare_digest(values.get("authorization", "").encode("latin-1"), expected)


def valid_cdn(path, query, signing_key, *, now):
    match = SIGNED_QUERY.fullmatch(query)
    if not match or not -5 <= now - int(match[1]) <= 600:
        return False
    stamp, nonce, candidate = match.groups()
    digest = hashlib.md5(f"{path}-{stamp}-{nonce}-0-{signing_key}".encode("ascii")).hexdigest()
    return hmac.compare_digest(digest, candidate)


def range_bounds(header, size):
    match = re.fullmatch(r"bytes=([0-9]{0,18})-([0-9]{0,18})", header)
    if not match:
        return None
    first, last = match.groups()
    if first:
        start, end = int(first), min(size - 1, int(last)) if last else size - 1
        return (start, end) if start <= end else None
    suffix = int(last) if last else 0
    return (max(0, size - suffix), size - 1) if suffix else None


@dataclass(frozen=True)
class ObjectMetadata:
    size: int
    content_type: str
    sha: str
    etag: str
    crc: str

    def headers(self):
        return {"Content-Type": self.content_type, "ETag": '"' + self.etag + '"',
                "x-oss-hash-crc64ecma": self.crc, "x-oss-meta-qf-sha256": self.sha,
                "Accept-Ranges": "bytes"}


class MediaController:
    def __init__(self, store, bucket, access_id, secret, signing_key, origins, crc):
        self.store = store
        self.bucket = bucket
        self.access_id = access_id
        self.secret = secret
        self.signing_key = signing_key
        self.origins = origins
        self.crc = crc
        self.lock = threading.Lock()
        self.count_lock = threading.Lock()
        self.objects = {}
        self.counts = Counter()

    def put(self, name, raw, claimed_sha):
        file = self.store / name
        digest = hashlib.sha256(raw).hexdigest()
        if not hmac.compare_digest(claimed_sha, digest):
            return None
        media_type = "audio/wav" if name.endswith(".wav") else "audio/mpeg"
        meta = ObjectMetadata(len(raw), media_type, digest, hashlib.md5(raw).hexdigest(), str(self.crc(raw)))
        with self.lock:
            scratch = self.store / ("pending-" + uuid.uuid4().hex)
            try:
                with scratch.open("xb") as out:
                    out.write(raw)
                    out.flush()
                    os.fsync(out.fileno())
                os.replace(scratch, file)
                self.objects[name] = meta
            finally:
                scratch.unlink(missing_ok=True)
        return meta

    def lookup(self, name, body_needed):
        with self.lock:
            meta = self.objects.get(name)
            if meta is None:
                return None, b""
            data = (self.store / name).read_bytes() if body_needed else b""
            if body_needed and (len(data) != meta.size or hashlib.sha256(data).hexdigest() != meta.sha):
                raise OSError("private_object_readback_mismatch")
            return meta, data

    def delete(self, name):
        with self.lock:
            if name in self.objects:
                (self.store / name).unlink()
                del self.objects[name]

    def record(self, role, method, status, name, metadata, bytes_served):
        self.events.write({"format": "qf-summit-media-fixture-event-v1", "role": role, "method": method,
                           "status": status, "monotonicNs": time.monotonic_ns(), "object": name,
                           "sha256": metadata.sha if metadata else None,
                           "bytesServed": bytes_served})
        with self.count_lock:
            self.counts[f"{role}:{method}:{status}"] += 1


class MediaHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    port = OSS_PORT
    role = "oss"

    def log_message(self, *_):
        pass

    def reply(self, status, data=b"", *, name=None, meta=None, length=None, headers=None):
        state = self.server.state
        is_head = self.command == "HEAD"
        state.record(self.role, self.command, status, name, meta, 0 if is_head else len(data))
        self.send_response(status)
        if status != 204:
            self.send_header("Content-Length", str(len(data) if length is None else length))
        self.send_header("Connection", "close")
        self.send_header("Cache-Control", "no-store")
        origin = self.headers.get("Origin")
        if self.role == "cdn" and origin in state.origins:
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Vary", "Origin")
            self.send_header("Access-Control-Expose-Headers", "Content-Range,Content-Length,Content-Type,ETag")
            if self.command == "OPTIONS":
                self.send_header("Access-Control-Allow-Methods", "GET, HEAD")
                self.send_header("Access-Control-Allow-Headers", "Range")
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.close_connection = True
        if not is_head and data:
            self.wfile.write(data)

    def handle_expect_100(self):
        self.reply(417)
        return False

    def handle_media(self):
        state = self.server.state
        if self.headers.get_all("Host", []) != [f"{LOOPBACK}:{self.port}"]:
            return self.reply(421)
        uri = urlsplit(self.path)
        if uri.scheme or uri.netloc or uri.fragment:
            return self.reply(400)
        path = uri.path
        if self.role == "oss":
            prefix = "/" + state.bucket
            if path.startswith(prefix + "/"):
                path = path[len(prefix):]
        match = OBJECT.fullmatch(path)
        if not match:
            return self.reply(404)
        name = match[1]
        if self.role == "cdn":
            if self.command not in ("GET", "HEAD", "OPTIONS") or not valid_cdn(path, uri.query, state.signing_key, now=time.time()):
                return self.reply(403, name=name)
            if self.command == "OPTIONS":
                if self.headers.get("Origin") not in state.origins or self.headers.get("Access-Control-Request-Method") not in ("GET", "HEAD"):
                    return self.reply(403, name=name)
                return self.reply(204, name=name)
        elif not valid_oss(self.command, self.headers, state.bucket, path, uri.query, state.access_id, state.secret):
            return self.reply(403, name=name)

        if self.command == "PUT":
            lengths = self.headers.get_all("Content-Length", [])
            if (self.headers.get_all("Transfer-Encoding", []) or len(lengths) != 1
                    or not re.fullmatch(r"[0-9]{1,7}", lengths[0]) or not 0 < int(lengths[0]) <= MAX_BYTES):
                return self.reply(413, name=name)
            claimed = self.headers.get("x-oss-meta-qf-sha256", "")
            if self.headers.get("x-oss-object-acl") != "private" or not re.fullmatch(r"[0-9a-f]{64}", claimed):
                return self.reply(403, name=name)
            length = int(lengths[0])
            raw = self.rfile.read(length)
            if len(raw) != length:
                return self.reply(400, name=name)
            meta = state.put(name, raw, claimed)
            if meta is None:
                return self.reply(400, name=name)
            return self.reply(200, name=name, meta=meta, headers={
                "ETag": '"' + meta.etag + '"', "x-oss-hash-crc64ecma": meta.crc})
        if self.command == "DELETE":
            state.delete(name)
            return self.reply(204, name=name)
        if self.command not in ("HEAD", "GET"):
            return self.reply(405, name=name)
        meta, data = state.lookup(name, self.command == "GET")
        if meta is None:
            return self.reply(404, name=name)
        headers = meta.headers()
        ranges = self.headers.get_all("Range", [])
        if ranges:
            span = range_bounds(ranges[0], meta.size) if len(ranges) == 1 else None
            if span is None:
                return self.reply(416, name=name, meta=meta, headers={"Content-Range": f"bytes */{meta.size}"})
            low, high = span
            headers["Content-Range"] = f"bytes {low}-{high}/{meta.size}"
            return self.reply(206, data[low:high + 1], length=high - low + 1, headers=headers, name=name, meta=meta)
        return self.reply(200, data, length=meta.size, headers=headers, name=name, meta=meta)

    do_GET = do_HEAD = do_PUT = do_DELETE = do_OPTIONS = handle_media


class SignedCdn(MediaHandler):
    port = CDN_PORT
    role = "cdn"


def browser_origins():
    ports = tuple(int(os.environ.get(name, "")) for name in ("QF_TEST_API_A_HTTP_PORT", "QF_TEST_API_B_HTTP_PORT"))
    if len(set(ports)) != 2 or any(not 1024 <= port <= 65535 or port in (OSS_PORT, CDN_PORT) for port in ports):
        raise ValueError("distinct_API_fixture_ports_required")
    return tuple(f"http://{LOOPBACK}:{port}" for port in ports)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    args = common_arguments(parser)
    try:
        if not explicit_windows_run(args):
            emit("PLAN_ONLY", oss=f"{LOOPBACK}:{OSS_PORT}", cdn=f"{LOOPBACK}:{CDN_PORT}", syntheticOnly=True)
            return 0
        sanitized_environment()
        shared, acl, _ = load_transport(args.transport_dir)
        run, certs, events = private_inputs(args, acl, "media-fixture-events.jsonl")
        bucket = os.environ.get("QF_TEST_OSS_BUCKET", "")
        endpoint = os.environ.get("QF_TEST_OSS_LOOPBACK_ENDPOINT", "")
        cdn = os.environ.get("QF_TEST_CDN_HTTPS_ORIGIN", "")
        values = [os.environ.get(name, "") for name in ("QF_TEST_OSS_ACCESS_ID", "QF_TEST_OSS_ACCESS_SECRET",
                                                         "QF_TEST_CDN_SIGNING_KEY")]
        if (not BUCKET.fullmatch(bucket) or endpoint != f"http://{LOOPBACK}:{OSS_PORT}"
                or cdn != f"https://{LOOPBACK}:{CDN_PORT}" or not all(TOKEN.fullmatch(value) for value in values)
                or len(set(values)) != len(values)):
            raise ValueError("loopback_synthetic_media_credentials_required")
        origins = browser_origins()
        tls, leaf_sha = fixture_tls(*certs, host=LOOPBACK, sni_required=False)
        from crcmod import mkCrcFun
        crc = mkCrcFun(0x142F0E1EBA9EA3693, initCrc=0, xorOut=0xFFFFFFFFFFFFFFFF, rev=True)

        store = run / "media-fixture-objects"
        if os.path.lexists(run / "media-fixture.stop"):
            raise ValueError("stale_stop_file")
        store.mkdir(exist_ok=False)
        acl.require_private_acl(store)
        state = MediaController(store, bucket, *values, origins, crc)
        return serve_pair(shared, acl, run, events,
                          ((OSS_PORT, MediaHandler, None), (CDN_PORT, SignedCdn, tls)),
                          state, "media-fixture.stop", args.max_connections, args.run_seconds,
                          leafDerSha256=leaf_sha, syntheticOnly=True)
    except Exception as failure:
        emit("REFUSED_OR_FAILED", failureType=type(failure).__name__)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
