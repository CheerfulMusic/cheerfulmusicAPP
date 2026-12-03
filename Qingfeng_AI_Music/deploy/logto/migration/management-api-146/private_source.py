"""Boundary between a reviewed decrypting decoder and the published coordinator contract."""

import base64
import hashlib
import hmac
import json
import re
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path
from types import MappingProxyType

sys.path.insert(
    0, str(Path(__file__).resolve().parent.parent / "batch-import-coordinator")
)
from coordinator import SOURCE, sha, validate_record


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def unique_keys(pairs):
    out = {}
    for key, value in pairs:
        require(key not in out, "DUPLICATE_PRIVATE_FIELD")
        out[key] = value
    return out


def valid_id(value):
    return (
        isinstance(value, str)
        and value not in (".", "..")
        and re.fullmatch(r"[A-Za-z0-9_+.:=@|-]{1,128}", value) is not None
    )


def aliases(fields):
    values = {}
    for key in ("username", "primaryEmail", "primaryPhone"):
        value = fields.get(key)
        if value is None:
            continue
        require(
            isinstance(value, str)
            and value == value.strip()
            and 0 < len(value) <= 254
            and all(ord(c) >= 32 and ord(c) != 127 for c in value),
            "INVALID_ALIAS",
        )
        if key == "primaryPhone":
            require(re.fullmatch(r"\+?[1-9][0-9]{5,14}", value), "UNSUPPORTED_PHONE")
            value = value.lstrip("+")
        if key == "primaryEmail":
            require(
                value.count("@") == 1 and not any(c.isspace() for c in value),
                "INVALID_EMAIL",
            )
        values[key] = value.casefold()
    return values


def supported_password(algo, digest):
    if not isinstance(digest, str) or len(digest) > 400:
        return False
    if algo == "Bcrypt":
        return bool(
            re.fullmatch(r"\$2[aby]\$(0[4-9]|1[0-5])\$[./A-Za-z0-9]{53}", digest)
        )
    if algo == "Argon2i":
        m = re.fullmatch(
            r"\$argon2i\$v=19\$m=(\d+),t=(\d+),p=(\d+)\$([A-Za-z0-9+/]+)\$([A-Za-z0-9+/]+)",
            digest,
        )
        if not m or not (
            8 <= int(m[1]) <= 262144 and 1 <= int(m[2]) <= 12 and 1 <= int(m[3]) <= 16
        ):
            return False
        try:
            return (
                8 <= len(base64.b64decode(m[4] + "===", validate=False)) <= 128
                and 16 <= len(base64.b64decode(m[5] + "===", validate=False)) <= 128
            )
        except (ValueError, TypeError):
            return False
    return False


@dataclass(frozen=True, repr=False)
class Material:
    subject: str
    public: object
    account: object
    totp: str | None
    fresh_codes: tuple
    reason: str | None

    def __repr__(self):
        return "<private migration material>"


def decode_private(row, handle, evidence):
    required = {
        "id",
        "revision",
        "lifecycle",
        "aliases",
        "password",
        "verifiedContactAliases",
        "factors",
        "recoveryHistoryComplete",
        "unsupportedIdentities",
    }
    require(isinstance(row, dict) and set(row) == required, "PRIVATE_DECODER_CONTRACT")
    sub = row["id"]
    require(valid_id(sub), "INVALID_ORIGINAL_ID")
    require(
        row["lifecycle"] in ("ACTIVE", "DISABLED", "DELETED")
        and isinstance(row["revision"], str)
        and 0 < len(row["revision"]) <= 128,
        "PRIVATE_REVISION_OR_STATE",
    )
    aa = row["aliases"]
    require(
        isinstance(aa, dict)
        and set(aa) == {"username", "primaryEmail", "primaryPhone"},
        "UNSUPPORTED_ALIAS_FIELDS",
    )
    canonical = aliases(aa)
    contacts = {key for key in ("primaryEmail", "primaryPhone") if key in canonical}
    verified = row["verifiedContactAliases"]
    require(
        isinstance(verified, list)
        and all(
            isinstance(k, str) and k in ("primaryEmail", "primaryPhone")
            for k in verified
        )
        and len(verified) == len(set(verified)),
        "INVALID_CONTACT_VERIFICATION_EVIDENCE",
    )
    contacts_ok = set(verified) == contacts
    pw = row["password"]
    require(
        isinstance(pw, dict)
        and (set(pw) == {"algorithm", "digest"} or set(pw) == {"state"}),
        "PRIVATE_CREDENTIAL_FIELDS",
    )
    digest_present = "algorithm" in pw
    if digest_present:
        pw_ok = (
            supported_password(pw["algorithm"], pw["digest"])
            and bool(canonical)
            and contacts_ok
        )
    else:
        pw_ok = pw["state"] == "NONE_VERIFIED" and bool(contacts) and contacts_ok
    require(
        type(row["recoveryHistoryComplete"]) is bool
        and type(row["unsupportedIdentities"]) is bool
        and isinstance(row["factors"], list),
        "PRIVATE_FACTOR_CONTRACT",
    )
    totp = None
    codes = ()
    mfa_ok = not row["unsupportedIdentities"]
    recovery_ok = row["recoveryHistoryComplete"]
    found = set()
    for factor in row["factors"]:
        require(
            isinstance(factor, dict) and isinstance(factor.get("type"), str),
            "INVALID_FACTOR",
        )
        typ = factor["type"]
        if typ in found:
            mfa_ok = False
        found.add(typ)
        if typ == "Totp" and set(factor) == {"type", "secret"}:
            secret = factor["secret"]
            try:
                valid = (
                    isinstance(secret, str)
                    and 16 <= len(secret) <= 32
                    and base64.b32encode(base64.b32decode(secret)).decode() == secret
                )
            except (ValueError, TypeError):
                valid = False
            if valid:
                totp = secret
            else:
                mfa_ok = False
        elif typ == "BackupCode" and set(factor) == {"type", "codes"}:
            entries = factor["codes"]
            valid = (
                isinstance(entries, list)
                and len(entries) == 10
                and all(
                    isinstance(c, dict)
                    and set(c) == {"code", "usedAt"}
                    and isinstance(c["code"], str)
                    and re.fullmatch(r"[0-9a-fA-F]{10}", c["code"])
                    and c["usedAt"] is None
                    for c in entries
                )
            )
            if valid:
                codes = tuple(c["code"] for c in entries)
                valid = len({v.casefold() for v in codes}) == 10
            recovery_ok = recovery_ok and valid
        else:
            mfa_ok = False
    if "BackupCode" in found and not totp:
        mfa_ok = False
    ids = dict(id=sub, **{k: v for k, v in aa.items() if v is not None})
    # The v1.46 management schema accepts digits only; normalize an explicit E.164 '+'.
    if "primaryPhone" in canonical:
        ids["primaryPhone"] = canonical["primaryPhone"]
    if pw_ok and digest_present:
        ids.update(passwordAlgorithm=pw["algorithm"], passwordDigest=pw["digest"])
    p = dict(
        subject=sub,
        revision=row["revision"],
        lifecycle=row["lifecycle"],
        evidence_ref=evidence,
        payload_handle=handle,
        credential_semantics="VERIFIED" if pw_ok else "UNPROVEN",
        mfa_semantics=("TRANSFER_VERIFIED" if found else "NONE_VERIFIED")
        if mfa_ok
        else "UNPROVEN",
        recovery_semantics=(
            "USED_STATE_PRESERVED_VERIFIED"
            if "BackupCode" in found
            else "NONE_VERIFIED"
        )
        if recovery_ok
        else "UNPROVEN",
    )
    validate_record(p)
    return Material(
        sub,
        MappingProxyType(p),
        MappingProxyType(ids),
        totp,
        codes,
        None
        if pw_ok and mfa_ok and recovery_ok and row["lifecycle"] == "ACTIVE"
        else "HELD_SOURCE",
    )


