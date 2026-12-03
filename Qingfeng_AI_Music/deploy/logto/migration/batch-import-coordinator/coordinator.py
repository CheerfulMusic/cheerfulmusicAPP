"""Offline batch coordinator. This schema is OUR adapter contract, not a Logto export schema.
No HTTP implementation, secrets, password hashes, MFA seeds or recovery codes belong here.
"""

import contextlib
import csv
import hashlib
import io
import json
import math
import os
import re
import sqlite3
import sys
from pathlib import Path

SOURCE = "https://auth.cheerfulmusic.com/oidc"
FIELDS = {
    "subject",
    "revision",
    "lifecycle",
    "evidence_ref",
    "payload_handle",
    "credential_semantics",
    "mfa_semantics",
    "recovery_semantics",
}


def require(ok, code):
    if not ok:
        raise ValueError(code)


def raw(v):
    return json.dumps(
        v, sort_keys=True, separators=(",", ":"), ensure_ascii=False
    ).encode()


def sha(v):
    return hashlib.sha256(raw(v)).hexdigest()


def safe_text(v):
    return (
        isinstance(v, str)
        and 0 < len(v) <= 255
        and v.strip() == v
        and all(ord(c) >= 32 and ord(c) != 127 for c in v)
    )


def validate_record(r):
    require(set(r) == FIELDS, "NORMALIZED_FIELDS_ONLY")
    require(all(safe_text(r[k]) for k in FIELDS), "INVALID_NORMALIZED_VALUE")
    require(re.fullmatch("[0-9a-f]{64}", r["evidence_ref"]), "EVIDENCE_REFERENCE")
    require(
        r["lifecycle"] in ("ACTIVE", "DISABLED", "DELETED"), "SOURCE_LIFECYCLE_UNKNOWN"
    )
    require(
        r["credential_semantics"] in ("VERIFIED", "UNPROVEN"), "CREDENTIAL_SEMANTICS"
    )
    require(
        r["mfa_semantics"] in ("NONE_VERIFIED", "TRANSFER_VERIFIED", "UNPROVEN"),
        "MFA_SEMANTICS",
    )
    require(
        r["recovery_semantics"]
        in ("NONE_VERIFIED", "USED_STATE_PRESERVED_VERIFIED", "UNPROVEN"),
        "RECOVERY_SEMANTICS",
    )


def hold_reason(r):
    if r["lifecycle"] != "ACTIVE":
        return "SOURCE_" + r["lifecycle"]
    if r["credential_semantics"] == "UNPROVEN":
        return "CREDENTIAL_SEMANTICS_UNPROVEN"
    if r["mfa_semantics"] == "UNPROVEN":
        return "MFA_SEMANTICS_UNPROVEN"
    if r["recovery_semantics"] == "UNPROVEN":
        return "RECOVERY_CONSUMPTION_UNPROVEN"
    return None


