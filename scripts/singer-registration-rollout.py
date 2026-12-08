#!/usr/bin/env python3
"""Update the shared new-registration policy through a restricted Redis operator account."""

import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import re
import socket
import ssl
import stat
import time
import uuid


KEY = "qingfeng:login:registration:rollout:v1"
MAX_ALLOWLIST = 256
CONTACT_HASH = re.compile(r"[0-9a-f]{64}")
REVISION = re.compile(r"[0-9a-f]{32}")
PERCENT = re.compile(r"0|[1-9][0-9]{0,2}")
STAGES = {5: 25, 25: 50, 50: 100}
COUNTERS = ("attempts", "successes", "providerErrors", "ownershipRejected")
COMPARE_AND_SET = """
local old = redis.call('GET', KEYS[1])
if ARGV[1] == 'missing' then
    if old then return 0 end
else
    if not old or string.match(old, '^v[12]|[^|]+|[^|]+|([0-9a-f]+)|') ~= ARGV[1] then
        return 0
    end
end
redis.call('SET', KEYS[1], ARGV[2])
return 1
"""


def private_text(path, limit):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), "rb") as handle:
        info = os.fstat(handle.fileno())
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
            raise ValueError("Input must be a regular private file owned by the operator.")
        raw = handle.read(limit + 1)
    if len(raw) > limit:
        raise ValueError("Private input is too large.")
    return raw.decode("ascii")


def validate_allowlist(entries):
    if (len(entries) > MAX_ALLOWLIST or len(set(entries)) != len(entries)
        or any(not CONTACT_HASH.fullmatch(entry) for entry in entries)):
        raise ValueError("Allowlist must contain up to 256 distinct locator HMACs.")
    return sorted(entries)


def status(value):
    if value is None:
        return {"state": "missing", "percent": 0, "revision": "missing", "allowlistCount": 0}
    if not isinstance(value, str) or len(value) > 52 + 65 * MAX_ALLOWLIST:
        raise ValueError("Invalid shared registration policy. Pause safely before replacing it.")
    fields = value.split("|")
    split_policy = len(fields) == 6 and fields[0] == "v2"
    if not split_policy and (len(fields) != 5 or fields[0] != "v1"):
        raise ValueError("Invalid shared registration policy. Pause safely before replacing it.")
    _, state, percent, revision, whitelist = fields[:5]
    if (state not in {"open", "paused"} or not REVISION.fullmatch(revision)
        or not PERCENT.fullmatch(percent) or int(percent) > 100):
        raise ValueError("Invalid shared registration policy. Pause safely before replacing it.")
    allowlist = validate_allowlist(whitelist.split(",") if whitelist else [])
    record = {"state": state, "percent": int(percent), "revision": revision, "allowlistCount": len(allowlist)}
    if split_policy:
        if not PERCENT.fullmatch(fields[5]) or int(fields[5]) > 100:
            raise ValueError("Invalid Google registration percentage.")
        record["googlePercent"] = int(fields[5])
    return record


def encode_policy(state, percent, revision, allowlist, google_percent):
    if google_percent is None:
        return f"v1|{state}|{percent}|{revision}|{allowlist}"
    return f"v2|{state}|{percent}|{revision}|{allowlist}|{google_percent}"


