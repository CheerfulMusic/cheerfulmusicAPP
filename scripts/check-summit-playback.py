"""Measure a summit run from the load client's receipts and authenticated audio playback events."""
import argparse
import csv
from datetime import datetime, timedelta, timezone
import json
import math
import sys


def instant(value):
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.utcoffset() is None:
        raise ValueError("Timestamps must include a UTC offset")
    return parsed.astimezone(timezone.utc)


def records(path, fields):
    with open(path, encoding="utf-8-sig", newline="") as file:
        reader = csv.DictReader(file)
        if not set(fields).issubset(reader.fieldnames or []):
            raise ValueError(f"{path} requires columns {', '.join(fields)}")
        for number, row in enumerate(reader, 2):
            if None in row or any(row[key] is None for key in fields):
                raise ValueError(f"Malformed CSV row {number} in {path}")
            yield {key: row[key].strip() for key in fields}

def cohort_percentiles(latencies, attempted):
    # Missing observations rank after the slowest measured request.
    measured = sorted(latencies)
    def at(fraction):
        rank = math.ceil(attempted * fraction)
        return measured[rank - 1] if 0 < rank <= len(measured) else None
    return at(.95), at(.99)


def measure(orders, plays, start, observed_through):
    window = timedelta(minutes=5)
    end = start + 3 * window
    if observed_through < start:
        raise ValueError("Observation ends before the first measurement window")
    attempts, receipts = {}, {}
    for row in orders:
        key, owner, order = row["request_id"], row["creator_id"], row["order_id"]
        submitted = instant(row["submitted_at"])
        accepted = instant(row["accepted_at"]) if row["accepted_at"] else None
        if not key or not owner or bool(order) != bool(accepted) or submitted > observed_through:
            raise ValueError("Missing identity or inconsistent receipt")
        if accepted and not submitted <= accepted <= observed_through:
            raise ValueError("Receipt outside its observation interval")
        record = (owner, submitted, accepted, order)
        if key in attempts and attempts[key] != record:
            raise ValueError("Conflicting observations for one request")
        if order and order in receipts and receipts[order] != key:
            raise ValueError("One order ID belongs to different requests")
        attempts[key] = record
        if order:
            receipts[order] = key

    first = {}
    for row in plays:
        order = row["order_id"]
        if order not in receipts:
            raise ValueError("Playback without a matching receipt")
        owner, _, accepted, _ = attempts[receipts[order]]
        played = instant(row["played_at"])
        if row["creator_id"] != owner or not accepted <= played <= observed_through:
            raise ValueError("Playback does not match the creator or receipt interval")
        if not row["content_type"].lower().startswith("audio/") or int(row["bytes_received"]) <= 0:
            continue
        if int(row["http_status"]) in (200, 206):
            first[order] = min(first.get(order, played), played)

    windows = []
    for index in range(3):
        begin = start + index * window
        stop = begin + window
        cohort = [row for row in attempts.values() if begin <= row[1] < stop]
        on_time = {owner for owner, _, accepted, _ in cohort if accepted and accepted < stop}
        completions = [order for order, played in first.items() if begin <= played < stop]
        playing_creators = {attempts[receipts[order]][0] for order in completions}
        latencies = [(first[order] - submitted).total_seconds()
                     for _, submitted, _, order in cohort if order in first]
        p95, p99 = cohort_percentiles(latencies, len(cohort))
        confirmation = [(accepted - submitted).total_seconds() for _, submitted, accepted, _ in cohort if accepted]
        receipt_p95, receipt_p99 = cohort_percentiles(confirmation, len(cohort))
        admission_ok = (observed_through >= stop and len(on_time) >= 1000 and len(confirmation) == len(cohort)
                        and receipt_p95 is not None and receipt_p95 <= 1
                        and receipt_p99 is not None and receipt_p99 <= 2)
        missing = len(cohort) - len(latencies)
        followup_complete = observed_through >= stop + timedelta(minutes=8)
        passed = (followup_complete and len(on_time) >= 1000 and len(playing_creators) >= 1000 and missing == 0
                  and p95 is not None and p95 <= 300 and p99 is not None and p99 <= 480)
        windows.append(dict(start=begin.isoformat(), requests=len(cohort), creators_with_timely_receipt=len(on_time),
                            missing_receipts=len(cohort) - len(confirmation), receipt_p95_seconds=receipt_p95,
                            receipt_p99_seconds=receipt_p99, admission_passed=admission_ok,
                            distinct_playable_orders=len(completions), distinct_playing_creators=len(playing_creators),
                            arrivals_without_playback=missing, followup_complete=followup_complete, submission_to_play_p95_seconds=p95,
                            submission_to_play_p99_seconds=p99, passed=passed))
    return dict(windows=windows, observation_complete=observed_through >= end + timedelta(minutes=8),
                playback_target_met=all(w["passed"] for w in windows),
                admission_target_met=all(w["admission_passed"] for w in windows))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--orders", required=True, help="All attempted confirmations, including missing receipts")
    parser.add_argument("--plays", required=True, help="Observed authorized audio playback, including warm-up orders")
    parser.add_argument("--start", required=True, help="Predetermined start of the first measurement window")
    parser.add_argument("--observed-through", required=True, help="Last time monitored by the playback client")
    parser.add_argument("--require-admission", action="store_true",
                        help="Also require all receipts and confirmation P95 <= 1s / P99 <= 2s in each window")
    args = parser.parse_args()
    try:
        result = measure(records(args.orders, ("request_id","creator_id","submitted_at","accepted_at","order_id")),
                         records(args.plays, ("order_id","creator_id","played_at","http_status","content_type","bytes_received")),
                         instant(args.start), instant(args.observed_through))
    except (ValueError, OSError, csv.Error) as error:
        parser.error(str(error))
    print(json.dumps(result, indent=2, allow_nan=False))
    passed = result["playback_target_met"] and (not args.require_admission or result["admission_target_met"])
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