@contextlib.contextmanager
def exclusive(path):
    # Held across intent persistence + adapter request + readback. Crash releases OS lock.
    with open(str(path) + ".dispatch.lock", "a+b") as f:
        if f.seek(0, 2) == 0:
            f.write(b"0")
            f.flush()
        f.seek(0)
        if os.name == "nt":
            import msvcrt

            try:
                msvcrt.locking(f.fileno(), msvcrt.LK_NBLCK, 1)
            except OSError:
                raise ValueError("COORDINATOR_BUSY") from None
        else:
            import fcntl

            try:
                fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except OSError:
                raise ValueError("COORDINATOR_BUSY") from None
        try:
            yield
        finally:
            f.seek(0)
            if os.name == "nt":
                msvcrt.locking(f.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                fcntl.flock(f, fcntl.LOCK_UN)


class Coordinator:
    def __init__(self, path):
        self.path = Path(path)
        self.db = sqlite3.connect(str(path))
        self.db.row_factory = sqlite3.Row
        self.db.executescript("""PRAGMA foreign_keys=ON; PRAGMA synchronous=FULL;
CREATE TABLE IF NOT EXISTS runs(id TEXT PRIMARY KEY, manifest TEXT NOT NULL, pin TEXT NOT NULL, sealed INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS pages(run TEXT, n INTEGER, pin TEXT NOT NULL, PRIMARY KEY(run,n), FOREIGN KEY(run) REFERENCES runs(id));
CREATE TABLE IF NOT EXISTS records(run TEXT, subject TEXT, body TEXT NOT NULL, digest TEXT NOT NULL, PRIMARY KEY(run,subject), FOREIGN KEY(run) REFERENCES runs(id));
CREATE TABLE IF NOT EXISTS jobs(run TEXT, subject TEXT, ordinal INTEGER, batch INTEGER, intent TEXT, status TEXT, attempts INTEGER DEFAULT 0, reason TEXT, proof TEXT,
PRIMARY KEY(run,subject), UNIQUE(intent), FOREIGN KEY(run,subject) REFERENCES records(run,subject));
CREATE TABLE IF NOT EXISTS scheduling(run TEXT PRIMARY KEY, next_ordinal INTEGER NOT NULL, FOREIGN KEY(run) REFERENCES runs(id));""")
        self.db.commit()

    def close(self):
        self.db.close()

    def manifest(self, run):
        row = self.db.execute("SELECT * FROM runs WHERE id=?", (run,)).fetchone()
        require(row, "RUN_NOT_FOUND")
        return row, json.loads(row["manifest"])

    def begin(self, m, pin):
        allowed = {
            "format",
            "run_id",
            "tenant",
            "target_ref",
            "issuer",
            "watermark",
            "parent_run",
            "parent_watermark",
            "freeze_evidence",
            "population_count",
            "batch_size",
            "pages",
        }
        require(
            set(m) == allowed and m["format"] == "qf-normalized-frozen-population-v1",
            "MANIFEST_FORMAT",
        )
        require(sha(m) == pin and m["issuer"] == SOURCE, "MANIFEST_PIN_OR_ISSUER")
        require(
            all(
                safe_text(m[k]) for k in ("run_id", "tenant", "target_ref", "watermark")
            ),
            "MANIFEST_IDS",
        )
        require(re.fullmatch("[0-9a-f]{64}", m["freeze_evidence"]), "FREEZE_EVIDENCE")
        require(
            type(m["population_count"]) is int
            and m["population_count"] >= 0
            and type(m["batch_size"]) is int
            and 1 <= m["batch_size"] <= 1000,
            "COUNTS",
        )
        require(isinstance(m["pages"], list) and len(m["pages"]) > 0, "NO_PAGES")
        cursor = "FIRST"
        seen = set()
        total = 0
        for p in m["pages"]:
            require(
                set(p) == {"cursor", "next_cursor", "count", "sha256"}
                and safe_text(cursor)
                and p["cursor"] == cursor
                and cursor not in seen,
                "PAGE_CHAIN",
            )
            require(
                p["next_cursor"] is None or safe_text(p["next_cursor"]), "PAGE_CURSOR"
            )
            require(
                type(p["count"]) is int
                and p["count"] >= 0
                and re.fullmatch("[0-9a-f]{64}", p["sha256"]),
                "PAGE_METADATA",
            )
            seen.add(cursor)
            total += p["count"]
            cursor = p["next_cursor"]
        require(
            cursor is None and total == m["population_count"],
            "INCOMPLETE_FROZEN_MANIFEST",
        )
        with exclusive(self.path), self.db:
            found = self.db.execute(
                "SELECT pin FROM runs WHERE id=?", (m["run_id"],)
            ).fetchone()
            if found:
                require(found["pin"] == pin, "RUN_REDEFINITION")
                return
            if m["parent_run"] is not None:
                parent, pm = self.manifest(m["parent_run"])
                require(
                    parent["sealed"]
                    and pm["watermark"] == m["parent_watermark"]
                    and pm["tenant"] == m["tenant"]
                    and pm["target_ref"] == m["target_ref"]
                    and pm["issuer"] == m["issuer"]
                    and pm["watermark"] != m["watermark"],
                    "PARENT_BOUNDARY_MISMATCH",
                )
            else:
                require(m["parent_watermark"] is None, "UNEXPECTED_PARENT_WATERMARK")
            self.db.execute(
                "INSERT INTO runs(id,manifest,pin) VALUES(?,?,?)",
                (m["run_id"], raw(m).decode(), pin),
            )

    def ingest_page(self, run, n, watermark, cursor, next_cursor, records):
        state, m = self.manifest(run)
        require(type(n) is int and 0 <= n < len(m["pages"]), "PAGE_INDEX")
        p = m["pages"][n]
        require(
            watermark == m["watermark"]
            and cursor == p["cursor"]
            and next_cursor == p["next_cursor"]
            and sha(records) == p["sha256"]
            and len(records) == p["count"],
            "PAGE_PIN_OR_WATERMARK",
        )
        for r in records:
            validate_record(r)
        with exclusive(self.path), self.db:
            state, m = self.manifest(run)
            old = self.db.execute(
                "SELECT pin FROM pages WHERE run=? AND n=?", (run, n)
            ).fetchone()
            if old:
                require(old["pin"] == p["sha256"], "PAGE_REPLAY_CHANGED")
                return "ALREADY_STAGED"
            require(not state["sealed"], "RUN_ALREADY_SEALED")
            require(
                self.db.execute(
                    "SELECT COUNT(*) FROM pages WHERE run=?", (run,)
                ).fetchone()[0]
                == n,
                "OUT_OF_ORDER_PAGE",
            )
            require(
                len({r["subject"] for r in records}) == len(records),
                "DUPLICATE_SOURCE_SUBJECT",
            )
            for r in records:
                require(
                    not self.db.execute(
                        "SELECT 1 FROM records WHERE run=? AND subject=?",
                        (run, r["subject"]),
                    ).fetchone(),
                    "DUPLICATE_SOURCE_SUBJECT",
                )
                self.db.execute(
                    "INSERT INTO records VALUES(?,?,?,?)",
                    (run, r["subject"], raw(r).decode(), sha(r)),
                )
            self.db.execute("INSERT INTO pages VALUES(?,?,?)", (run, n, p["sha256"]))
        return "STAGED"

    def seal(self, run):
        state, m = self.manifest(run)
        with exclusive(self.path), self.db:
            state, m = self.manifest(run)
            if state["sealed"]:
                return
            require(
                self.db.execute(
                    "SELECT COUNT(*) FROM pages WHERE run=?", (run,)
                ).fetchone()[0]
                == len(m["pages"]),
                "PAGES_MISSING",
            )
            rows = self.db.execute(
                "SELECT * FROM records WHERE run=? ORDER BY subject", (run,)
            ).fetchall()
            require(len(rows) == m["population_count"], "POPULATION_MISMATCH")
            if m["parent_run"]:
                missing = self.db.execute(
                    "SELECT subject FROM records WHERE run=? EXCEPT SELECT subject FROM records WHERE run=?",
                    (m["parent_run"], run),
                ).fetchall()
                require(not missing, "MISSING_SOURCE_REQUIRES_EXPLICIT_TOMBSTONE")
            for i, row in enumerate(rows):
                r = json.loads(row["body"])
                reason = hold_reason(r)
                intent = sha(
                    {
                        "manifest": state["pin"],
                        "subject": r["subject"],
                        "record": row["digest"],
                        "batch": i // m["batch_size"],
                    }
                )
                parent = m["parent_run"]
                while not reason and parent:
                    previous = self.db.execute(
                        "SELECT body FROM records WHERE run=? AND subject=?",
                        (parent, r["subject"]),
                    ).fetchone()
                    if (
                        previous
                        and json.loads(previous["body"])["lifecycle"] != "ACTIVE"
                    ):
                        reason = "SOURCE_REACTIVATION_REQUIRES_REVIEW"
                    _, pm = self.manifest(parent)
                    parent = pm["parent_run"]
                self.db.execute(
                    "INSERT INTO jobs(run,subject,ordinal,batch,intent,status,reason) VALUES(?,?,?,?,?,?,?)",
                    (
                        run,
                        r["subject"],
                        i,
                        i // m["batch_size"],
                        intent,
                        "HOLD" if reason else "READY",
                        reason,
                    ),
                )
            self.db.execute("UPDATE runs SET sealed=1 WHERE id=?", (run,))

    def _save(self, run, subject, status, reason=None, proof=None):
        with self.db:
            self.db.execute(
                "UPDATE jobs SET status=?,reason=?,proof=? WHERE run=? AND subject=?",
                (status, reason, raw(proof).decode() if proof else None, run, subject),
            )

    def _view(self, adapter, r, m, intent):
        # Adapter returns only this non-secret observation. No emails, factors or codes.
        try:
            o = adapter.inspect(r, m, intent)
        except Exception:
            raise ValueError("ADAPTER_READBACK_UNAVAILABLE") from None
        required = {
            "kind",
            "authoritative",
            "subject",
            "owner_tenant",
            "origin_intent",
            "record_digest",
            "target_revision",
            "alias_collision",
            "consumption_preserved",
            "operation_final_not_applied",
            "update_contract",
            "evidence_ref",
            "lifecycle",
            "write_window_valid",
            "source_watermark",
            "issuer",
            "target_ref",
            "target_changes_contract",
        }
        require(set(o) == required, "ADAPTER_OBSERVATION_FIELDS")
        require(
            o["kind"] in ("ABSENT", "PRESENT", "AMBIGUOUS")
            and re.fullmatch("[0-9a-f]{64}", o["evidence_ref"]),
            "ADAPTER_OBSERVATION",
        )
        require(
            o["update_contract"] in ("VERIFIED_CAS_MONOTONIC", "UNPROVEN")
            and o["target_changes_contract"]
            in ("UNCHANGED_FROM_IMPORT", "CONSUMPTION_ONLY_VERIFIED", "UNPROVEN"),
            "ADAPTER_CAPABILITY_ENUMS",
        )
        require(
            all(
                type(o[k]) is bool
                for k in (
                    "authoritative",
                    "alias_collision",
                    "consumption_preserved",
                    "operation_final_not_applied",
                    "write_window_valid",
                )
            ),
            "ADAPTER_BOOLEAN",
        )
        require(
            o["lifecycle"] in ("ABSENT", "ACTIVE", "DISABLED", "DELETED", "UNKNOWN"),
            "TARGET_LIFECYCLE",
        )
        require(
            o["source_watermark"] == m["watermark"]
            and o["issuer"] == SOURCE
            and o["target_ref"] == m["target_ref"],
            "ADAPTER_BOUNDARY",
        )
        require(
            o["origin_intent"] is None
            or re.fullmatch("[0-9a-f]{64}", o["origin_intent"]),
            "INTENT_FORMAT",
        )
        require(
            o["record_digest"] is None
            or re.fullmatch("[0-9a-f]{64}", o["record_digest"]),
            "DIGEST_FORMAT",
        )
        require(
            o["kind"] != "PRESENT"
            or all(
                safe_text(o[k]) for k in ("subject", "owner_tenant", "target_revision")
            ),
            "PRESENT_IDENTITY",
        )
        return o

    def _owned(self, o, r, m, run):
        if not (
            o["authoritative"]
            and o["write_window_valid"]
            and o["kind"] == "PRESENT"
            and o["lifecycle"] == "ACTIVE"
            and o["subject"] == r["subject"]
            and o["owner_tenant"] == m["tenant"]
            and not o["alias_collision"]
            and o["consumption_preserved"]
            and o["target_changes_contract"]
            in ("UNCHANGED_FROM_IMPORT", "CONSUMPTION_ONLY_VERIFIED")
        ):
            return False
        # A prior local receipt alone is insufficient: target independently returns matching intent.
        row = self.db.execute(
            "SELECT j.run,j.status FROM jobs j JOIN runs x ON x.id=j.run WHERE j.intent=? AND j.subject=?",
            (o["origin_intent"], r["subject"]),
        ).fetchone()
        if not row:
            return False
        allowed = {run}
        parent = m["parent_run"]
        while parent:
            allowed.add(parent)
            _, pm = self.manifest(parent)
            parent = pm["parent_run"]
        return row["run"] in allowed and (row["run"] == run or row["status"] == "DONE")

    def step(self, run, subject, adapter, crash=None):
        with exclusive(self.path):
            state, m = self.manifest(run)
            require(state["sealed"], "UNSEALED_RUN")
            j = self.db.execute(
                "SELECT * FROM jobs WHERE run=? AND subject=?", (run, subject)
            ).fetchone()
            require(j, "JOB_NOT_FOUND")
            if j["status"] in ("HOLD", "DONE"):
                return j["status"]
            r = json.loads(
                self.db.execute(
                    "SELECT body FROM records WHERE run=? AND subject=?", (run, subject)
                ).fetchone()[0]
            )
            intent = j["intent"]
            # Intent is durable BEFORE any external request. On restart INTENT means uncertain.
            first = j["status"] == "READY"
            if first:
                self._save(run, subject, "INTENT")
            if crash == "before_request":
                raise InterruptedError("SYNTHETIC_CRASH")
            try:
                o = self._view(adapter, r, m, intent)
            except Exception:
                self._save(run, subject, "UNCERTAIN", "READBACK_UNAVAILABLE")
                return "UNCERTAIN"
            if not o["write_window_valid"]:
                self._save(run, subject, "HOLD", "IDENTITY_WRITE_WINDOW_NOT_VALID")
                return "HOLD"
            if (
                not o["authoritative"]
                or o["kind"] == "AMBIGUOUS"
                or o["alias_collision"]
            ):
                self._save(run, subject, "HOLD", "TARGET_IDENTITY_AMBIGUOUS")
                return "HOLD"
            if o["lifecycle"] in ("DISABLED", "DELETED", "UNKNOWN") or (
                o["kind"] == "ABSENT" and o["lifecycle"] != "ABSENT"
            ):
                self._save(run, subject, "HOLD", "TARGET_LIFECYCLE_PROTECTED")
                return "HOLD"
            if o["kind"] == "PRESENT":
                if not self._owned(o, r, m, run):
                    self._save(
                        run,
                        subject,
                        "HOLD",
                        "EXISTING_SUBJECT_NOT_OWNED_OR_CONSUMPTION_UNPROVEN",
                    )
                    return "HOLD"
                if o["record_digest"] == sha(r):
                    self._save(run, subject, "DONE", proof=o)
                    return "DONE"
                if o["update_contract"] != "VERIFIED_CAS_MONOTONIC":
                    self._save(run, subject, "HOLD", "UPDATE_SEMANTICS_UNPROVEN")
                    return "HOLD"
                mode = "UPDATE"
                expected = o["target_revision"]
            else:
                mode = "CREATE"
                expected = None
            if not first and j["attempts"] > 0 and not o["operation_final_not_applied"]:
                self._save(
                    run,
                    subject,
                    "UNCERTAIN",
                    "OPERATION_NOT_FINAL_AFTER_UNCERTAIN_REQUEST",
                )
                return "UNCERTAIN"
            if j["attempts"] >= 3:
                self._save(run, subject, "HOLD", "RETRY_LIMIT_REQUIRES_REVIEW")
                return "HOLD"
            with self.db:
                self.db.execute(
                    "UPDATE jobs SET attempts=attempts+1,status=? WHERE run=? AND subject=?",
                    ("INTENT", run, subject),
                )
            try:
                adapter.mutate(
                    r,
                    m,
                    intent,
                    mode=mode,
                    expected_revision=expected,
                    preserve_consumption=True,
                    never_enable_or_resurrect=True,
                )
            except Exception:
                # Never log raw API errors; they can contain credentials or personal identifiers.
                self._save(run, subject, "UNCERTAIN", "WRITE_OUTCOME_UNKNOWN")
                return "UNCERTAIN"
            if crash == "after_request":
                raise InterruptedError("SYNTHETIC_CRASH")
            try:
                o = self._view(adapter, r, m, intent)
            except Exception:
                self._save(run, subject, "UNCERTAIN", "POSTWRITE_READBACK_UNAVAILABLE")
                return "UNCERTAIN"
            if (
                self._owned(o, r, m, run)
                and o["origin_intent"] == intent
                and o["record_digest"] == sha(r)
            ):
                self._save(run, subject, "DONE", proof=o)
                return "DONE"
            self._save(run, subject, "UNCERTAIN", "POSTWRITE_NOT_PROVEN")
            return "UNCERTAIN"

    def advance(self, run, adapter, max_jobs=100):
        require(type(max_jobs) is int and 1 <= max_jobs <= 1000, "JOB_LIMIT")
        # This is a FAIR DISPATCH cursor, never an assertion of completed coverage.
        # Persist the rotation before requests so crashes cannot reset to ordinal zero.
        # Fixed sealed population: each eligible item is revisited within one full sweep.
        with exclusive(self.path), self.db:
            state, _ = self.manifest(run)
            require(state["sealed"], "UNSEALED_RUN")
            scheduled = self.db.execute(
                "SELECT next_ordinal FROM scheduling WHERE run=?", (run,)
            ).fetchone()
            cursor = scheduled["next_ordinal"] if scheduled else 0
            jobs = self.db.execute(
                "SELECT subject,ordinal FROM jobs WHERE run=? AND status NOT IN ('DONE','HOLD') ORDER BY CASE WHEN ordinal>=? THEN 0 ELSE 1 END,ordinal LIMIT ?",
                (run, cursor, max_jobs),
            ).fetchall()
            if jobs:
                self.db.execute(
                    "INSERT INTO scheduling VALUES(?,?) ON CONFLICT(run) DO UPDATE SET next_ordinal=excluded.next_ordinal",
                    (run, jobs[-1]["ordinal"] + 1),
                )
        for j in jobs:
            self.step(run, j["subject"], adapter)
        return self.report(run)

    def report(self, run):
        state, m = self.manifest(run)
        rows = self.db.execute(
            "SELECT ordinal,batch,status,reason,attempts FROM jobs WHERE run=? ORDER BY ordinal",
            (run,),
        ).fetchall()
        states = {}
        holds = {}
        cursor = -1
        for r in rows:
            states[r["status"]] = states.get(r["status"], 0) + 1
            if r["reason"]:
                holds[r["reason"]] = holds.get(r["reason"], 0) + 1
            if r["ordinal"] == cursor + 1 and r["status"] == "DONE":
                cursor = r["ordinal"]
        added = changed = unchanged = 0
        for r in self.db.execute("SELECT * FROM records WHERE run=?", (run,)):
            p = (
                self.db.execute(
                    "SELECT digest FROM records WHERE run=? AND subject=?",
                    (m["parent_run"], r["subject"]),
                ).fetchone()
                if m["parent_run"]
                else None
            )
            if p is None:
                added += 1
            elif p["digest"] == r["digest"]:
                unchanged += 1
            else:
                changed += 1
        completed_batch = -1
        for batch in range(math.ceil(len(rows) / m["batch_size"])):
            if all(r["status"] == "DONE" for r in rows if r["batch"] == batch):
                completed_batch = batch
            else:
                break
        scheduled = self.db.execute(
            "SELECT next_ordinal FROM scheduling WHERE run=?", (run,)
        ).fetchone()
        return {
            "format": "qf-import-coverage-v1",
            "runId": run,
            "kind": "incremental-full-population" if m["parent_run"] else "initial",
            "watermark": m["watermark"],
            "manifestSha256": state["pin"],
            "sealed": bool(state["sealed"]),
            "sourcePopulation": m["population_count"],
            "receivedPages": self.db.execute(
                "SELECT COUNT(*) FROM pages WHERE run=?", (run,)
            ).fetchone()[0],
            "plannedBatches": math.ceil(len(rows) / m["batch_size"]),
            "states": states,
            "holdReasons": holds,
            "completedThroughOrdinal": cursor,
            "completedThroughBatch": completed_batch,
            "nextDispatchOrdinal": scheduled["next_ordinal"] if scheduled else 0,
            "added": added,
            "changed": changed,
            "unchanged": unchanged,
            "readyForIndependentFinalVerification": bool(state["sealed"])
            and len(rows) > 0
            and len(rows) == m["population_count"]
            and all(r["status"] == "DONE" for r in rows),
        }

    def verify_preserved(
        self, run, adapter, before_csv, after_csv, approved_extras, control
    ):
        with exclusive(self.path):
            return self._verify_preserved(
                run, adapter, before_csv, after_csv, approved_extras, control
            )

    def _verify_preserved(
        self, run, adapter, before_csv, after_csv, approved_extras, control
    ):
        require(
            self.report(run)["readyForIndependentFinalVerification"],
            "UNRESOLVED_IMPORT_COHORT",
        )
        _, m = self.manifest(run)
        subjects = []
        pairs = []
        for row in self.db.execute(
            "SELECT r.body,j.intent FROM records r JOIN jobs j USING(run,subject) WHERE run=? ORDER BY subject",
            (run,),
        ):
            r = json.loads(row["body"])
            o = self._view(adapter, r, m, row["intent"])
            require(
                self._owned(o, r, m, run) and o["record_digest"] == sha(r),
                "FINAL_READBACK_CHANGED",
            )
            subjects.append(r["subject"])
            pairs.append((r["subject"], o["subject"]))
        # Population read must paginate independently under the same target write freeze.
        try:
            target, watermark, evidence = adapter.population()
        except Exception:
            raise ValueError("TARGET_POPULATION_READBACK_UNAVAILABLE") from None
        require(
            safe_text(watermark) and re.fullmatch("[0-9a-f]{64}", evidence),
            "TARGET_POPULATION_EVIDENCE",
        )
        try:
            confirmed = adapter.confirm_frozen_window(m, watermark)
        except Exception:
            raise ValueError("FINAL_IDENTITY_WINDOW_UNPROVEN") from None
        require(confirmed is True, "FINAL_IDENTITY_WINDOW_NOT_CONTINUOUS")
        sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
        from verify_preserved_issuer import verify

        def csvstream(header, items):
            out = io.StringIO(newline="")
            csv.writer(out).writerows([header, *items])
            out.seek(0)
            return out

        require(control["runId"] == run, "FINAL_CONTROL_RUN")
        result = verify(
            csvstream(["subject"], [(s,) for s in subjects]),
            csvstream(["subject"], [(s,) for s in target]),
            csvstream(["source_subject", "target_subject"], pairs),
            csvstream(["subject"], [(s,) for s in approved_extras]),
            io.StringIO(before_csv),
            io.StringIO(after_csv),
            control,
        )
        return dict(
            result,
            sourceWatermark=m["watermark"],
            targetReadbackWatermark=watermark,
            targetReadbackEvidence=evidence,
            coverage=self.report(run),
            credentialAndMfaEndToEndVerified=False,
        )
