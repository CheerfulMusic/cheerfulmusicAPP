"""In-memory fake; synthetic identities and factor labels only. Never use on Cloud."""

from copy import deepcopy

from coordinator import SOURCE, sha


class SyntheticAdapter:
    def __init__(self):
        self.users = {}
        self.calls = []
        self.reads = []
        self.outcomes = {}
        self.pending = {}
        self.failures = []
        self.revision = 0
        self.window = True
        self.monotonic = True
        self.consumption_proven = True
        self.alias_conflicts = set()
        self.ambiguous = set()
        self.read_failures = 0
        self.post_read_failure = False
        self.population_override = None
        self.final_window = True
        self.race_on_mutation = False
        self.source_used_by_handle = {}
        self.target_changes = "UNCHANGED_FROM_IMPORT"
        self.target_ref = "synthetic-self-hosted-target"

    def inspect(self, record, manifest, intent):
        self.reads.append(record["subject"])
        if self.read_failures:
            self.read_failures -= 1
            raise TimeoutError("SYNTHETIC_READ_TIMEOUT")
        subject = record["subject"]
        u = self.users.get(subject)
        return dict(
            kind="AMBIGUOUS"
            if subject in self.ambiguous
            else "PRESENT"
            if u
            else "ABSENT",
            authoritative=True,
            subject=subject if u else None,
            owner_tenant=u["tenant"] if u else None,
            origin_intent=u["intent"] if u else None,
            record_digest=u["digest"] if u else None,
            target_revision=str(u["revision"]) if u else None,
            alias_collision=subject in self.alias_conflicts,
            consumption_preserved=self.consumption_proven,
            operation_final_not_applied=self.outcomes.get(intent) == "NOT_APPLIED",
            update_contract="VERIFIED_CAS_MONOTONIC" if self.monotonic else "UNPROVEN",
            evidence_ref=sha({"synthetic_observation": subject, "rev": self.revision}),
            lifecycle=u.get("lifecycle", "ACTIVE") if u else "ABSENT",
            write_window_valid=self.window,
            source_watermark=manifest["watermark"],
            issuer=SOURCE,
            target_ref=self.target_ref,
            target_changes_contract=self.target_changes,
        )

    def mutate(
        self,
        record,
        manifest,
        intent,
        *,
        mode,
        expected_revision,
        preserve_consumption,
        never_enable_or_resurrect,
    ):
        assert preserve_consumption and never_enable_or_resurrect
        self.calls.append((intent, mode))
        if not self.window:
            self.outcomes[intent] = "NOT_APPLIED"
            raise RuntimeError("SYNTHETIC_WINDOW_CLOSED")
        if self.outcomes.get(intent) == "APPLIED":
            return
        behavior = self.failures.pop(0) if self.failures else "OK"
        if behavior == "BEFORE":
            self.outcomes[intent] = "NOT_APPLIED"
            raise TimeoutError("SYNTHETIC_TERMINAL_NOT_APPLIED")
        if behavior == "LATE":
            self.outcomes[intent] = "PENDING"
            self.pending[intent] = (
                deepcopy(record),
                deepcopy(manifest),
                mode,
                expected_revision,
            )
            raise TimeoutError("SYNTHETIC_OUTCOME_UNKNOWN")
        if self.race_on_mutation:
            self.race_on_mutation = False
            self.revision += 1
            u = self.users.get(record["subject"])
            if u:
                u["revision"] = self.revision
                u["used"].add("synthetic-code-consumed-concurrently")
            else:
                self.seed_foreign(record["subject"])
        self._commit(record, manifest, intent, mode, expected_revision)
        if behavior == "AFTER":
            raise TimeoutError("SYNTHETIC_TIMEOUT_AFTER_COMMIT")
        if self.post_read_failure:
            self.post_read_failure = False
            self.read_failures += 1

    def _commit(self, record, manifest, intent, mode, expected):
        subject = record["subject"]
        u = self.users.get(subject)
        if (
            not self.window
            or subject in self.alias_conflicts
            or (mode == "CREATE" and u is not None)
            or (
                mode == "UPDATE"
                and (
                    u is None
                    or str(u["revision"]) != expected
                    or not self.monotonic
                    or u.get("lifecycle", "ACTIVE") != "ACTIVE"
                )
            )
        ):
            self.outcomes[intent] = "NOT_APPLIED"
            raise RuntimeError("SYNTHETIC_ATOMIC_PRECONDITION_FAILED")
        used = (set(u["used"]) if u else set()) | self.source_used_by_handle.get(
            record["payload_handle"], set()
        )
        # Payload fixture has a stale "unused" view of both codes. Never reset used.
        self.revision += 1
        self.users[subject] = dict(
            tenant=manifest["tenant"],
            intent=intent,
            digest=sha(record),
            revision=self.revision,
            lifecycle="ACTIVE",
            used=used,
            available={"synthetic-code-1", "synthetic-code-2"} - used,
        )
        self.outcomes[intent] = "APPLIED"

    def resolve_pending(self, applied=True):
        pending = self.pending
        self.pending = {}
        for intent, (record, manifest, mode, expected) in pending.items():
            if applied:
                self._commit(record, manifest, intent, mode, expected)
            else:
                self.outcomes[intent] = "NOT_APPLIED"

    def seed_foreign(self, subject):
        self.revision += 1
        self.users[subject] = dict(
            tenant="other-synthetic-tenant",
            intent=None,
            digest=sha({"foreign": True}),
            revision=self.revision,
            lifecycle="ACTIVE",
            used=set(),
            available=set(),
        )

    def consume(self, subject, code="synthetic-code-1"):
        u = self.users[subject]
        u["used"].add(code)
        u["available"].discard(code)
        self.revision += 1
        u["revision"] = self.revision
        self.target_changes = "CONSUMPTION_ONLY_VERIFIED"

    def population(self):
        result = (
            self.population_override
            if self.population_override is not None
            else sorted(self.users)
        )
        return (
            list(result),
            "synthetic-target-" + str(self.revision),
            sha({"population": list(result), "rev": self.revision}),
        )

    def confirm_frozen_window(self, manifest, watermark):
        return (
            self.window
            and self.final_window
            and watermark == "synthetic-target-" + str(self.revision)
        )
