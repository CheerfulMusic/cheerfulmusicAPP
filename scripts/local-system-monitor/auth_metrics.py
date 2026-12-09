"""Bounded per-node application journal evidence. All counts are window-local observations."""
import json
import math
import os
import re
import subprocess
import time


def auth_metrics():
    end = int(time.time())
    start = end - 300
    limit = 500
    signup = dict(attempts=None, success=None, failed=None, latencySamples=0, p95Ms=None)
    result = dict(node=os.getenv("QF_NODE"), windowSeconds=end - start, observedAt=end,
                  source="qf-singer-api-prod.service", available=False, complete=False,
                  truncated=None, signup=signup, login=dict(success=None, failed=None, p95Ms=None),
                  otp=dict(success=None, failed=None, p95Ms=None), nativeRejections=None,
                  otpDeliveryRejected=None)
    try:
        query = subprocess.run(
            ["journalctl", "--quiet", "--no-pager", "-u", result["source"],
             "--since", "@" + str(start), "--until", "@" + str(end),
             "-n", str(limit + 1), "-o", "json", "--output-fields=MESSAGE"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=3)
    except (OSError, subprocess.TimeoutExpired):
        return result
    if query.returncode or query.stderr.strip():
        return result
    rows = query.stdout.splitlines()
    result.update(available=True, truncated=len(rows) > limit)
    pattern = re.compile(r"\blogto_signup_(attempt|success|ownership_rejected|provider_error) "
                         r"revision=([a-f0-9]{32}) attempt=([a-f0-9]{32})$")
    times = {}
    rejected = delivery = invalid_otp = callback_rejections = 0
    unreadable = 0
    for row in rows[-limit:]:
        try:
            record = json.loads(row)
            message = record["MESSAGE"]
            timestamp = int(record["__REALTIME_TIMESTAMP"])
            if not isinstance(message, str):
                raise ValueError("journal omitted or encoded message")
        except (KeyError, TypeError, ValueError):
            unreadable += 1
            continue
        match = pattern.search(message)
        if match:
            event, revision, attempt = match.groups()
            times.setdefault((revision, attempt), {}).setdefault(event, timestamp)
        if "Native authentication rejected: status=" in message:
            rejected += 1
            if re.search(r"code=verification_code\.(?:expired|invalid_code|incorrect_code)$", message):
                invalid_otp += 1
        if "OTP delivery rejected by " in message:
            delivery += 1
        if "Logto OIDC callback rejected:" in message or "Logto identity binding rejected:" in message:
            callback_rejections += 1
    result.update(complete=not result["truncated"] and unreadable == 0,
                  unreadableRows=unreadable, nativeRejections=rejected or None,
                  otpDeliveryRejected=delivery or None, callbackRejections=callback_rejections or None)
    result["otp"]["failed"] = invalid_otp or None
    if times:
        signup.update(attempts=sum("attempt" in events for events in times.values()),
                      success=sum("success" in events for events in times.values()),
                      failed=sum("ownership_rejected" in events or "provider_error" in events
                                 for events in times.values()))
        durations = sorted((events["success"] - events["attempt"]) / 1000 for events in times.values()
                           if "success" in events and "attempt" in events
                           and events["success"] >= events["attempt"])
        signup["latencySamples"] = len(durations)
        if durations:
            signup["p95Ms"] = round(durations[math.ceil(len(durations) * .95) - 1], 1)
    return result
