"""Restricted Management API transport for an independently approved physical OSS target."""

import hashlib
import hmac
import http.client
import ipaddress
import json
import re
import socket
import ssl
from urllib.parse import quote, unquote, urlencode, urlsplit

from private_source import SOURCE, require, valid_id


class Response:
    __slots__ = ("status_code", "headers", "_body")

    def __init__(self, status, headers, body):
        self.status_code = status
        self.headers = {"Total-Number": headers.get("Total-Number", "")}
        self._body = body

    def json(self):
        try:
            return json.loads(self._body)
        except (ValueError, UnicodeError):
            raise ValueError("NON_JSON_MANAGEMENT_RESPONSE") from None


class PinnedManagementClient:
    """One physical IP per approved certificate + issuer, no DNS, proxies, redirects or retries."""

    def __init__(
        self, *, issuer, address, port, ca_file, leaf_sha256, token_reader, timeout=8
    ):
        require(
            issuer == SOURCE
            and type(port) is int
            and 1 <= port <= 65535
            and 0 < timeout <= 30,
            "UNAPPROVED_MANAGEMENT_BOUNDARY",
        )
        self.host = urlsplit(issuer).hostname
        peer = ipaddress.ip_address(address)
        approved = [
            ipaddress.ip_network(n)
            for n in (
                "127.0.0.0/8",
                "10.0.0.0/8",
                "172.16.0.0/12",
                "192.168.0.0/16",
                "::1/128",
                "fc00::/7",
            )
        ]
        require(
            any(peer.version == net.version and peer in net for net in approved),
            "PRIVATE_TARGET_REQUIRED",
        )
        self.address = str(peer)
        require(
            not ipaddress.ip_address(self.address).is_unspecified
            and re.fullmatch("[a-f0-9]{64}", leaf_sha256),
            "INVALID_TARGET_PIN",
        )
        self.port = port
        self.pin = leaf_sha256
        self.read_token = token_reader
        self.timeout = timeout
        self.context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        if ca_file is None:
            self.context.load_default_certs(ssl.Purpose.SERVER_AUTH)
        else:
            self.context.load_verify_locations(cafile=ca_file)
        self.context.minimum_version = ssl.TLSVersion.TLSv1_2

    def __call__(self, method, path, *, params=None, json=None):
        pattern = r"/api/users/([^/?#]+)(/mfa-verifications)?"
        m = re.fullmatch(pattern, path)
        valid_path = path == "/api/users"
        if m:
            decoded = unquote(m[1])
            valid_path = valid_id(decoded) and quote(decoded, safe="") == m[1]
        require(
            valid_path
            and method in ("GET", "POST")
            and (method != "POST" or path == "/api/users" or (m and m[2])),
            "UNSUPPORTED_MANAGEMENT_ROUTE",
        )
        if params is not None:
            require(
                method == "GET"
                and path == "/api/users"
                and set(params) == {"page", "page_size"}
                and all(type(v) is int and v > 0 for v in params.values())
                and params["page_size"] <= 100,
                "UNSUPPORTED_MANAGEMENT_QUERY",
            )
            path = path + "?" + urlencode(params)
        require(
            (method == "GET" and json is None)
            or (method == "POST" and isinstance(json, dict)),
            "UNSUPPORTED_MANAGEMENT_BODY",
        )
        if json is not None:
            if path == "/api/users":
                allowed = {
                    "id",
                    "username",
                    "primaryEmail",
                    "primaryPhone",
                    "passwordAlgorithm",
                    "passwordDigest",
                }
                has_digest = "passwordDigest" in json
                require(
                    "id" in json
                    and json.keys() <= allowed
                    and valid_id(json["id"])
                    and has_digest == ("passwordAlgorithm" in json)
                    and (
                        has_digest
                        or bool(json.get("primaryEmail") or json.get("primaryPhone"))
                    ),
                    "UNSUPPORTED_CREATE_FIELDS",
                )
            else:
                require(
                    (json.get("type") == "Totp" and set(json) == {"type", "secret"})
                    or (
                        json.get("type") == "BackupCode"
                        and set(json) == {"type", "codes"}
                    ),
                    "UNSUPPORTED_FACTOR_FIELDS",
                )
        body = None if json is None else encode_object(json)
        require(body is None or len(body) <= 262144, "MANAGEMENT_REQUEST_LIMIT")
        sock = None
        conn = http.client.HTTPConnection(self.host, 443, timeout=self.timeout)
        conn.set_debuglevel(0)
        try:
            sock = socket.create_connection(
                (self.address, self.port), timeout=self.timeout
            )
            sock.settimeout(self.timeout)
            conn.sock = self.context.wrap_socket(sock, server_hostname=self.host)
            require(
                hmac.compare_digest(
                    hashlib.sha256(conn.sock.getpeercert(binary_form=True)).hexdigest(),
                    self.pin,
                ),
                "UNTRUSTED_TARGET_CERTIFICATE",
            )
            # Read the token only after proving the TLS peer.
            bearer = self.read_token()
            require(
                isinstance(bearer, str)
                and re.fullmatch("[A-Za-z0-9._~+/=-]{1,16384}", bearer),
                "UNAVAILABLE_OPERATOR_TOKEN",
            )
            hdr = {
                "Host": self.host,
                "Authorization": "Bearer " + bearer,
                "Accept": "application/json",
                "Accept-Encoding": "identity",
                "Connection": "close",
            }
            if body is not None:
                hdr["Content-Type"] = "application/json"
            conn.request(method, path, body=body, headers=hdr)
            reply = conn.getresponse()
            require(not 300 <= reply.status < 400, "MANAGEMENT_REDIRECT_REJECTED")
            raw = reply.read(8 * 1024 * 1024 + 1)
            require(len(raw) <= 8 * 1024 * 1024, "MANAGEMENT_RESPONSE_LIMIT")
            return Response(reply.status, reply.headers, raw)
        except (OSError, ssl.SSLError, http.client.HTTPException):
            raise RuntimeError("MANAGEMENT_TRANSPORT_OUTCOME_UNKNOWN") from None
        finally:
            conn.close()
            if sock is not None:
                sock.close()


def encode_object(value):
    try:
        return json.dumps(
            value, separators=(",", ":"), ensure_ascii=False, allow_nan=False
        ).encode("utf8")
    except (TypeError, ValueError, UnicodeError):
        raise ValueError("INVALID_PRIVATE_BODY") from None
