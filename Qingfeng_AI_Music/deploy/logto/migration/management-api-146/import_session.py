"""Prepare, dispatch, recover and verify a reviewed Logto import using the original coordinator."""

import os
import re
import sqlite3
import stat
import time
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path

from management146 import Management146
from pinned_transport import PinnedManagementClient
from private_source import SOURCE, PrivateSnapshot, require, sha
from receipt_witness import ReceiptWitness

# private_source adds the sibling coordinator directory for a standalone installation.
# isort: split
from coordinator import Coordinator, exclusive

RELEASE_INDEX = (
    "sha256:d5e208ce705cbcf7c79ddba421216eb65413d0b0531aa658fb22a4ba659be983"
)


@dataclass(frozen=True)
class PinnedTarget:
    target_ref: str
    address: str
    port: int
    ca_file: str
    leaf_sha256: str


def private_store(directory, name):
    """The caller supplies an existing access-controlled operator directory."""
    path = directory / name
    try:
        fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    except FileExistsError:
        pass
    else:
        os.close(fd)
    s = path.lstat()
    require(
        stat.S_ISREG(s.st_mode) and s.st_nlink == 1 and path.resolve() == path,
        "UNSAFE_PRIVATE_STORE",
    )
    if os.name != "nt":
        require(
            s.st_uid == os.geteuid() and not (s.st_mode & 0o077),
            "PRIVATE_STORE_PERMISSIONS",
        )
    return path


class WindowLedger:
    """An observed gap/replaced epoch is terminal for that approved manifest, across restarts."""

    def __init__(self, path, manifest_pin, epoch):
        require(
            isinstance(epoch, str) and re.fullmatch("[a-f0-9]{64}", epoch),
            "INVALID_WINDOW_ID",
        )
        self.pin, self.epoch = manifest_pin, epoch
        self.db = sqlite3.connect(path)
        self.db.execute("PRAGMA synchronous=FULL")
        with self.db:
            self.db.execute(
                "CREATE TABLE IF NOT EXISTS windows(pin TEXT PRIMARY KEY, epoch TEXT NOT NULL UNIQUE, lost INTEGER NOT NULL)"
            )
            self.db.execute(
                "INSERT OR IGNORE INTO windows VALUES(?,?,0)", (manifest_pin, epoch)
            )
        found = self.db.execute(
            "SELECT epoch,lost FROM windows WHERE pin=?", (manifest_pin,)
        ).fetchone()
        if found != (epoch, 0):
            if found:
                with self.db:
                    self.db.execute(
                        "UPDATE windows SET lost=1 WHERE pin=?", (manifest_pin,)
                    )
            self.db.close()
            raise ValueError("WINDOW_REPLACED_OR_PREVIOUSLY_LOST")

    def verify(self, verify_attestation):
        found = self.db.execute(
            "SELECT epoch,lost FROM windows WHERE pin=?", (self.pin,)
        ).fetchone()
        if found != (self.epoch, 0):
            return False
        try:
            valid = verify_attestation() is True
        except Exception:
            valid = False
        if not valid:
            with self.db:
                self.db.execute("UPDATE windows SET lost=1 WHERE pin=?", (self.pin,))
            return False
        return self.db.execute(
            "SELECT epoch,lost FROM windows WHERE pin=?", (self.pin,)
        ).fetchone() == (self.epoch, 0)

    def close(self):
        self.db.close()


class ImportSession:
    def __init__(self, coordinator, adapter, manifest):
        self.coordinator = coordinator
        self.adapter = adapter
        self.manifest = manifest
        self.run = manifest["run_id"]

    def status(self):
        return self.coordinator.report(self.run)

    def advance(self, max_jobs=25):
        self.adapter._bound(self.manifest)
        return self.coordinator.advance(self.run, self.adapter, max_jobs)

    def resume_confirmed(self, subject):
        """Recover just an independently acknowledged prefix. A pending attempt stays uncertain."""
        with exclusive(self.coordinator.path):
            self.adapter._bound(self.manifest)
            found = self.coordinator.db.execute(
                "SELECT j.status,j.intent FROM jobs j WHERE run=? AND subject=?",
                (self.run, subject),
            ).fetchone()
            require(found is not None, "UNKNOWN_STAGED_SUBJECT")
            if found["status"] == "DONE":
                return "DONE"
            require(found["status"] in ("INTENT", "UNCERTAIN"), "NO_PENDING_JOB")
            r = dict(self.adapter.source.items[subject].public)
            try:
                self.adapter.resume_created(r, self.manifest, found["intent"])
            except Exception:
                return "UNCERTAIN"
        return self.coordinator.step(self.run, subject, self.adapter)

    def verify(
        self,
        *,
        before_bindings,
        after_bindings,
        approved_extra_subjects,
        independent_control_counts,
    ):
        return self.coordinator.verify_preserved(
            self.run,
            self.adapter,
            before_bindings,
            after_bindings,
            approved_extra_subjects,
            independent_control_counts,
        )


