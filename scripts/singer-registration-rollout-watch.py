#!/usr/bin/env python3
"""Collect only redacted registration events from the two production API journals."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import re
import subprocess
import time

NODES = {"A": "i-0xih5o4svh2jansn78nr", "B": "i-0xi1umbdz9rv1wxg1wiq"}
HEX = re.compile(r"[0-9a-f]{32}")
COUNTERS = {"a": "attempts", "s": "successes", "p": "providerErrors", "o": "ownershipRejected"}
# Workbench returns only the selected event types and their random correlation IDs.
REMOTE_READER = r'''import json, re, subprocess, sys, time
node, revision, since, until = sys.argv[1:]
start, end = int(since) * 1000000, int(until) * 1000000
observed = int(time.time())
if observed < int(until):
    raise SystemExit(1)
marker = re.compile(r"(?:^|\bLogtoAccountRouter\s*:\s*)logto_signup_(attempt|success|provider_error|ownership_rejected) revision=([0-9a-f]{32}) attempt=([0-9a-f]{32})\Z")
kinds = {"attempt":"a", "success":"s", "provider_error":"p", "ownership_rejected":"o"}
events = set()
complete = True
command = ["journalctl", "--quiet", "--no-pager", "--since", "@" + since,
           "--until", "@" + until, "--output=json", "--output-fields=MESSAGE",
           "_SYSTEMD_UNIT=qf-singer-api-prod.service"]
with subprocess.Popen(command, universal_newlines=True, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as journal:
    for line in journal.stdout:
        try:
            entry = json.loads(line)
            message = entry.get("MESSAGE")
            if not isinstance(message, str) or "logto_signup_" not in message:
                continue
            if not start <= int(entry["__REALTIME_TIMESTAMP"]) < end:
                continue
            match = marker.search(message) if "\n" not in message else None
            if not match:
                if message.startswith("logto_signup_") or "LogtoAccountRouter" in message:
                    complete = False
            elif match[2] == revision:
                event = kinds[match[1]] + match[3]
                if len(events) < 384 or event in events:
                    events.add(event)
                else:
                    complete = False
                    if event.startswith("o") and not any(item.startswith("o") for item in events):
                        events.add(event)
        except (ValueError, KeyError, TypeError, AttributeError):
            complete = False
    complete = journal.wait() == 0 and complete
print(json.dumps(dict(node=node, revision=revision, since=int(since), until=int(until),
                      observed=observed, complete=complete, events=sorted(events)), separators=(",", ":")))'''


def observe(workbench, profile, node, revision, since, until):
    # Values interpolated below are fixed node names, a validated hex revision and epoch integers.
    remote = f"exec python3 - {node} {revision} {since} {until} <<'QF_ROLLOUT_READ'\n{REMOTE_READER}\nQF_ROLLOUT_READ\n"
    cmd = [str(workbench), "exec", "-r", "us-east-1", "-i", NODES[node], "-o", "json",
           "--profile", profile, "--timeout", "30", "-c", remote]
    signed_at = int(time.time())
    try:
        result = subprocess.run(cmd, capture_output=True, text=True, timeout=55, check=True)
        reply = json.loads(result.stdout)
        if type(reply.get("exit_code")) is not int or reply["exit_code"] != 0:
            return None
        packet = json.loads(reply.get("stdout", reply.get("output", "")))
        if (packet.get("node") != node or packet.get("revision") != revision or
            packet.get("since") != since or packet.get("until") != until or
            type(packet.get("observed")) is not int or
            not max(until, signed_at - 5) <= packet["observed"] <= int(time.time()) + 5 or
            type(packet.get("complete")) is not bool or not isinstance(packet.get("events"), list)):
            return None
        return packet
    except (OSError, ValueError, TypeError, AttributeError, subprocess.SubprocessError):
        return None


def aggregate(packets, revision, since, until):
    nodes = {node: dict.fromkeys(COUNTERS.values(), 0) for node in NODES}
    complete = True
    attempts, terminal, rejections = {}, {}, {}
    for node, packet in zip(NODES, packets):
        if packet is None:
            complete = False
            continue
        complete = complete and packet["complete"]
        for event in packet["events"]:
            if not isinstance(event, str) or len(event) != 33 or event[0] not in COUNTERS or not HEX.fullmatch(event[1:]):
                complete = False
                continue
            kind, attempt = event[0], event[1:]
            if kind == "a":
                if attempts.setdefault(attempt, node) != node:
                    complete = False
            elif kind == "o":
                rejections.setdefault(attempt, node)
            elif terminal.setdefault(attempt, kind) != kind:
                complete = False
    for node in attempts.values():
        nodes[node]["attempts"] += 1
    for attempt, kind in terminal.items():
        if attempt in attempts:
            nodes[attempts[attempt]][COUNTERS[kind]] += 1
        else:
            complete = False
    for node in rejections.values():
        nodes[node]["ownershipRejected"] += 1
    return {"revision": revision, "since": since, "until": until, "complete": complete, "nodes": nodes}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workbench", required=True, type=Path)
    parser.add_argument("--profile", required=True)
    parser.add_argument("--receipt", required=True, type=Path, help="Last successful open policy mutation receipt")
    args = parser.parse_args()
    try:
        receipt = json.loads(args.receipt.read_text(encoding="ascii"))
        revision, activated = receipt["revision"], receipt["activatedAt"]
        until = int(time.time()) - 5
        if (receipt.get("state") != "open" or receipt.get("decision") not in {"set", "advance"}
            or not HEX.fullmatch(revision) or type(activated) is not int or not 0 < activated <= until):
            raise ValueError
    except (OSError, ValueError, TypeError, KeyError):
        parser.exit(1, "Supply a successful open-policy mutation receipt at least five seconds old.\n")
    since = max(activated, until - 3600)
    with ThreadPoolExecutor(max_workers=2) as pool:
        jobs = [pool.submit(observe, args.workbench.resolve(), args.profile, node, revision, since, until)
                for node in NODES]
        print(json.dumps(aggregate([job.result() for job in jobs], revision, since, until)))


if __name__ == "__main__":
    main()
