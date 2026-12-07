"""Collect aggregate operational metrics. Run once per scheduler tick."""

import argparse
import base64
from datetime import datetime, timedelta, timezone
import hashlib
import hmac
import json
import math
import os
from pathlib import Path
import re
import tempfile
from urllib.error import URLError
from urllib.parse import quote, urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener
import uuid


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


HTTP = build_opener(NoRedirect())
MAX_RESPONSE = 1024 * 1024
MANUAL_MAX_AGE = 7 * 86400


def now():
    return datetime.now(timezone.utc)


def get(url, headers=None, body=None):
    with HTTP.open(Request(url, headers=headers or {}, data=body), timeout=8) as response:
        data = response.read(MAX_RESPONSE + 1)
        if len(data) > MAX_RESPONSE:
            raise ValueError("response too large")
        return json.loads(data)


def secret(name):
    value = os.environ.get(name, "")
    if not value or "\r" in value or "\n" in value:
        raise ValueError("credential unavailable")
    return value


def bearer(key_env):
    return {"Authorization": "Bearer " + secret(key_env)}


def safe_segment(value):
    if not re.fullmatch(r"[A-Za-z0-9_-]{1,100}", value):
        raise ValueError("invalid identifier")
    return value


def kie(spec):
    payload = get("https://api.kie.ai/api/v1/chat/credit", bearer(spec["keyEnv"]))
    if payload.get("code") != 200:
        raise ValueError("KIE request unsuccessful")
    return {"credit_balance": payload["data"]}


def openai(spec):
    project = safe_segment(spec["project"])
    base = "https://api.openai.com/v1/organization/projects/" + project + "/rate_limits"
    headers = bearer(spec["keyEnv"])
    cursor = None
    for _ in range(20):
        query = {"limit": 100}
        if cursor:
            query["after"] = cursor
        payload = get(base + "?" + urlencode(query), headers)
        for row in payload["data"]:
            if row["model"] == spec["model"]:
                return {"rpm": row["max_requests_per_1_minute"], "tpm": row["max_tokens_per_1_minute"]}
        if payload.get("has_more") is False:
            break
        cursor = safe_segment(payload["last_id"])
    raise ValueError("configured model missing")


def openai_costs(spec):
    project = safe_segment(spec["project"])
    headers = bearer(spec["keyEnv"])
    start = now().replace(hour=0, minute=0, second=0, microsecond=0)
    query = {"start_time": int(start.timestamp()), "project_ids[]": project, "limit": 1}
    values = []
    for _ in range(20):
        payload = get("https://api.openai.com/v1/organization/costs?" + urlencode(query), headers)
        for bucket in payload["data"]:
            for row in bucket["results"]:
                amount = row["amount"]
                if amount["currency"].lower() != "usd":
                    raise ValueError("unexpected billing currency")
                values.append(number(amount["value"]))
        if payload.get("has_more") is False:
            if not values:
                raise ValueError("no billing data returned")
            return {"cost_today_utc": math.fsum(values)}
        query["page"] = payload["next_page"]
    raise ValueError("incomplete billing response")


def openai_usage(spec):
    project = safe_segment(spec["project"])
    headers = bearer(spec["keyEnv"])
    start = now().replace(hour=0, minute=0, second=0, microsecond=0)
    query = {"start_time": int(start.timestamp()), "project_ids[]": project, "limit": 1}
    results = []
    for _ in range(20):
        payload = get("https://api.openai.com/v1/organization/usage/completions?" + urlencode(query), headers)
        for bucket in payload["data"]:
            results.extend(bucket["results"])
        if payload.get("has_more") is False:
            if not results:
                raise ValueError("no usage data returned")
            return {
                key + "_today_utc": sum(row[key] for row in results)
                for key in ("input_tokens", "output_tokens", "num_model_requests")
            }
        query["page"] = payload["next_page"]
    raise ValueError("incomplete usage response")


def aliyun_rpc(host, action, version, spec, **params):
    parameters = {
        "Action": action, "Version": version, "Format": "JSON",
        "AccessKeyId": secret(spec["idEnv"]), "SignatureMethod": "HMAC-SHA1",
        "SignatureVersion": "1.0", "SignatureNonce": uuid.uuid4().hex,
        "Timestamp": now().strftime("%Y-%m-%dT%H:%M:%SZ"), **params,
    }
    if spec.get("securityTokenEnv"):
        parameters["SecurityToken"] = secret(spec["securityTokenEnv"])
    canonical = urlencode(sorted(parameters.items()), quote_via=quote)
    material = "GET&%2F&" + quote(canonical, safe="")
    key = (secret(spec["secretEnv"]) + "&").encode()
    parameters["Signature"] = base64.b64encode(hmac.new(key, material.encode(), hashlib.sha1).digest()).decode()
    return get("https://" + host + "/?" + urlencode(parameters, quote_via=quote))


