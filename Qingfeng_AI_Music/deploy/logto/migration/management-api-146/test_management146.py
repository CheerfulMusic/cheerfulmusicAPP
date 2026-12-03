"""Portable, offline checks; every identifier, credential-shaped value and journal is disposable."""

import hashlib
import io
import json
import secrets
import tempfile
import unittest
from contextlib import contextmanager
from pathlib import Path

from import_session import WindowLedger
from pinned_transport import PinnedManagementClient
from private_source import SOURCE, PrivateSnapshot, sha, valid_id
from receipt_witness import ReceiptWitness


def row(*, factors=(), life="ACTIVE"):
    return {
        "id": secrets.token_hex(10),
        "revision": "1",
        "lifecycle": life,
        "aliases": {
            "username": secrets.token_hex(10),
            "primaryEmail": None,
            "primaryPhone": None,
        },
        "password": {
            "algorithm": "Bcrypt",
            "digest": "$2b$06$" + secrets.token_hex(27)[:53],
        },
        "verifiedContactAliases": [],
        "factors": list(factors),
        "recoveryHistoryComplete": True,
        "unsupportedIdentities": False,
    }


def load(*rows):
    return PrivateSnapshot(
        io.StringIO("".join(json.dumps(x) + "\n" for x in rows)),
        issuer=SOURCE,
        tenant="fixture",
        watermark="1",
        artifact_ref=secrets.token_hex(32),
    )