@contextmanager
def open_import(
    *,
    private_directory,
    approved_manifest,
    independent_manifest_pin,
    encrypted_stream,
    expected_ciphertext_sha256,
    verified_decoder,
    target,
    approved_window_id,
    verify_window_proof,
    read_token,
    write_token,
    max_users=100000,
    page_size=75,
):
    """verify_window_proof must independently authenticate an intact, continuous source/target
    window and return its current claims. Its authority and keys are owned by the operator,
    independently of the input stream, import profile, SQL journals and this process.
    """
    m = approved_manifest
    require(
        sha(m) == independent_manifest_pin
        and m["issuer"] == SOURCE
        and m["target_ref"] == target.target_ref,
        "UNTRUSTED_MANIFEST_OR_TARGET",
    )
    require(
        all(
            callable(x)
            for x in (verified_decoder, verify_window_proof, read_token, write_token)
        ),
        "OPERATOR_CAPABILITY_MISSING",
    )
    directory = Path(private_directory).absolute()
    require(
        directory.is_dir() and directory.resolve() == directory,
        "UNSAFE_PRIVATE_DIRECTORY",
    )
    if os.name != "nt":
        perms = directory.stat()
        require(
            perms.st_uid == os.geteuid() and not (perms.st_mode & 0o077),
            "PRIVATE_DIRECTORY_PERMISSIONS",
        )
    # These are verifiable claims, not caller-chosen approval booleans. A false or missing
    # field, an expired proof, or a gap closed under a different epoch prevents dispatch.
    required = {
        "issuer": SOURCE,
        "tenant": m["tenant"],
        "source_watermark": m["watermark"],
        "target_ref": target.target_ref,
        "target_address": target.address,
        "target_port": target.port,
        "leaf_sha256": target.leaf_sha256,
        "window_id": approved_window_id,
        "release_index_sha256": RELEASE_INDEX,
        "freeze_evidence": m["freeze_evidence"],
        "ciphertext_sha256": expected_ciphertext_sha256,
        "manifest_sha256": independent_manifest_pin,
    }

    def attest():
        proof = verify_window_proof()
        return (
            isinstance(proof, dict)
            and all(proof.get(k) == v for k, v in required.items())
            and proof.get("exclusive_source_target_window") is True
            and type(proof.get("issued_at")) in (int, float)
            and type(proof.get("expires_at")) in (int, float)
            and proof["issued_at"] <= time.time() < proof["expires_at"]
        )

    journal_path = private_store(directory, "dispatch.sqlite")
    ledger = WindowLedger(journal_path, independent_manifest_pin, approved_window_id)

    def frozen(manifest, artifact):
        return (
            sha(manifest) == independent_manifest_pin
            and artifact == expected_ciphertext_sha256
            and ledger.verify(attest)
        )

    coord = witness = None
    try:
        require(frozen(m, expected_ciphertext_sha256), "MISSING_OR_STALE_FROZEN_WINDOW")
        source = PrivateSnapshot.from_sealed(
            encrypted_stream,
            expected_ciphertext_sha256=expected_ciphertext_sha256,
            verified_decoder=verified_decoder,
            issuer=SOURCE,
            tenant=m["tenant"],
            watermark=m["watermark"],
            maximum=max_users,
        )

        def client(tokens):
            return PinnedManagementClient(
                issuer=SOURCE,
                address=target.address,
                port=target.port,
                ca_file=target.ca_file,
                leaf_sha256=target.leaf_sha256,
                token_reader=tokens,
            )

        # No network call/payload dispatch occurs during ingestion.
        reader = client(read_token)
        writer = client(write_token)
        coord = Coordinator(private_store(directory, "coordinator.sqlite"))
        coord.begin(m, independent_manifest_pin)
        records = source.records()
        start = 0
        require(m["population_count"] == len(records), "SOURCE_POPULATION_COUNT")
        for n, page in enumerate(m["pages"]):
            end = start + page["count"]
            coord.ingest_page(
                m["run_id"],
                n,
                m["watermark"],
                page["cursor"],
                page["next_cursor"],
                records[start:end],
            )
            start = end
        coord.seal(m["run_id"])
        witness = ReceiptWitness(journal_path, writer, frozen)
        api = Management146(
            reader,
            witness,
            source,
            m,
            independent_manifest_pin,
            page_size=page_size,
            max_users=max_users,
        )
        yield ImportSession(coord, api, m)
    finally:
        if witness:
            witness.close()
        if coord:
            coord.close()
        ledger.close()