def stage_decision(stats, current, now):
    if not isinstance(stats, dict) or stats.get("revision") != current["revision"]:
        raise ValueError("Stage evidence must identify the live policy revision.")
    since, until = stats.get("since"), stats.get("until")
    if (type(since) is not int or type(until) is not int or not 0 < since <= until <= now
        or until < now - 120 or until - since > 3600):
        raise ValueError("A recent, bounded observation window is required.")
    nodes = stats.get("nodes")
    if not isinstance(nodes, dict) or set(nodes) != {"A", "B"}:
        raise ValueError("Stage evidence must include both API nodes.")
    for node in nodes.values():
        if (not isinstance(node, dict) or any(type(node.get(key)) is not int or node[key] < 0
                                            for key in COUNTERS)):
            raise ValueError("Invalid registration metrics.")
    counts = {key: sum(node[key] for node in nodes.values()) for key in COUNTERS}
    attempts, successes, provider_errors, ownership_rejected = (counts[key] for key in COUNTERS)
    if ownership_rejected:
        return "pause", 0
    if stats.get("complete") is not True:
        return "hold", current["percent"]
    if successes + provider_errors > attempts:
        raise ValueError("Metrics contain outcomes outside the measured registration attempts.")
    if provider_errors >= 3 and provider_errors * 10 >= attempts:
        return "pause", 0
    current_percent = current["percent"]
    if (current_percent not in STAGES or until - since < 30 or successes < 20
        or attempts != successes + provider_errors):
        return "hold", current_percent
    return "advance", STAGES[current_percent]


def command_reply(sock, wire, *command):
    args = [word.encode("utf-8") for word in command]
    sock.sendall(f"*{len(args)}\r\n".encode("ascii") + b"".join(
        f"${len(arg)}\r\n".encode("ascii") + arg + b"\r\n" for arg in args))
    line = wire.readline(128)
    if len(line) < 3 or not line.endswith(b"\r\n"):
        raise ValueError("Incomplete Redis frame.")
    value = line[1:-2].decode("ascii")
    if line[:1] == b"+":
        return value
    if line[:1] == b":":
        return int(value)
    if line[:1] == b"$":
        size = int(value)
        if size == -1:
            return None
        if 0 <= size <= 52 + 65 * MAX_ALLOWLIST:
            body = wire.read(size + 2)
            if len(body) == size + 2 and body.endswith(b"\r\n"):
                return body[:-2].decode("ascii")
    raise ValueError("Redis command was rejected or returned an invalid frame.")