def direct_mail(spec):
    region = spec.get("region", "cn-hangzhou")
    hosts = {
        "cn-hangzhou": "dm.aliyuncs.com",
        "ap-southeast-1": "dm.ap-southeast-1.aliyuncs.com",
        "ap-southeast-2": "dm.ap-southeast-2.aliyuncs.com",
    }
    version = "2015-11-23" if region == "cn-hangzhou" else "2017-06-22"
    row = aliyun_rpc(hosts[region], "DescAccountSummary", version, spec, RegionId=region)
    return {"daily_quota": row["DailyQuota"], "monthly_quota": row["MonthQuota"]}


def aliyun_sms(spec):
    day = (now().astimezone(timezone(timedelta(hours=8))).date() - timedelta(days=1)).strftime("%Y%m%d")
    scope = spec["scope"]
    if scope not in {"domestic", "international"}:
        raise ValueError("unknown SMS scope")
    params = {"IsGlobe": 1 if scope == "domestic" else 2, "StartDate": day, "EndDate": day,
              "PageIndex": 1, "PageSize": 50}
    if scope == "domestic":
        params["TemplateType"] = 0
    row = aliyun_rpc("dysmsapi.aliyuncs.com", "QuerySendStatistics", "2017-05-25", spec, **params)
    stats = row["Data"]
    records = stats["TargetList"]
    if row["Code"] != "OK" or stats["TotalSize"] != len(records) or any(v["SendDate"] != day for v in records):
        raise ValueError("incomplete SMS statistics")
    return {"billed_yesterday_cn": sum(v["TotalCount"] for v in records),
            "delivered_yesterday_cn": sum(v["RespondedSuccessCount"] for v in records)}


def stripe(spec):
    row = get("https://api.stripe.com/v1/balance", bearer(spec["keyEnv"]))
    currency = spec["currency"]
    available = [v["amount"] for v in row["available"] if v["currency"] == currency]
    if not available:
        raise ValueError("currency missing from balance")
    return {"available_minor": sum(available)}


def paypal(spec):
    base = "https://api-m.paypal.com"
    authorization = base64.b64encode((secret(spec["idEnv"]) + ":" + secret(spec["secretEnv"])).encode()).decode()
    token = get(base + "/v1/oauth2/token", {
        "Authorization": "Basic " + authorization,
        "Content-Type": "application/x-www-form-urlencoded",
    }, b"grant_type=client_credentials")["access_token"]
    row = get(base + "/v1/reporting/balances?currency_code=" + safe_segment(spec["currency"]),
              {"Authorization": "Bearer " + token})
    balances = [v["available_balance"]["value"] for v in row["balances"] if v["currency"] == spec["currency"]]
    if len(balances) != 1:
        raise ValueError("currency missing or ambiguous")
    return {"available": balances[0]}


def airwallex(spec):
    base = "https://api.airwallex.com"
    token = get(base + "/api/v1/authentication/login", {
        "x-client-id": secret(spec["idEnv"]), "x-api-key": secret(spec["keyEnv"]),
    }, b"")["token"]
    rows = get(base + "/api/v1/balances/current", {"Authorization": "Bearer " + token})
    balances = [v["available_amount"] for v in rows if v["currency"] == spec["currency"]]
    if len(balances) != 1:
        raise ValueError("currency missing or ambiguous")
    return {"available": balances[0]}


def prometheus(spec):
    origin = spec["origin"].rstrip("/")
    parts = urlsplit(origin)
    if (parts.scheme not in {"http", "https"} or not parts.hostname or parts.username or parts.password
            or parts.path or parts.query or parts.fragment
            or (parts.scheme == "http" and parts.hostname not in {"localhost", "127.0.0.1", "::1"})):
        raise ValueError("invalid Prometheus origin")
    if spec.get("keyEnv") and parts.scheme != "https":
        raise ValueError("Prometheus token requires HTTPS")
    headers = bearer(spec["keyEnv"]) if spec.get("keyEnv") else {}
    payload = get(origin + "/api/v1/query?" + urlencode({"query": spec["query"]}), headers)
    if payload["status"] != "success" or payload.get("warnings"):
        raise ValueError("incomplete Prometheus response")
    data = payload["data"]
    if data["resultType"] == "scalar":
        sample = data["result"]
    elif data["resultType"] == "vector" and len(data["result"]) == 1:
        sample = data["result"][0]["value"]
    else:
        raise ValueError("metric unavailable or ambiguous")
    return {"value": sample[1]}


ADAPTERS = {
    "kie": kie, "openai_limits": openai, "openai_costs": openai_costs, "openai_usage": openai_usage,
    "direct_mail": direct_mail, "aliyun_sms": aliyun_sms, "stripe": stripe, "paypal": paypal,
    "airwallex": airwallex, "prometheus": prometheus,
}


def number(value):
    if isinstance(value, bool):
        raise ValueError("invalid number")
    value = float(value)
    if not math.isfinite(value):
        raise ValueError("non-finite metric")
    return value


def identifier(value):
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,63}", value) or value == "ace" or value.startswith("ace-"):
        raise ValueError("invalid metric identifier")
    return value


