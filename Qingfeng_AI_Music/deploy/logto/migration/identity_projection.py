"""Read ID-only source and target projections for a same-issuer migration."""

import csv
import hashlib
import re

SOURCE = "https://auth.cheerfulmusic.com/oidc"


HASH = re.compile(r"[0-9a-f]{64}")


CREATOR = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")


TABLES = {"creator_oidc_identity", "creator_phone_binding"}


def fail_unless(ok, message):
    if not ok:
        raise ValueError(message)


def rows(stream, fields):
    reader = csv.reader(stream, strict=True)
    fail_unless(
        next(reader, None) == fields, "CSV header does not match the ID-only projection"
    )
    for row in reader:
        fail_unless(
            len(row) == len(fields) and all(row), "missing or unexpected CSV cell"
        )
        yield row


def valid_id(value):
    return (
        0 < len(value) <= 255
        and value == value.strip()
        and all(ord(c) >= 32 and ord(c) != 127 for c in value)
    )


def subjects(stream):
    ids = set()
    for (sub,) in rows(stream, ["subject"]):
        fail_unless(
            valid_id(sub) and sub not in ids, "invalid or duplicate provider subject"
        )
        ids.add(sub)
    return ids


def digest(issuer, sub):
    return hashlib.sha256((issuer + "\0" + sub).encode("utf-8")).hexdigest()
