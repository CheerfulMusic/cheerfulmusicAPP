"""Read the KIE balances used by the summit music pool. Credentials come from the process environment."""
import argparse
from collections import Counter
from decimal import Decimal, InvalidOperation
from http.client import HTTPException
import json
import os
import sys
from urllib import error, request

CREDIT_URL = "https://api.kie.ai/api/v1/chat/credit"
ACCOUNTS = {"primary": "KIE_API_KEY", **{name: f"KIE_MUSIC_{name.upper()}_API_KEY" for name in ("b", "c", "d")}}


class NoRedirect(request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def balance(opener, key):
    if not key.isascii() or not all(32 < ord(char) < 127 for char in key):
        return {"status": "invalid_credential_format"}
    query = request.Request(CREDIT_URL, headers={"Authorization": "Bearer " + key, "Accept": "application/json"})
    try:
        with opener.open(query, timeout=12) as response:
            raw = response.read(8193)
        if len(raw) > 8192:
            return {"status": "unexpected_response"}
        data = json.loads(raw, parse_float=Decimal)
        if not isinstance(data, dict) or type(data.get("code")) is not int:
            return {"status": "unexpected_response"}
        if data["code"] != 200:
            return {"status": "provider_error", "provider_code": data["code"]}
        remaining = data.get("data")
        if type(remaining) not in (int, Decimal) or not Decimal(remaining).is_finite() or remaining < 0:
            return {"status": "unexpected_response"}
        return {"status": "read", "credits": str(remaining)}
    except error.HTTPError as exc:
        return {"status": "http_error", "http_status": exc.code}
    except (OSError, HTTPException, ValueError, ArithmeticError):
        return {"status": "read_failed"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--min-credits-per-account", metavar="CREDITS", default="0",
                        help="Optional funded balance required separately on each account")
    args = parser.parse_args()
    try:
        minimum = Decimal(args.min_credits_per_account)
        if not minimum.is_finite() or minimum < 0:
            raise ValueError
    except (InvalidOperation, ValueError):
        parser.error("minimum credits must be a finite nonnegative number")

    keys = {name: os.getenv(variable, "").strip() for name, variable in ACCOUNTS.items()}
    repeated = Counter(value for value in keys.values() if value)
    opener = request.build_opener(NoRedirect())
    checks = {}
    for name, key in keys.items():
        if not key:
            checks[name] = {"status": "missing"}
        elif repeated[key] > 1:
            checks[name] = {"status": "duplicate_credential"}
        else:
            result = balance(opener, key)
            if result["status"] == "read":
                credits = Decimal(result["credits"])
                result["meets_balance_check"] = credits > 0 and credits >= minimum
            checks[name] = result
    passed = all(item.get("meets_balance_check") for item in checks.values())
    print(json.dumps({"accounts": checks, "four_balance_checks_passed": passed}, indent=2))
    return 0 if passed else 2


if __name__ == "__main__":
    sys.exit(main())