def redis_call(options, *command, payload=None):
    password = None
    if options.password_file:
        password = private_text(options.password_file, 4096)
        if password.endswith("\r\n"):
            password = password[:-2]
        elif password.endswith("\n"):
            password = password[:-1]
        if not password or any(c in password for c in ("\r", "\n", "\0")):
            raise ValueError("Invalid Redis password file.")
    try:
        with ExitStack() as stack:
            if options.unix_socket:
                sock = stack.enter_context(socket.socket(socket.AF_UNIX))
                sock.settimeout(3)
                sock.connect(str(options.unix_socket))
            else:
                context = ssl.create_default_context(cafile=str(options.ca_certificate))
                if options.client_certificate:
                    context.load_cert_chain(str(options.client_certificate), str(options.client_key))
                tcp = stack.enter_context(socket.create_connection((options.host, options.port), timeout=3))
                sock = stack.enter_context(context.wrap_socket(tcp, server_hostname=options.server_name or options.host))
            sock.settimeout(3)
            wire = stack.enter_context(sock.makefile("rb"))
            if password is not None:
                if command_reply(sock, wire, "AUTH", options.user, password) != "OK":
                    raise ValueError("Redis authentication failed.")
            if options.database and command_reply(sock, wire, "SELECT", str(options.database)) != "OK":
                raise ValueError("Redis database selection failed.")
            if payload is not None:
                command += (payload,)
            return command_reply(sock, wire, *command)
    except (OSError, ValueError):
        raise ValueError("Redis operation could not be confirmed. Read back the policy before retrying.") from None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    transport = parser.add_mutually_exclusive_group(required=True)
    transport.add_argument("--unix-socket", type=Path)
    transport.add_argument("--host")
    parser.add_argument("--port", type=int, default=6379)
    parser.add_argument("--server-name")
    parser.add_argument("--ca-certificate", type=Path)
    parser.add_argument("--client-certificate", type=Path)
    parser.add_argument("--client-key", type=Path)
    parser.add_argument("--database", type=int, default=0)
    parser.add_argument("--user")
    parser.add_argument("--password-file", type=Path)
    commands = parser.add_subparsers(dest="command")
    commands.required = True
    commands.add_parser("status")
    commands.add_parser("pause", help="Immediately close all new registration and invalidate stale updates")
    update = commands.add_parser("set")
    update.add_argument("--percent", required=True, type=int, choices=range(101), metavar="0..100")
    update.add_argument("--expect", required=True, help="Revision returned by status, or missing")
    update.add_argument("--allowlist-file", type=Path, help="Private file with one lowercase locator HMAC per line")
    google = update.add_mutually_exclusive_group()
    google.add_argument("--google-percent", type=int, choices=range(101), metavar="0..100")
    google.add_argument("--legacy-format", action="store_true", help="Restore the v1 allowlist-only Google policy before rollback")
    advance = commands.add_parser("advance", help="Evaluate recent A/B metrics for the live policy revision")
    advance.add_argument("--expect", required=True, help="Revision returned by status")
    advance.add_argument("--stats-file", required=True, type=Path, help="Private JSON observation from production A/B")
    options = parser.parse_args()
    if options.host and not options.ca_certificate:
        parser.error("--host requires a trusted --ca-certificate")
    if bool(options.user) != bool(options.password_file) or options.host and not options.user:
        parser.error("TLS requires a named ACL identity and a private password file.")
    if bool(options.client_certificate) != bool(options.client_key):
        parser.error("Specify the client certificate and key together")
    if not 1 <= options.port <= 65535 or options.database < 0:
        parser.error("Invalid Redis port or database")
    try:
        if options.command == "status":
            print(json.dumps(status(redis_call(options, "GET", KEY))))
            return
        revision = uuid.uuid4().hex
        decision = options.command
        if options.command == "pause":
            policy = f"v1|paused|0|{revision}|"
            activated_at = int(time.time())
            if redis_call(options, "SET", KEY, payload=policy) != "OK":
                raise ValueError("Redis did not confirm the emergency pause.")
        else:
            if options.expect != "missing" and not REVISION.fullmatch(options.expect):
                raise ValueError("Expected revision is invalid.")
            raw = redis_call(options, "GET", KEY)
            current = status(raw)
            if current["revision"] != options.expect:
                raise ValueError("Registration policy changed. Read its current revision before retrying.")
            current_allowlist = raw.split("|")[4] if raw else ""
            google_percent = current.get("googlePercent")
            if options.command == "advance":
                if current["state"] != "open" or current["revision"] != options.expect:
                    raise ValueError("Stage evaluation requires the current open policy revision.")
                try:
                    stats = json.loads(private_text(options.stats_file, 8192))
                except (UnicodeError, json.JSONDecodeError):
                    raise ValueError("Invalid private stage evidence.") from None
                decision, percent = stage_decision(stats, current, int(time.time()))
                if decision == "hold":
                    print(json.dumps({**current, "decision": decision}))
                    return
                state = "paused" if decision == "pause" else "open"
                policy = encode_policy(state, percent, revision, current_allowlist, google_percent)
            else:
                allowlist = current_allowlist
                if options.allowlist_file:
                    allowlist = ",".join(validate_allowlist(
                        private_text(options.allowlist_file, MAX_ALLOWLIST * 65).splitlines()))
                if options.legacy_format:
                    google_percent = None
                elif options.google_percent is not None:
                    google_percent = options.google_percent
                policy = encode_policy("open", options.percent, revision, allowlist, google_percent)
            activated_at = int(time.time())
            if redis_call(options, "EVAL", COMPARE_AND_SET, "1", KEY, options.expect, payload=policy) != 1:
                raise ValueError("Registration policy changed. Read its current revision before retrying.")
        print(json.dumps({**status(policy), "decision": decision, "activatedAt": activated_at}))
    except ValueError as error:
        parser.exit(1, f"{error}\n")
    except OSError:
        parser.exit(1, "Unable to read the private operator input.\n")


if __name__ == "__main__":
    main()