class PrivateSnapshot:
    """Read an already-authenticated, frozen private stream exactly once; never infer vendor fields."""

    def __init__(
        self, stream, *, issuer, tenant, watermark, artifact_ref, maximum=100000
    ):
        require(
            issuer == SOURCE
            and isinstance(artifact_ref, str)
            and re.fullmatch("[a-f0-9]{64}", artifact_ref),
            "UNVERIFIED_SOURCE_BOUNDARY",
        )
        self.tenant, self.watermark, self.artifact = tenant, watermark, artifact_ref
        self.items = {}
        self.handles = {}
        seen_alias = set()
        for n in range(maximum + 1):
            line = stream.readline(32769)
            if not line:
                break
            require(n < maximum and len(line) <= 32768, "PRIVATE_LIMIT")
            try:
                row = json.loads(line, object_pairs_hook=unique_keys)
            except (ValueError, UnicodeError, TypeError):
                raise ValueError("PRIVATE_FORMAT") from None
            handle = "slot-" + str(n)
            evidence = sha(
                {
                    "sealedArtifact": artifact_ref,
                    "slot": n,
                    "tenant": tenant,
                    "watermark": watermark,
                }
            )
            item = decode_private(row, handle, evidence)
            require(item.subject not in self.items, "DUPLICATE_ORIGINAL_ID")
            keys = set(aliases(item.account).items())
            require(not (keys & seen_alias), "DUPLICATE_SOURCE_ALIAS")
            seen_alias.update(keys)
            self.items[item.subject] = item
            self.handles[handle] = item

    def records(self):
        return [dict(x.public) for x in self.items.values()]

    def resolve(self, record):
        item = self.handles.get(record.get("payload_handle"))
        require(
            item is not None and dict(item.public) == record and not item.reason,
            "PRIVATE_RECORD_NOT_APPROVED",
        )
        return item

    @classmethod
    def from_sealed(
        cls,
        encrypted_stream,
        *,
        expected_ciphertext_sha256,
        verified_decoder,
        issuer,
        tenant,
        watermark,
        max_ciphertext_bytes=512 * 1024 * 1024,
        maximum=100000,
    ):
        """Only encrypted bytes may spool to disk. The supplied decoder must authenticate the
        complete archive and map its official schema; its context must fail if authentication
        or full consumption fails. A partial digest/unverified source document is insufficient.
        """
        require(
            isinstance(expected_ciphertext_sha256, str)
            and re.fullmatch("[a-f0-9]{64}", expected_ciphertext_sha256)
            and 0 < max_ciphertext_bytes <= 16 * 1024**3,
            "INVALID_SEALED_ARTIFACT",
        )
        with tempfile.SpooledTemporaryFile(
            max_size=1024 * 1024, mode="w+b"
        ) as captured:
            digest = hashlib.sha256()
            n = 0
            while True:
                part = encrypted_stream.read(65536)
                if not part:
                    break
                require(isinstance(part, bytes), "EXPECTED_SEALED_BYTES")
                n += len(part)
                require(n <= max_ciphertext_bytes, "SEALED_ARTIFACT_SIZE")
                digest.update(part)
                captured.write(part)
            require(
                n > 0
                and hmac.compare_digest(digest.hexdigest(), expected_ciphertext_sha256),
                "SEALED_ARTIFACT_MISMATCH",
            )
            captured.seek(0)
            with verified_decoder(captured) as records:
                snap = cls(
                    records,
                    issuer=issuer,
                    tenant=tenant,
                    watermark=watermark,
                    artifact_ref=expected_ciphertext_sha256,
                    maximum=maximum,
                )
            return snap
