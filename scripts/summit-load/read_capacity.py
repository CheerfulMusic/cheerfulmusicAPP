"""Run and score authenticated GET traffic on isolated loopback Qingfeng API instances."""

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import csv
from datetime import datetime, timedelta, timezone
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import threading
import time
import zipfile

NS = 1_000_000_000
EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)
FIELDS = ("index", "api", "scheduled_at_ns", "started_at_ns", "finished_at_ns", "status", "outcome")
UNSENT = {"capacity_drop", "deadline_drop"}
OUTCOMES = UNSENT | {"ok", "http_error", "invalid_body", "transport_error"}
WORKS = "/api/app/works"
GIB = 1024 ** 3


def instant(value):
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.utcoffset() is None:
        raise ValueError("Start time must include a UTC offset")
    delta = parsed - EPOCH
    return (delta.days * 86400 + delta.seconds) * NS + delta.microseconds * 1000


def utc(value):
    return (EPOCH + timedelta(microseconds=value // 1000)).isoformat()


def digest(path):
    sha = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 ** 2), b""):
            sha.update(chunk)
    return sha.hexdigest()


def write_json(path, data):
    with path.open("x", encoding="utf-8") as out:
        json.dump(data, out, indent=2, allow_nan=False)
        out.write("\n")


def available_memory():
    if sys.platform == "darwin":
        stats = subprocess.check_output(["/usr/bin/vm_stat"], text=True)
        page_size = int(re.search(r"page size of (\d+) bytes", stats).group(1))
        names = r"Pages (?:free|inactive|speculative)"
        return page_size * sum(int(n) for n in re.findall(rf"^{names}:\s+(\d+)", stats, re.M))
    if sys.platform.startswith("linux"):
        stats = Path("/proc/meminfo").read_text()
        return 1024 * int(re.search(r"^MemAvailable:\s+(\d+)", stats, re.M).group(1))
    if os.name == "nt":
        free_kib = subprocess.check_output(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
             "(Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory"],
            text=True, timeout=8,
        )
        return 1024 * int(free_kib)
    raise ValueError("Available memory probe requires macOS, Linux, or Windows")


def check_resources(folder):
    if shutil.disk_usage(folder).free < GIB:
        raise ValueError("Keep at least 1 GiB free on the run volume")
    if available_memory() < 2 * GIB:
        raise ValueError("Keep at least 2 GiB of available host memory")


def read_actors(path):
    if os.name != "nt" and path.stat().st_mode & 0o077:
        raise ValueError("Actor CSV must be readable only by its owner")
    with path.open(encoding="utf-8-sig", newline="") as src:
        reader = csv.DictReader(src)
        if reader.fieldnames != ["session", "work_id"]:
            raise ValueError("Actor CSV columns must be session,work_id")
        actors = [(row.get("session"), row.get("work_id")) for row in reader]
    if not actors or any(not re.fullmatch(r"[A-Za-z0-9_-]{32,128}", token or "")
                         or not re.fullmatch(r"[0-9a-fA-F-]{36}", work or "")
                         for token, work in actors):
        raise ValueError("Invalid synthetic actor row")
    if len({token for token, _ in actors}) != len(actors) or len({work for _, work in actors}) != len(actors):
        raise ValueError("Synthetic sessions and works must be unique")
    return actors


def read_work(connection, actor):
    token, work_id = actor
    status = None
    started = time.time_ns()
    try:
        connection.request("GET", WORKS, headers={"Cookie": "QF_SESSION=" + token, "Accept": "application/json"})
        response = connection.getresponse()
        status = response.status
        body = response.read(1024 ** 2 + 1)
        if len(body) > 1024 ** 2:
            connection.close()
        if status != 200:
            outcome = "http_error"
        elif len(body) > 1024 ** 2 or not response.getheader("Content-Type", "").lower().startswith("application/json"):
            outcome = "invalid_body"
        else:
            items = json.loads(body)
            valid = isinstance(items, list) and any(isinstance(item, dict) and item.get("id") == work_id for item in items)
            outcome = "ok" if valid else "invalid_body"
    except (UnicodeError, ValueError):
        outcome = "invalid_body"
    except (OSError, http.client.HTTPException):
        connection.close()
        outcome = "transport_error"
    return started, time.time_ns(), status, outcome


