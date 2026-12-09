"""Read a local ALB receipt and probe two bytes of a verified public song."""
import json
import re
import subprocess
import threading
import time
from datetime import datetime, timezone
from http.client import HTTPException
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

SONG = "https://cheerfulmusic.com/api/public/discover/songs/193729be-e4e9-446b-9159-6e9a5e8b89a3/1/audio"
_lock = threading.Lock()
_last = float("-inf")
_sample = {}


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def alb_health(receipt_path):
    unknown = {"observedAt": None, "healthy": None}
    try:
        data = json.loads(Path(receipt_path).read_text())
        at = datetime.fromisoformat(data["observed"].replace("Z", "+00:00"))
        if at.tzinfo is None:
            return unknown
        nodes, faults = data["snapshot"]
        if set(nodes) != {"A", "B"}:
            return dict(unknown, observedAt=at.isoformat())
        if faults in ("set()", []):
            active = [status for weight, status in nodes.values() if type(weight) is int and weight > 0]
            health = True if active and all(status == "Available" for status in active) else None
        elif isinstance(faults, list) and faults and all(node in ("A", "B") for node in faults):
            health = False
        elif isinstance(faults, str) and faults in ("{'A'}", "{'B'}", "{'A', 'B'}", "{'B', 'A'}"):
            health = False
        else:
            health = None
        return {"observedAt": at.isoformat(), "healthy": health}
    except (OSError, KeyError, TypeError, ValueError, AttributeError):
        return unknown


def alb_data_health():
    # Origin alias from docs/ESA接入与回退.md. Keep the public Host and TLS SNI.
    origin = "alb-ye7v5lyu4w9nczbrsh.us-east-1.alb.aliyuncsslbintl.com"
    result = {"observedAt": datetime.now(timezone.utc).isoformat(), "healthy": None}
    try:
        response = subprocess.run(
            ["/usr/bin/curl", "-q", "--silent", "--head", "--output", "/dev/null",
             "--noproxy", "*", "--max-time", "5", "--connect-to",
             "www.cheerfulmusic.com:443:" + origin + ":443", "--write-out",
             "%{http_code} %{redirect_url}", "https://www.cheerfulmusic.com/"],
            capture_output=True, text=True, timeout=6)
        if response.returncode == 0:
            result["healthy"] = response.stdout in ("301 https://cheerfulmusic.com/", "308 https://cheerfulmusic.com/")
    except (OSError, subprocess.TimeoutExpired):
        pass
    return result


def cdn_health():
    opener = build_opener(NoRedirect())
    headers = {"Range": "bytes=0-1", "Accept-Encoding": "identity"}
    result = {"observedAt": datetime.now(timezone.utc).isoformat(), "healthy": None}
    try:
        try:
            with opener.open(Request(SONG, headers=headers), timeout=3):
                return result
        except HTTPError as redirect:
            with redirect:
                if redirect.code >= 500:
                    result["healthy"] = False
                    return result
                if redirect.code not in (301, 302, 303, 307, 308):
                    return result
                url = redirect.headers.get("Location", "")
        target = urlsplit(url)
        if target.scheme != "https" or target.netloc != "media.cheerfulmusic.com":
            return result
        with opener.open(Request(url, headers=headers), timeout=3) as reply:
            result["healthy"] = (reply.status == 206
                                 and reply.headers.get_content_type() == "audio/mpeg"
                                 and bool(re.fullmatch(r"bytes 0-1/[1-9][0-9]*", reply.headers.get("Content-Range", "")))
                                 and len(reply.read(2)) == 2)
    except HTTPError as failure:
        if failure.code >= 500:
            result["healthy"] = False
        failure.close()
    except (OSError, URLError, ValueError, HTTPException):
        pass
    return result


def refresh_edge(receipt_path) -> dict:
    global _last, _sample
    with _lock:
        if time.monotonic() - _last >= 120:
            _sample = {"cdn": cdn_health(), "albData": alb_data_health()}
            _last = time.monotonic()
        return {"alb": alb_health(receipt_path), **{key: dict(val) for key, val in _sample.items()}}