class SourceTests(unittest.TestCase):
    def test_public_record_excludes_private_fields(self):
        item = row()
        source = load(item)
        record = source.records()[0]
        encoded = json.dumps(record)
        self.assertNotIn(item["password"]["digest"], encoded)
        self.assertNotIn(item["aliases"]["username"], encoded)
        self.assertEqual(source.resolve(record).subject, item["id"])

    def test_missing_any_identifier_field_is_not_treated_as_empty(self):
        for key in ("username", "primaryEmail", "primaryPhone"):
            item = row()
            del item["aliases"][key]
            with self.assertRaisesRegex(ValueError, "UNSUPPORTED_ALIAS_FIELDS"):
                load(item)
        item = row()
        s = load(item)
        self.assertEqual(
            s.resolve(s.records()[0]).account["username"], item["aliases"]["username"]
        )

    def test_only_proven_contact_passwordless_identity_is_dispatchable(self):
        item = row()
        item["password"] = {"state": "NONE_VERIFIED"}
        source = load(item)
        with self.assertRaises(ValueError):
            source.resolve(source.records()[0])
        item["aliases"]["primaryEmail"] = secrets.token_hex(7) + "@example.invalid"
        source = load(item)
        with self.assertRaises(ValueError):
            source.resolve(source.records()[0])
        item["verifiedContactAliases"] = ["primaryEmail"]
        source = load(item)
        body = source.resolve(source.records()[0]).account
        self.assertNotIn("passwordDigest", body)
        self.assertNotIn("passwordAlgorithm", body)
        item["unsupportedIdentities"] = True
        source = load(item)
        with self.assertRaises(ValueError):
            source.resolve(source.records()[0])
        item["unsupportedIdentities"] = False
        item["password"] = {"state": "UNKNOWN"}
        source = load(item)
        with self.assertRaises(ValueError):
            source.resolve(source.records()[0])
        del item["password"]
        with self.assertRaisesRegex(ValueError, "PRIVATE_DECODER_CONTRACT"):
            load(item)

    def test_explicit_e164_marker_normalized_preserving_international_digits(self):
        item = row()
        digits = "120255501" + str(secrets.randbelow(100)).zfill(2)
        item["aliases"] = {
            "username": None,
            "primaryEmail": None,
            "primaryPhone": "+" + digits,
        }
        item["verifiedContactAliases"] = ["primaryPhone"]
        item["password"] = {"state": "NONE_VERIFIED"}
        source = load(item)
        self.assertEqual(
            source.resolve(source.records()[0]).account["primaryPhone"], digits
        )
        other = row()
        other["aliases"]["primaryPhone"] = digits
        other["verifiedContactAliases"] = ["primaryPhone"]
        with self.assertRaisesRegex(ValueError, "DUPLICATE_SOURCE_ALIAS"):
            load(item, other)

    def test_unknown_vendor_fields_rejected(self):
        item = row()
        item["unrecognized"] = None
        with self.assertRaisesRegex(ValueError, "PRIVATE_DECODER_CONTRACT"):
            load(item)

    def test_unsupported_credential_or_identity_held(self):
        for field in ("password", "unsupportedIdentities"):
            item = row()
            item[field] = (
                {"algorithm": "unknown", "digest": "opaque"}
                if field == "password"
                else True
            )
            source = load(item)
            with self.assertRaisesRegex(ValueError, "PRIVATE_RECORD_NOT_APPROVED"):
                source.resolve(source.records()[0])

    def test_duplicate_subject_and_equivalent_alias_rejected(self):
        first = row()
        other = row()
        other["aliases"]["username"] = first["aliases"]["username"].upper()
        with self.assertRaisesRegex(ValueError, "DUPLICATE_SOURCE_ALIAS"):
            load(first, other)
        with self.assertRaisesRegex(ValueError, "DUPLICATE_ORIGINAL_ID"):
            load(first, first)

    def test_unsafe_ids_rejected(self):
        for value in (
            ".",
            "..",
            "user/child",
            "user%2Fchild",
            "x?y",
            "x#y",
            "x\\y",
            "a" * 129,
        ):
            with self.subTest(value=value):
                self.assertFalse(valid_id(value))

    def test_disabled_never_resolves(self):
        s = load(row(life="DISABLED"))
        with self.assertRaisesRegex(ValueError, "PRIVATE_RECORD_NOT_APPROVED"):
            s.resolve(s.records()[0])

    def test_unknown_or_consumed_codes_never_resolve(self):
        candidates = [{"code": secrets.token_hex(5), "usedAt": None} for _ in range(10)]
        factors = [
            {"type": "Totp", "secret": "A" * 32},
            {"type": "BackupCode", "codes": candidates},
        ]
        for cause in (
            "already_used",
            "missing_status",
            "incomplete_export",
            "fewer_codes",
        ):
            rec = json.loads(json.dumps(row(factors=factors)))
            if cause == "already_used":
                rec["factors"][1]["codes"][0]["usedAt"] = "used"
            if cause == "missing_status":
                rec["factors"][1]["codes"][0].pop("usedAt")
            if cause == "incomplete_export":
                rec["recoveryHistoryComplete"] = False
            if cause == "fewer_codes":
                rec["factors"][1]["codes"].pop()
            s = load(rec)
            self.assertEqual(s.records()[0]["recovery_semantics"], "UNPROVEN")
            with self.assertRaises(ValueError):
                s.resolve(s.records()[0])

    def test_ciphertext_pin_before_decoder_and_authenticated_end(self):
        called = []

        @contextmanager
        def decoder(blob):
            called.append(True)
            yield io.StringIO(json.dumps(row()) + "\n")
            raise ValueError("DECODER_FINAL_AUTHENTICATION")

        buf = secrets.token_bytes(32)
        kw = dict(
            issuer=SOURCE, tenant="fixture", watermark="1", verified_decoder=decoder
        )
        with self.assertRaisesRegex(ValueError, "SEALED_ARTIFACT_MISMATCH"):
            PrivateSnapshot.from_sealed(
                io.BytesIO(buf), expected_ciphertext_sha256="0" * 64, **kw
            )
        self.assertEqual(called, [])
        with self.assertRaisesRegex(ValueError, "DECODER_FINAL_AUTHENTICATION"):
            PrivateSnapshot.from_sealed(
                io.BytesIO(buf),
                expected_ciphertext_sha256=hashlib.sha256(buf).hexdigest(),
                **kw,
            )

    def test_duplicate_json_keys_and_truncated_exports_rejected(self):
        kw = dict(issuer=SOURCE, tenant="fixture", watermark="1", artifact_ref="1" * 64)
        with self.assertRaisesRegex(ValueError, "PRIVATE_FORMAT"):
            PrivateSnapshot(io.BytesIO(b'{"a":1,"a":2}'), **kw)
        with self.assertRaisesRegex(ValueError, "PRIVATE_LIMIT"):
            PrivateSnapshot(io.StringIO(json.dumps(row()) + "\n"), maximum=0, **kw)

    def test_record_handle_mismatch(self):
        o = load(row())
        r = o.records()[0]
        r["payload_handle"] = "other"
        with self.assertRaisesRegex(ValueError, "PRIVATE_RECORD_NOT_APPROVED"):
            o.resolve(r)