def traffic(file, folder, start, monotonic_start, seconds, rate, ports, actors, workers, timeout):
    local = threading.local()
    connections = []
    capacity = threading.BoundedSemaphore(workers)
    lock = threading.Lock()
    stop = start + seconds * NS

    with file.open("x", encoding="utf-8", newline="") as output:
        rows = csv.writer(output)
        rows.writerow(FIELDS)

        def request(index, api, due):
            try:
                if not hasattr(local, "connections"):
                    local.connections = {}
                if api not in local.connections:
                    connection = http.client.HTTPConnection("127.0.0.1", ports[api], timeout=timeout)
                    local.connections[api] = connection
                    with lock:
                        connections.append(connection)
                observed = read_work(local.connections[api], actors[index % len(actors)])
                with lock:
                    rows.writerow((index, api, due, *observed))
            finally:
                capacity.release()

        try:
            with ThreadPoolExecutor(max_workers=workers) as pool:
                next_resource_check = time.monotonic_ns() + 30 * NS
                for index in range(seconds * rate):
                    offset = index * NS // rate
                    due = start + offset
                    api = (index + index // len(actors)) % len(ports)
                    remaining = monotonic_start + offset - time.monotonic_ns()
                    if remaining > 0:
                        time.sleep(remaining / NS)
                    if time.monotonic_ns() >= next_resource_check:
                        check_resources(folder)
                        next_resource_check += 30 * NS
                    if time.time_ns() >= stop or time.monotonic_ns() - monotonic_start - offset > NS // 10:
                        outcome = "deadline_drop"
                    elif capacity.acquire(blocking=False):
                        pool.submit(request, index, api, due)
                        continue
                    else:
                        outcome = "capacity_drop"
                    with lock:
                        rows.writerow((index, api, due, None, None, None, outcome))
        finally:
            for connection in connections:
                connection.close()


def score(manifest, rows):
    start = manifest["fixed_start_ns"]
    width = manifest["window_seconds"] * NS
    count = manifest["windows"]
    rate = manifest["send_rps"]
    expected = manifest["window_seconds"] * count * rate
    seen = bytearray(expected)
    successes = [0] * count
    planned_successes = [0] * count
    outcomes = Counter()
    status_by_api = Counter()
    crossings = Counter()
    max_cross_shift = 0
    outside = 0
    max_clock_reversal_ns = 0
    first_started = None
    last_finished = None
    for row in rows:
        index, api, planned = (int(row[key]) for key in ("index", "api", "scheduled_at_ns"))
        if (not 0 <= index < expected or seen[index] or planned != start + index * NS // rate
                or not 0 <= api < len(manifest["api_ports"])):
            raise ValueError("Conflicting request index, schedule, or API")
        seen[index] = 1
        outcome = row["outcome"]
        status = row["status"]
        if outcome not in OUTCOMES or (outcome == "ok" and status != "200"):
            raise ValueError("Unexpected outcome or HTTP status")
        outcomes[outcome] += 1
        if outcome in UNSENT:
            if row["started_at_ns"] or row["finished_at_ns"] or status:
                raise ValueError("A dropped request has a response or start time")
            continue
        actual = int(row["started_at_ns"])
        finished = int(row["finished_at_ns"])
        if actual < 0 or finished < 0:
            raise ValueError("Request timestamps are inconsistent")
        if finished < actual:
            # Retain the original event, but exclude this conflicting clock
            # sample from every success window.
            outcomes[outcome] -= 1
            outcomes["clock_anomaly"] += 1
            max_clock_reversal_ns = max(max_clock_reversal_ns, actual - finished)
            continue
        first_started = actual if first_started is None else min(first_started, actual)
        last_finished = finished if last_finished is None else max(last_finished, finished)
        status_by_api[api, status or "no_response"] += 1
        source = (planned - start) // width
        target = (actual - start) // width
        crossings[source, target] += 1
        if source != target:
            max_cross_shift = max(max_cross_shift, abs(actual - planned))
        if outcome == "ok":
            planned_successes[source] += 1
            if 0 <= target < count:
                successes[target] += 1
            else:
                outside += 1

    total = sum(seen)
    required = manifest["window_seconds"] * manifest["min_success_rps"]
    windows = [
        {"fixed_start_utc": utc(start + index * width), "fixed_end_utc": utc(start + (index + 1) * width),
         "success_by_actual_start": actual, "success_by_schedule": planned_successes[index],
         "success_per_second": actual / manifest["window_seconds"], "passes": actual >= required}
        for index, actual in enumerate(successes)
    ]
    return {
        "run_id": manifest["run_id"],
        "complete": total == expected,
        "expected_rows": expected,
        "observed_rows": total,
        "strict_pass": total == expected and all(window["passes"] for window in windows),
        "required_successes_per_window": required,
        "first_actual_start_utc": utc(first_started) if first_started is not None else None,
        "last_completion_utc": utc(last_finished) if last_finished is not None else None,
        "windows": windows,
        "successful_reads_outside_fixed_windows": outside,
        "outcomes": {key: value for key, value in outcomes.items() if value},
        "max_clock_reversal_ns": max_clock_reversal_ns,
        "per_api_status": [{"api": api, "status": status, "count": n}
                           for (api, status), n in sorted(status_by_api.items())],
        "scheduled_to_actually_started": [
            {"scheduled_window": source + 1, "actual_window": target + 1, "count": n}
            for (source, target), n in sorted(crossings.items())
        ],
        "max_cross_window_schedule_delta_ms": max_cross_shift / 1_000_000,
    }


def score_dir(folder):
    manifest = json.loads((folder / "manifest.json").read_text(encoding="utf-8"))
    path = folder / "reads.csv"
    with path.open(encoding="utf-8", newline="") as file:
        reader = csv.DictReader(file)
        if reader.fieldnames != list(FIELDS):
            raise ValueError("Unexpected reads.csv header")
        result = score(manifest, reader)
    return result | {"reads_sha256": digest(path)}


def run(args):
    if (not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}", args.run_id)
            or not 1 <= args.windows <= 10 or not 1 <= args.window_seconds <= 600
            or not 1 <= args.min_success_rps <= args.send_rps <= 1000
            or not 1 <= args.workers <= 256 or not 1 <= args.timeout <= 20
            or not 0 <= args.warmup_seconds <= 60 or not 0 <= args.tail_seconds <= 480
            or len(set(args.api_port)) != len(args.api_port)
            or not all(1024 <= port <= 65535 for port in args.api_port)):
        raise ValueError("Invalid run, rate, duration, concurrency, or port settings")
    start = instant(args.start)
    jar_hash = digest(args.jar)
    if jar_hash != args.jar_sha256:
        raise ValueError("JAR SHA-256 does not match")
    with zipfile.ZipFile(args.jar) as jar:
        commit = jar.read("BOOT-INF/classes/release-commit.txt").decode().strip()
    if not re.fullmatch(r"[0-9a-f]{40}", commit) or commit != args.source_commit:
        raise ValueError("Embedded release commit does not match")
    check_resources(args.output_dir)
    actors = read_actors(args.actors)
    folder = args.output_dir / args.run_id
    folder.mkdir(mode=0o700)
    manifest = {
        "format": "qf-summit-read-capacity-v1", "run_id": args.run_id, "source_commit": commit,
        "jar_sha256": jar_hash, "driver_sha256": digest(Path(__file__)), "endpoint": WORKS, "api_ports": args.api_port,
        "actor_count": len(actors), "fixed_start_utc": utc(start), "fixed_start_ns": start,
        "window_seconds": args.window_seconds, "windows": args.windows, "send_rps": args.send_rps,
        "min_success_rps": args.min_success_rps, "max_in_flight": args.workers, "timeout_seconds": args.timeout,
        "warmup_seconds": args.warmup_seconds, "tail_seconds": args.tail_seconds,
    }
    write_json(folder / "manifest.json", manifest)
    for port in args.api_port:
        connection = http.client.HTTPConnection("127.0.0.1", port, timeout=args.timeout)
        try:
            _, _, status, outcome = read_work(connection, actors[0])
            if outcome != "ok":
                raise ValueError(f"Smoke on loopback port {port} failed: {outcome}, HTTP {status}")
        finally:
            connection.close()

    now_ns = time.time_ns()
    now_mono = time.monotonic_ns()
    if start - now_ns <= args.warmup_seconds * NS:
        raise ValueError("Fixed start has insufficient lead time after smoke")
    print(f"Smoke passed. Fixed start {utc(start)}. Evidence {folder}", flush=True)
    inputs = (args.send_rps, args.api_port, actors, args.workers, args.timeout)
    if args.warmup_seconds:
        traffic(folder / "warmup.csv", folder, now_ns, now_mono, args.warmup_seconds, *inputs)
    if time.time_ns() >= start:
        raise ValueError("Warm-up exceeded lead time. Keep the run and choose a new fixed start and run ID")

    traffic(folder / "reads.csv", folder, start, now_mono + start - now_ns, args.windows * args.window_seconds, *inputs)
    formal_end = start + args.windows * args.window_seconds * NS
    wait = (formal_end + args.tail_seconds * NS - time.time_ns()) / NS
    if wait > 0:
        time.sleep(wait)
    result = score_dir(folder)
    result["observed_through_utc"] = utc(time.time_ns())
    write_json(folder / "score.json", result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    load = commands.add_parser("run", help="Run against explicit isolated 127.0.0.1 listeners")
    load.add_argument("--run-id", required=True)
    load.add_argument("--output-dir", required=True, type=Path)
    load.add_argument("--source-commit", required=True)
    load.add_argument("--jar", required=True, type=Path)
    load.add_argument("--jar-sha256", required=True)
    load.add_argument("--actors", required=True, type=Path, help="Private synthetic session,work_id CSV")
    load.add_argument("--api-port", action="append", type=int, required=True)
    load.add_argument("--start", required=True, help="Predeclared start, ISO-8601 with UTC offset")
    load.add_argument("--window-seconds", type=int, default=300)
    load.add_argument("--windows", type=int, default=3)
    load.add_argument("--send-rps", type=int, default=530)
    load.add_argument("--min-success-rps", type=int, default=500)
    load.add_argument("--workers", type=int, default=64)
    load.add_argument("--timeout", type=float, default=5.0)
    load.add_argument("--warmup-seconds", type=int, default=15)
    load.add_argument("--tail-seconds", type=int, default=10)
    offline = commands.add_parser("score", help="Read completed evidence without modifying it")
    offline.add_argument("run_dir", type=Path)
    args = parser.parse_args()
    try:
        result = run(args) if args.command == "run" else score_dir(args.run_dir)
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        parser.error(str(error))
    print(json.dumps(result, indent=2, allow_nan=False))
    return 0 if result["strict_pass"] else 1


if __name__ == "__main__":
    sys.exit(main())
