"""Separate, durable receipt collector for an exclusively controlled, physically pinned target.
The rehearsal installs no observer in Logto. A production deployment must supply an independently
trusted witness/fence; an operator can not make this one production-ready by passing a URL.
"""

import hmac
import sqlite3
from urllib.parse import quote

from private_source import require, sha


class ReceiptWitness:
    def __init__(self, path, transport, closed_window):
        self.transport = transport
        self.frozen = closed_window
        self.db = sqlite3.connect(path)
        self.db.execute("PRAGMA synchronous=FULL")
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS dispatch(intent TEXT, subject TEXT, record_digest TEXT, manifest TEXT, stage TEXT, status TEXT, object_id TEXT, PRIMARY KEY(intent,stage))"
        )
        self.db.commit()

    def close(self):
        self.db.close()

    def operations(self, intent, *, subject, record_digest, manifest_pin):
        rows = self.db.execute(
            "SELECT subject,record_digest,manifest,stage,status,object_id FROM dispatch WHERE intent=? ORDER BY rowid",
            (intent,),
        ).fetchall()
        require(
            all(row[:3] == (subject, record_digest, manifest_pin) for row in rows),
            "OPERATION_BINDING_CHANGED",
        )
        return {
            stage: {"status": status, "objectId": obj}
            for _, _, _, stage, status, obj in rows
        }

    def dispatch(
        self,
        *,
        manifest,
        artifact,
        pin,
        intent,
        subject,
        record_digest,
        stage,
        path,
        body,
    ):
        require(
            self.frozen(manifest, artifact) and sha(manifest) == pin,
            "PHYSICAL_WINDOW_CLOSED",
        )
        require(
            (stage == "create" and path == "/api/users" and body.get("id") == subject)
            or (
                stage in ("totp", "backup")
                and path
                == "/api/users/" + quote(subject, safe="") + "/mfa-verifications"
                and body.get("type") == {"totp": "Totp", "backup": "BackupCode"}[stage]
            ),
            "OPERATION_PATH",
        )
        entries = self.operations(
            intent, subject=subject, record_digest=record_digest, manifest_pin=pin
        )
        require(
            stage not in entries
            and all(v["status"] == "ACK" for v in entries.values()),
            "DUPLICATE_OR_PENDING_OPERATION",
        )
        if stage != "create":
            require("create" in entries, "NO_RECEIPT_FOR_CREATION")
        if stage == "backup":
            require("totp" in entries, "NO_RECEIPT_FOR_TOTP")
        with self.db:
            self.db.execute(
                "INSERT INTO dispatch VALUES(?,?,?,?,?,?,NULL)",
                (intent, subject, record_digest, pin, stage, "PENDING"),
            )
        try:
            # Never store bodies, raw errors, passwords, factor material or their digests.
            reply = self.transport("POST", path, json=body)
            require(reply.status_code in (200, 201), "WRITE_NOT_ACKNOWLEDGED")
            answered = reply.json()
            if stage == "create":
                require(
                    answered.get("id") == subject
                    and answered.get("hasPassword") is ("passwordDigest" in body),
                    "WRONG_CREATE_REPLY",
                )
                obj = subject
            else:
                require(answered.get("type") == body["type"], "BAD_FACTOR_REPLY")
                if stage == "totp":
                    require(
                        hmac.compare_digest(answered.get("secret", ""), body["secret"]),
                        "WRONG_TOTP_REPLY",
                    )
                else:
                    require(
                        answered.get("codes") == body["codes"], "WRONG_BACKUP_REPLY"
                    )
                rr = self.transport("GET", path)
                require(rr.status_code == 200, "FACTOR_ACK_READBACK")
                new = [f for f in rr.json() if f["type"] == body["type"]]
                require(
                    len(new) == 1 and isinstance(new[0].get("id"), str),
                    "FACTOR_ACK_AMBIGUOUS",
                )
                obj = new[0]["id"]
            require(self.frozen(manifest, artifact), "PHYSICAL_WINDOW_CLOSED")
            with self.db:
                changed = self.db.execute(
                    "UPDATE dispatch SET status='ACK',object_id=? WHERE intent=? AND stage=? AND status='PENDING'",
                    (obj, intent, stage),
                )
                require(changed.rowcount == 1, "RECEIPT_STATE_CHANGED")
        except Exception:
            raise RuntimeError("DISPATCH_UNCERTAIN_DO_NOT_REPLAY") from None