class TransportTests(unittest.TestCase):
    def test_nonproject_endpoints_and_extra_query_never_reach_token(self):
        calls = []
        cli = PinnedManagementClient(
            issuer=SOURCE,
            address="127.0.0.1",
            port=1,
            ca_file=None,
            leaf_sha256="0" * 64,
            token_reader=lambda: calls.append(1),
        )
        for verb, path, kwargs in [
            ("DELETE", "/api/users", {}),
            ("GET", "https://example.invalid/api/users", {}),
            ("GET", "/api/users/%2e%2e", {}),
            ("GET", "/api/users/abc?includePasswordHash=true", {}),
            (
                "GET",
                "/api/users",
                dict(
                    params={"page": 1, "page_size": 10, "includePasswordHash": "true"}
                ),
            ),
            ("POST", "/api/users", dict(json={"password": secrets.token_urlsafe(12)})),
        ]:
            with self.assertRaises(ValueError):
                cli(verb, path, **kwargs)
        self.assertEqual(calls, [])

    def test_wrong_issuer_refused(self):
        with self.assertRaises(ValueError):
            PinnedManagementClient(
                issuer="https://example.invalid/oidc",
                address="127.0.0.1",
                port=1,
                ca_file=None,
                leaf_sha256="0" * 64,
                token_reader=lambda: None,
            )

    def test_uncertain_dispatch_never_replayed_across_witness_restart(self):
        calls = []
        rowid = secrets.token_hex(7)
        pin = sha({"run": 1})

        def lost(*args, **kwargs):
            calls.append(1)
            raise TimeoutError()

        with tempfile.TemporaryDirectory() as folder:
            p = Path(folder) / "witness"
            args = dict(
                manifest={"run": 1},
                artifact="x",
                pin=pin,
                intent="y",
                subject=rowid,
                record_digest="r",
                stage="create",
                path="/api/users",
                body={"id": rowid},
            )
            a = ReceiptWitness(p, lost, lambda *a: True)
            with self.assertRaisesRegex(RuntimeError, "UNCERTAIN"):
                a.dispatch(**args)
            a.close()
            b = ReceiptWitness(p, lost, lambda *a: True)
            with self.assertRaisesRegex(ValueError, "DUPLICATE_OR_PENDING"):
                b.dispatch(**args)
            self.assertEqual(calls, [1])
            b.close()

    def test_frozen_witness_rejects_before_dispatch(self):
        with tempfile.TemporaryDirectory() as folder:
            w = ReceiptWitness(Path(folder) / "w", lambda *a: None, lambda *a: False)
            with self.assertRaisesRegex(ValueError, "PHYSICAL_WINDOW_CLOSED"):
                w.dispatch(
                    manifest={},
                    pin=sha({}),
                    artifact="x",
                    intent="a",
                    subject="one",
                    record_digest="r",
                    stage="create",
                    path="/api/users",
                    body={"id": "one"},
                )
            self.assertEqual(
                w.db.execute("SELECT COUNT(*) FROM dispatch").fetchone()[0], 0
            )
            w.close()


class WindowTests(unittest.TestCase):
    def test_lost_window_cannot_be_reopened_after_restart(self):
        with tempfile.TemporaryDirectory() as folder:
            p = Path(folder) / "journal"
            pin, epoch = (secrets.token_hex(32) for _ in range(2))
            w = WindowLedger(p, pin, epoch)
            self.assertTrue(w.verify(lambda: True))
            self.assertFalse(w.verify(lambda: False))
            w.close()
            with self.assertRaisesRegex(ValueError, "PREVIOUSLY_LOST"):
                WindowLedger(p, pin, epoch)

    def test_swapped_epoch_latches_old_manifest_and_old_epoch_not_reused(self):
        with tempfile.TemporaryDirectory() as folder:
            p = Path(folder) / "journal"
            pin, epoch = (secrets.token_hex(32) for _ in range(2))
            WindowLedger(p, pin, epoch).close()
            with self.assertRaisesRegex(ValueError, "WINDOW_REPLACED"):
                WindowLedger(p, pin, secrets.token_hex(32))
            with self.assertRaisesRegex(ValueError, "PREVIOUSLY_LOST"):
                WindowLedger(p, pin, epoch)
            with self.assertRaisesRegex(ValueError, "WINDOW_REPLACED"):
                WindowLedger(p, secrets.token_hex(32), epoch)

    def test_same_continuously_valid_epoch_can_reopen(self):
        with tempfile.TemporaryDirectory() as folder:
            p = Path(folder) / "journal"
            pin, epoch = (secrets.token_hex(32) for _ in range(2))
            WindowLedger(p, pin, epoch).close()
            w = WindowLedger(p, pin, epoch)
            self.assertTrue(w.verify(lambda: True))
            w.close()


if __name__ == "__main__":
    unittest.main()