def timestamp(value):
    parsed = datetime.fromisoformat(value)
    if parsed.tzinfo is None or parsed > now():
        raise ValueError("invalid observation time")
    return parsed.astimezone(timezone.utc).isoformat()


def collect(config, previous, plan=False):
    cache = {}
    rows = []
    keys = set()
    specs = config.get("collectors", {})
    online_channels = config.get("onlineChannels", {})
    if len(config["metrics"]) > 500:
        raise ValueError("too many metrics")
    for entry in config["metrics"]:
        channel, metric, unit = [identifier(entry[key]) for key in ("channel", "metric", "unit")]
        status = online_channels.get(channel, {})
        online_state = status.get("state", "unverified")
        if online_state not in {"enabled", "disabled", "unverified"}:
            raise ValueError("invalid online channel state")
        checked_at = timestamp(status["checkedAt"]) if online_state != "unverified" else None
        key = channel, metric
        if key in keys:
            raise ValueError("duplicate metric")
        keys.add(key)
        collector = entry.get("collector")
        spec = specs.get(collector) if collector else None
        if collector and not spec:
            raise ValueError("unknown collector")
        mode = spec["adapter"] if spec else None
        if mode and mode not in ADAPTERS:
            raise ValueError("unknown adapter")
        source = ("prometheus" if mode == "prometheus" else "vendor") if mode else "manual"
        age = entry.get("maxAgeSeconds", 1800 if mode else MANUAL_MAX_AGE)
        if type(age) is not int or not 30 <= age <= 366 * 86400:
            raise ValueError("invalid maximum age")
        remaining_floor = entry.get("rechargeBelow")
        if remaining_floor is not None:
            remaining_floor = number(remaining_floor)
            if remaining_floor <= 0 or metric not in {"credit_balance", "package_remaining", "traffic_remaining", "prepaid_balance"}:
                raise ValueError("invalid recharge threshold")
        value = observed = None
        failed = False
        if online_state == "enabled" and not mode and entry.get("value") is not None:
            value, observed = number(entry["value"]), timestamp(entry["observedAt"])
        if online_state == "enabled" and mode and not plan:
            fresh = None
            if collector not in cache:
                try:
                    cache[collector] = ADAPTERS[mode](spec), now().isoformat()
                except (URLError, OSError, ValueError, KeyError, TypeError, AttributeError):
                    cache[collector] = None, None
            values, sample_time = cache[collector]
            if values is not None:
                try:
                    fresh = number(values[entry.get("field", metric)])
                except (ValueError, KeyError, TypeError):
                    pass
            if fresh is not None:
                value, observed = fresh, sample_time
            else:
                failed = True
                old = previous.get((channel, metric, unit, source, collector, entry.get("field", metric)))
                if old and old.get("value") is not None:
                    try:
                        value, observed = number(old["value"]), timestamp(old["observedAt"])
                    except (ValueError, KeyError, TypeError):
                        pass
        row = {"channel": channel, "metric": metric, "unit": unit, "source": source,
               "maxAgeSeconds": age, "value": value, "observedAt": observed, "collectionFailed": failed,
               "rechargeBelow": remaining_floor, "onlineState": online_state, "onlineCheckedAt": checked_at}
        if mode:
            # Binding digest prevents stale reuse after account, query or adapter configuration changes.
            row["binding"] = hashlib.sha256(json.dumps(spec, sort_keys=True).encode()).hexdigest()
            old = previous.get((channel, metric, unit, source, collector, entry.get("field", metric)))
            if failed and (not old or old.get("binding") != row["binding"]):
                row.update(value=None, observedAt=None)
            row.update(collector=collector, field=entry.get("field", metric))
        rows.append(row)
    return {"version": 1, "metrics": rows}


def write_snapshot(path, snapshot):
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as stream:
        temp = Path(stream.name)
        try:
            json.dump(snapshot, stream, allow_nan=False)
            stream.flush()
            os.fsync(stream.fileno())
            stream.close()
            if os.name == "posix":
                temp.chmod(0o640)
            os.replace(temp, path)
        finally:
            temp.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--config", required=True, type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--collect", action="store_true")
    args = parser.parse_args()
    config = json.loads(args.config.read_text(encoding="utf-8"))
    plan = collect(config, {}, plan=True)
    if not args.collect:
        print(json.dumps({"plannedMetrics": len(plan["metrics"]), "networkCalls": 0}))
        return
    if not args.output or args.config.resolve() == args.output.resolve():
        parser.error("--collect requires a separate --output")
    previous = {}
    if args.output.exists():
        old = json.loads(args.output.read_text(encoding="utf-8"))
        previous = {(r["channel"], r["metric"], r["unit"], r["source"], r.get("collector"), r.get("field")): r
                    for r in old["metrics"]}
    snapshot = collect(config, previous)
    write_snapshot(args.output, snapshot)
    print(json.dumps({"metrics": len(snapshot["metrics"]),
                      "failed": sum(row["collectionFailed"] for row in snapshot["metrics"])}))


if __name__ == "__main__":
    main()
