"""Render one private Redis 6.2 ACL without emitting password digests."""
import argparse
import base64
import hashlib
import os
import re
from pathlib import Path


def single_line(file):
    value = file.read_bytes()
    if value.endswith(b"\n"):
        value = value[:-1]
        if value.endswith(b"\r"):
            value = value[:-1]
    if not value or any(char in value for char in (b"\r", b"\n", b"\0")):
        raise ValueError(f"{file.name} must contain one non-empty value")
    return value


def fingerprint(value):
    return hashlib.sha256(value).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tenant", help="verified Management API host, such as hslzwz.logto.app")
    parser.add_argument("lease_id", help="fresh 32-character lowercase hexadecimal rollout ID")
    parser.add_argument("directory", type=Path, help="private directory containing credential files")
    parser.add_argument("output", type=Path, help="new private ACL file")
    parser.add_argument("--new-registration", action="store_true", help="Include scoped registration policy identities")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-z0-9-]+\.logto\.app", args.tenant):
        parser.error("tenant must be the canonical lower-case Logto Management API host")
    if not re.fullmatch(r"[0-9a-f]{32}", args.lease_id):
        parser.error("lease ID must have 32 lowercase hexadecimal characters")

    client_id = single_line(args.directory / "cloud-client-id")
    secret = single_line(args.directory / "cloud-client-secret")
    basic = base64.b64encode(client_id + b":" + secret)
    values = {
        "TENANT_HASH": fingerprint(args.tenant.encode()),
        "CREDENTIAL_HASH": fingerprint(basic),
        "LEASE_ID": args.lease_id,
    }
    names = ["a", "b", "lease-a", "lease-b", "lease-operator"]
    template_path = Path(__file__).with_name("users.acl.template")
    template = template_path.read_text()
    if args.new_registration:
        names.extend(("registration-read-a", "registration-read-b", "registration-operator"))
        registration = template_path.with_name("users.registration.acl.template").read_text()
        template = template.rstrip("\n") + "\n" + registration
    used = set()
    for name in names:
        value = single_line(args.directory / f"{name}.password")
        if not re.fullmatch(rb"[0-9a-f]{64}", value) or value in used:
            parser.error("each ACL user requires its own 64-character random lowercase hexadecimal password")
        used.add(value)
        values[name.upper().replace("-", "_") + "_SHA256"] = fingerprint(value)

    placeholder = r"\b(?:" + "|".join(map(re.escape, values)) + r")\b"
    with os.fdopen(os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as output:
        output.write(re.sub(placeholder, lambda match: values[match.group()], template))


if __name__ == "__main__":
    main()
