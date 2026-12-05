"""Run one new synthetic Quick order from the pinned smoke cohort."""
import base64
import hashlib
import json
import ssl
import sys
from pathlib import Path
import time


def run(driver, cfg, output, runtime):
    from cryptography import x509
    from cryptography.hazmat.primitives import serialization

    driver.public_receipts(cfg)
    people, _, warm = driver.input_population(cfg)
    item = warm[0]

    load = driver.Load.__new__(driver.Load)
    row = {"request_id": item["requestId"], "creator_id": item["creatorId"], "cohort": "single-smoke",
           "state": "NOT_DISPATCHED", "api_index": 0, "marker": item["marker"]}
    load.cfg, load.people, load.rows = cfg, people, {item["requestId"]: row}
    load.orders_seen, load.stopping, load.failure = set(), False, None
    load.ev = driver.Evidence(output)
    load.ev.orders([row])
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.load_verify_locations(cafile=str(driver.verified_ref(cfg["media"]["ca"])))
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2

    def spki(der):
        key = x509.load_der_x509_certificate(der).public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        return base64.b64encode(hashlib.sha256(key).digest()).decode("ascii")

    load.http = driver.Http(cfg, load.ev, ctx, spki, lambda: load.stopping)
    result = {"format": "qf-quick-fresh-request-smoke-v1", "status": "FAILED",
              "runId": cfg["runId"], "candidateCommit": cfg["candidateCommit"], "formalRequests": 0,
              "requestId": item["requestId"], "submissionBudget": {"draft": 1, "quote": 1, "confirm": 1}}
    try:
        load.intake(item)
        driver.need(row["state"] == "ACCEPTED", "FRESH_SMOKE_QUOTE_CONFIRMATION_FAILED")
        owner = people[item["creatorId"]]
        path = "/api/app/works/" + row["work_id"] + "/quick-creations/" + row["order_id"]
        until = time.monotonic() + 150
        while time.monotonic() < until:
            reply = load.rpc(row, owner, 1 - row["api_index"], "GET", path, "poll")
            if reply["status"] == 200:
                view = reply["data"]
                driver.need(view["id"] == row["order_id"] and view["workId"] == row["work_id"],
                            "SMOKE_POLL_IDENTITY")
                load.update(row, state="POLL_" + view["status"], task_id=view.get("taskId"),
                            error_code=driver.safe_code(view.get("errorCode")))
                if view["status"] in ("FAILED", "CANCELLED"):
                    driver.need(False, row["error_code"] or "SMOKE_QUICK_TERMINAL_FAILURE")
                if view["status"] == "SUCCEEDED" and row["task_id"]:
                    break
            time.sleep(2)
        else:
            driver.need(False, "SMOKE_POLL_TIMEOUT")
        provider, tracks = load.tracks(row)  # Real authorization, signed CDN Range and SHA.
        stages = set()
        with (runtime / "text-fixture-events.jsonl").open(encoding="utf-8") as stream:
            for line in stream:
                event = json.loads(line)
                if (event.get("correlationId") == item["marker"] and event.get("action") == "responses_wire"
                        and event.get("httpStatus") == 200):
                    stage = event.get("stage")
                    driver.need(stage not in stages, "DUPLICATE_TEXT_STAGE_WIRE")
                    stages.add(stage)
        driver.need(stages == {"DRAFT", "REVIEW"}, "SMOKE_BOTH_TEXT_STAGES_REQUIRED")
        final_credits = load.rpc(row, owner, row["api_index"], "GET", "/api/app/credits", "final_credits")
        driver.need(final_credits["status"] == 200 and final_credits["data"].get("balance") == owner["initialBalance"] - 5,
                    "SMOKE_FINAL_BALANCE_DELTA_NOT_FIVE")
        result.update(status="QUICK_SMOKE_PASS", provider=provider, trackCount=len(tracks),
                      textStages=sorted(stages), creditBalanceDelta=-5, workId=row["work_id"],
                      orderId=row["order_id"], taskId=row["task_id"])
    except Exception as failure:
        result.update(failure=driver.failure_name(failure), outcome=row["state"], businessError=row.get("error_code"))
        raise
    finally:
        load.ev.orders([row])
        try:
            load.http.close()
        finally:
            load.ev.close()
            (output / "SMOKE-RESULT.json").write_bytes(driver.canonical(result))


if __name__ == "__main__":
    import driver
    config, digest, output, runtime = sys.argv[1:]
    run(driver, driver.public_config(Path(config), digest), Path(output), Path(runtime))
