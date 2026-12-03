"""Synthetic-only SQLite/in-memory validation. No server, SDK or network required."""

import csv
import hashlib
import io
import tempfile
import unittest
from pathlib import Path

from coordinator import SOURCE, Coordinator, exclusive, sha
from synthetic_adapter import SyntheticAdapter

ROOT = Path(__file__).resolve().parent
EVIDENCE = {}


def record(subject="synthetic-user-1", **overrides):
    return (
        dict(
            subject=subject,
            revision="synthetic-revision-1",
            lifecycle="ACTIVE",
            evidence_ref=sha({"synthetic-evidence": subject}),
            payload_handle="fixture:" + subject,
            credential_semantics="VERIFIED",
            mfa_semantics="NONE_VERIFIED",
            recovery_semantics="NONE_VERIFIED",
            **{},
        )
        | overrides
    )


def manifest(records, run="initial", parent=None, page_size=2, batch_size=2):
    chunks = [
        records[i : i + page_size] for i in range(0, len(records), page_size)
    ] or [[]]
    pages = []
    for i, chunk in enumerate(chunks):
        pages.append(
            dict(
                cursor="FIRST" if i == 0 else "synthetic-page-" + str(i),
                next_cursor="synthetic-page-" + str(i + 1)
                if i + 1 < len(chunks)
                else None,
                count=len(chunk),
                sha256=sha(chunk),
            )
        )
    m = dict(
        format="qf-normalized-frozen-population-v1",
        run_id=run,
        tenant="synthetic-tenant",
        target_ref="synthetic-self-hosted-target",
        issuer=SOURCE,
        watermark="frozen-" + run,
        parent_run=parent,
        parent_watermark="frozen-" + parent if parent else None,
        freeze_evidence=sha({"synthetic-freeze": run}),
        population_count=len(records),
        batch_size=batch_size,
        pages=pages,
    )
    return m, chunks


def bindings(subject="synthetic-user-1", owner="11111111-1111-1111-1111-111111111111"):
    key = hashlib.sha256((SOURCE + "\0" + subject).encode()).hexdigest()
    out = io.StringIO(newline="")
    csv.writer(out).writerows(
        [
            ["binding_table", "subject_hash", "creator_id"],
            ["creator_oidc_identity", key, owner],
            ["creator_phone_binding", key, owner],
        ]
    )
    return out.getvalue()


class Checks(unittest.TestCase):
    def setUp(self):
        base = ROOT / "synthetic-tmp"
        base.mkdir(exist_ok=True)
        self.tmp = tempfile.TemporaryDirectory(prefix="case-", dir=base)
        self.path = Path(self.tmp.name) / "state.sqlite"
        assert ROOT in self.path.resolve().parents
        self.c = Coordinator(self.path)
        self.a = SyntheticAdapter()

    def tearDown(self):
        self.c.close()
        self.tmp.cleanup()

    def stage(self, records=None, run="initial", parent=None, **kwargs):
        records = records if records is not None else [record()]
        m, chunks = manifest(records, run, parent, **kwargs)
        self.c.begin(m, sha(m))
        for n, chunk in enumerate(chunks):
            p = m["pages"][n]
            self.c.ingest_page(
                run, n, m["watermark"], p["cursor"], p["next_cursor"], chunk
            )
        self.c.seal(run)
        return m

    def status(self, run="initial", subject="synthetic-user-1"):
        return self.c.db.execute(
            "SELECT * FROM jobs WHERE run=? AND subject=?", (run, subject)
        ).fetchone()

    def step(self, run="initial", subject="synthetic-user-1", **kwargs):
        return self.c.step(run, subject, self.a, **kwargs)

    def finish(self, run="initial"):
        return self.c.advance(run, self.a)

    def final(
        self,
        run="initial",
        source_count=1,
        extras=(),
        before=None,
        after=None,
        **override,
    ):
        control = dict(
            runId=run,
            sourceIssuer=SOURCE,
            targetIssuer=SOURCE,
            sourceUsers=source_count,
            targetUsersObserved=source_count + len(extras),
            approvedExtraTargetUsers=len(extras),
            oidcRows=1,
            phoneRows=1,
        )
        control.update(override)
        return self.c.verify_preserved(
            run, self.a, before or bindings(), after or bindings(), extras, control
        )

    def test_01_frozen_pages_batch_cursor_and_replay(self):
        records = [record("synthetic-user-" + str(i)) for i in range(1, 6)]
        self.stage(records)
        first = self.c.advance("initial", self.a, max_jobs=2)
        self.assertEqual(first["completedThroughOrdinal"], 1)
        self.assertEqual(first["completedThroughBatch"], 0)
        final = self.finish()
        self.assertEqual(final["states"], {"DONE": 5})
        self.assertEqual(
            final["completedThroughBatch"], 2
        )  # partial final batch counts
        self.assertEqual(final["receivedPages"], 3)
        self.finish()
        self.assertEqual(len(self.a.calls), 5)
        EVIDENCE["initialCoverage"] = final

    def test_02_resume_staging_and_exact_page_replay(self):
        records = [record("synthetic-user-" + str(i)) for i in range(3)]
        m, chunks = manifest(records)
        self.c.begin(m, sha(m))
        p = m["pages"][0]
        args = ("initial", 0, m["watermark"], p["cursor"], p["next_cursor"], chunks[0])
        self.c.ingest_page(*args)
        self.c.close()
        self.c = Coordinator(self.path)
        self.c.begin(m, sha(m))
        self.assertEqual(self.c.ingest_page(*args), "ALREADY_STAGED")
        p = m["pages"][1]
        self.c.ingest_page(
            "initial", 1, m["watermark"], p["cursor"], p["next_cursor"], chunks[1]
        )
        self.c.seal("initial")
        self.finish()
        self.assertEqual(len(self.a.calls), 3)

    def test_03_incomplete_source_never_applies(self):
        m, _ = manifest([record()])
        self.c.begin(m, sha(m))
        with self.assertRaisesRegex(ValueError, "PAGES_MISSING"):
            self.c.seal("initial")
        with self.assertRaisesRegex(ValueError, "UNSEALED_RUN"):
            self.step()
        self.assertEqual(self.a.calls, [])

    def test_04_duplicate_across_pages_rolls_back_page(self):
        r = record()
        m, chunks = manifest([r, r], page_size=1)
        self.c.begin(m, sha(m))
        for i in [0]:
            p = m["pages"][i]
            self.c.ingest_page(
                "initial", i, m["watermark"], p["cursor"], p["next_cursor"], chunks[i]
            )
        p = m["pages"][1]
        with self.assertRaisesRegex(ValueError, "DUPLICATE_SOURCE_SUBJECT"):
            self.c.ingest_page(
                "initial", 1, m["watermark"], p["cursor"], p["next_cursor"], chunks[1]
            )
        self.assertEqual(self.c.report("initial")["receivedPages"], 1)
        self.assertEqual(
            self.c.db.execute("SELECT count(*) FROM records").fetchone()[0], 1
        )

    def test_05_changed_page_rejected(self):
        m, chunks = manifest([record()])
        self.c.begin(m, sha(m))
        p = m["pages"][0]
        with self.assertRaisesRegex(ValueError, "PAGE_PIN_OR_WATERMARK"):
            self.c.ingest_page(
                "initial",
                0,
                m["watermark"],
                p["cursor"],
                p["next_cursor"],
                [record(revision="changed")],
            )

    def test_06_page_wrong_watermark_rejected(self):
        m, chunks = manifest([record()])
        self.c.begin(m, sha(m))
        p = m["pages"][0]
        with self.assertRaisesRegex(ValueError, "PAGE_PIN_OR_WATERMARK"):
            self.c.ingest_page(
                "initial", 0, "wrong", p["cursor"], p["next_cursor"], chunks[0]
            )

    def test_07_out_of_order_page_rejected(self):
        m, chunks = manifest([record(), record("other")], page_size=1)
        self.c.begin(m, sha(m))
        p = m["pages"][1]
        with self.assertRaisesRegex(ValueError, "OUT_OF_ORDER_PAGE"):
            self.c.ingest_page(
                "initial", 1, m["watermark"], p["cursor"], p["next_cursor"], chunks[1]
            )

    def test_08_redefinition_pin_and_wrong_issuer_rejected(self):
        m, _ = manifest([record()])
        self.c.begin(m, sha(m))
        changed = dict(m, watermark="another")
        with self.assertRaisesRegex(ValueError, "RUN_REDEFINITION"):
            self.c.begin(changed, sha(changed))
        with self.assertRaisesRegex(ValueError, "MANIFEST_PIN_OR_ISSUER"):
            self.c.begin(m, "0" * 64)
        changed = dict(m, issuer="https://hslzwz.logto.app/oidc")
        with self.assertRaisesRegex(ValueError, "MANIFEST_PIN_OR_ISSUER"):
            self.c.begin(changed, sha(changed))

    def test_09_raw_export_fields_rejected(self):
        with self.assertRaisesRegex(ValueError, "NORMALIZED_FIELDS_ONLY"):
            self.stage([record() | {"passwordHash": "SYNTHETIC-FORBIDDEN-VALUE"}])
        self.assertNotIn(b"SYNTHETIC-FORBIDDEN-VALUE", self.path.read_bytes())

    def test_10_crash_before_request_no_duplicate(self):
        self.stage()
        with self.assertRaises(InterruptedError):
            self.step(crash="before_request")
        self.c.close()
        self.c = Coordinator(self.path)
        self.assertEqual(self.step(), "DONE")
        self.assertEqual(len(self.a.calls), 1)

    def test_11_crash_after_commit_resumes_by_intent(self):
        self.stage()
        with self.assertRaises(InterruptedError):
            self.step(crash="after_request")
        self.c.close()
        self.c = Coordinator(self.path)
        self.assertEqual(self.step(), "DONE")
        self.assertEqual(len(self.a.calls), 1)

    def test_12_timeout_after_commit_readback_only(self):
        self.stage()
        self.a.failures = ["AFTER"]
        self.assertEqual(self.step(), "UNCERTAIN")
        self.assertEqual(self.step(), "DONE")
        self.assertEqual(len(self.a.calls), 1)

    def test_13_late_commit_absence_is_not_retry_permission(self):
        self.stage()
        self.a.failures = ["LATE"]
        self.assertEqual(self.step(), "UNCERTAIN")
        for _ in range(3):
            self.assertEqual(self.step(), "UNCERTAIN")
        self.assertEqual(len(self.a.calls), 1)
        self.a.resolve_pending()
        self.assertEqual(self.step(), "DONE")
        self.assertEqual(len(self.a.calls), 1)

    def test_14_terminal_noncommit_allows_retry(self):
        self.stage()
        self.a.failures = ["BEFORE"]
        self.assertEqual(self.step(), "UNCERTAIN")
        self.assertEqual(self.step(), "DONE")
        self.assertEqual(len(self.a.calls), 2)

    def test_15_delayed_noncommit_allows_retry_after_evidence(self):
        self.stage()
        self.a.failures = ["LATE"]
        self.step()
        self.a.resolve_pending(applied=False)
        self.assertEqual(self.step(), "DONE")
        self.assertEqual(len(self.a.calls), 2)

    def test_16_retry_budget_stops_mutating(self):
        self.stage()
        self.a.failures = ["BEFORE"] * 4
        for _ in range(3):
            self.assertEqual(self.step(), "UNCERTAIN")
        self.assertEqual(self.step(), "HOLD")
        self.assertEqual(len(self.a.calls), 3)
        self.assertEqual(self.status()["reason"], "RETRY_LIMIT_REQUIRES_REVIEW")

    def test_17_readback_failure_does_not_write(self):
        self.stage()
        self.a.read_failures = 1
        self.assertEqual(self.step(), "UNCERTAIN")
        self.assertEqual(self.a.calls, [])
        self.assertEqual(self.step(), "DONE")

    def test_18_postwrite_readback_failure_does_not_repeat(self):
        self.stage()
        self.a.post_read_failure = True
        self.assertEqual(self.step(), "UNCERTAIN")
        self.assertEqual(self.step(), "DONE")
        self.assertEqual(len(self.a.calls), 1)

    def test_19_same_official_id_foreign_owner_rejected(self):
        self.stage()
        self.a.seed_foreign("synthetic-user-1")
        self.assertEqual(self.step(), "HOLD")
        self.assertEqual(self.a.calls, [])

    def test_20_same_alias_different_subject_rejected(self):
        self.stage()
        self.a.alias_conflicts.add("synthetic-user-1")
        self.assertEqual(self.step(), "HOLD")
        self.assertEqual(self.a.calls, [])

    def test_21_duplicate_target_resolution_rejected(self):
        self.stage()
        self.a.ambiguous.add("synthetic-user-1")
        self.assertEqual(self.step(), "HOLD")
        self.assertEqual(self.a.calls, [])

    def test_22_disabled_deleted_and_unproven_semantics_separate_holds(self):
        records = [
            record("disabled", lifecycle="DISABLED"),
            record("deleted", lifecycle="DELETED"),
            record("mfa", mfa_semantics="UNPROVEN"),
            record("recovery", recovery_semantics="UNPROVEN"),
            record("password", credential_semantics="UNPROVEN"),
        ]
        self.stage(records)
        out = self.finish()
        self.assertEqual(
            set(out["holdReasons"]),
            {
                "SOURCE_DISABLED",
                "SOURCE_DELETED",
                "MFA_SEMANTICS_UNPROVEN",
                "RECOVERY_CONSUMPTION_UNPROVEN",
                "CREDENTIAL_SEMANTICS_UNPROVEN",
            },
        )
        self.assertFalse(out["readyForIndependentFinalVerification"])
        self.assertEqual(self.a.calls, [])
        EVIDENCE["heldCoverage"] = out

    def test_23_incremental_full_population_and_noop(self):
        self.stage([record(), record("synthetic-user-2")])
        self.finish()
        self.stage(
            [
                record(),
                record("synthetic-user-2", revision="rev2"),
                record("synthetic-user-3"),
            ],
            run="delta",
            parent="initial",
        )
        out = self.finish("delta")
        self.assertEqual((out["added"], out["changed"], out["unchanged"]), (1, 1, 1))
        self.assertEqual(len(self.a.calls), 4)
        self.assertEqual([mode for _, mode in self.a.calls].count("UPDATE"), 1)
        self.finish("delta")
        self.assertEqual(len(self.a.calls), 4)
        EVIDENCE["incrementalCoverage"] = out

    def test_24_incremental_wrong_parent_watermark(self):
        self.stage()
        m, _ = manifest([record()], "delta", "initial")
        m["parent_watermark"] = "wrong"
        with self.assertRaisesRegex(ValueError, "PARENT_BOUNDARY_MISMATCH"):
            self.c.begin(m, sha(m))

    def test_25_missing_without_tombstone_rejected(self):
        self.stage([record(), record("gone")])
        self.finish()
        with self.assertRaisesRegex(
            ValueError, "MISSING_SOURCE_REQUIRES_EXPLICIT_TOMBSTONE"
        ):
            self.stage([record()], run="delta", parent="initial")

    def test_26_explicit_tombstone_never_deletes_or_resurrects(self):
        self.stage()
        self.finish()
        previous = dict(self.a.users["synthetic-user-1"])
        self.stage([record(lifecycle="DELETED")], run="delta", parent="initial")
        out = self.finish("delta")
        self.assertEqual(out["holdReasons"], {"SOURCE_DELETED": 1})
        self.assertEqual(len(self.a.calls), 1)
        self.assertEqual(self.a.users["synthetic-user-1"], previous)

    def test_27_stale_source_cannot_reset_consumed_code(self):
        self.stage()
        self.finish()
        self.a.consume("synthetic-user-1")
        self.stage(
            [
                record(
                    revision="rev2", recovery_semantics="USED_STATE_PRESERVED_VERIFIED"
                )
            ],
            run="delta",
            parent="initial",
        )
        self.assertEqual(self.step("delta"), "DONE")
        self.assertIn("synthetic-code-1", self.a.users["synthetic-user-1"]["used"])
        self.assertNotIn(
            "synthetic-code-1", self.a.users["synthetic-user-1"]["available"]
        )
        EVIDENCE["consumptionProtection"] = {
            "synthetic": True,
            "consumedBefore": 1,
            "consumedAfter": 1,
            "reactivatedCodes": 0,
        }

    def test_28_unproven_update_contract_holds_without_write(self):
        self.stage()
        self.finish()
        self.a.monotonic = False
        self.stage([record(revision="rev2")], run="delta", parent="initial")
        self.assertEqual(self.step("delta"), "HOLD")
        self.assertEqual(len(self.a.calls), 1)

    def test_29_update_late_outcome_cannot_be_blindly_retried(self):
        self.stage()
        self.finish()
        self.stage([record(revision="rev2")], run="delta", parent="initial")
        self.a.failures = ["LATE"]
        self.assertEqual(self.step("delta"), "UNCERTAIN")
        self.assertEqual(self.step("delta"), "UNCERTAIN")
        self.assertEqual(len(self.a.calls), 2)
        self.a.resolve_pending()
        self.assertEqual(self.step("delta"), "DONE")
        self.assertEqual(len(self.a.calls), 2)

    def test_30_cas_race_rejects_stale_write_then_preserves_consumption(self):
        self.stage()
        self.finish()
        self.stage([record(revision="rev2")], run="delta", parent="initial")
        self.a.race_on_mutation = True
        self.assertEqual(self.step("delta"), "UNCERTAIN")
        self.assertEqual(self.a.users["synthetic-user-1"]["digest"], sha(record()))
        self.assertEqual(self.step("delta"), "DONE")
        self.assertIn(
            "synthetic-code-consumed-concurrently",
            self.a.users["synthetic-user-1"]["used"],
        )

    def test_31_create_race_never_overwrites_foreign_account(self):
        self.stage()
        self.a.race_on_mutation = True
        self.assertEqual(self.step(), "UNCERTAIN")
        self.assertEqual(self.step(), "HOLD")
        self.assertEqual(
            self.a.users["synthetic-user-1"]["tenant"], "other-synthetic-tenant"
        )
        self.assertEqual(len(self.a.calls), 1)

    def test_32_sibling_receipt_does_not_authorize_ownership(self):
        self.stage()
        self.finish()
        self.stage([record(revision="rev2")], run="unrelated")
        self.assertEqual(self.step("unrelated"), "HOLD")
        self.assertEqual(len(self.a.calls), 1)

    def test_33_target_disabled_protected(self):
        self.stage()
        self.finish()
        self.a.users["synthetic-user-1"]["lifecycle"] = "DISABLED"
        self.stage([record(revision="rev2")], run="delta", parent="initial")
        self.assertEqual(self.step("delta"), "HOLD")
        self.assertEqual(len(self.a.calls), 1)

    def test_34_consumption_readback_unproven_blocks_noop(self):
        self.stage()
        self.finish()
        self.a.consumption_proven = False
        self.stage(run="delta", parent="initial")
        self.assertEqual(self.step("delta"), "HOLD")
        self.assertEqual(len(self.a.calls), 1)

    def test_35_write_window_must_be_valid(self):
        self.stage()
        self.a.window = False
        self.assertEqual(self.step(), "HOLD")
        self.assertEqual(self.a.calls, [])

    def test_36_successful_existing_same_issuer_verifier_integration(self):
        self.stage([record(), record("unbound")])
        self.finish()
        self.a.seed_foreign("approved-target-only")
        out = self.final(source_count=2, extras=("approved-target-only",))
        self.assertTrue(out["allOriginalSubjectsPreserved"])
        self.assertTrue(out["allMusicKeysAndOwnersPreserved"])
        self.assertFalse(out["credentialAndMfaEndToEndVerified"])
        self.assertEqual(out["sourceUsersWithoutMusicBinding"], 1)
        EVIDENCE["sameIssuerVerifier"] = out

    def test_37_final_held_record_cannot_pass_coverage(self):
        self.stage([record(mfa_semantics="UNPROVEN")])
        with self.assertRaisesRegex(ValueError, "UNRESOLVED_IMPORT_COHORT"):
            self.final()

    def test_38_final_requires_fresh_ownership(self):
        self.stage()
        self.finish()
        self.a.seed_foreign("synthetic-user-1")
        with self.assertRaisesRegex(ValueError, "FINAL_READBACK_CHANGED"):
            self.final()

    def test_39_final_duplicate_target_population_rejected(self):
        self.stage()
        self.finish()
        self.a.population_override = ["synthetic-user-1"] * 2
        with self.assertRaises(ValueError):
            self.final()

    def test_40_final_unapproved_extra_rejected(self):
        self.stage()
        self.finish()
        self.a.seed_foreign("unapproved")
        with self.assertRaises(ValueError):
            self.final()

    def test_41_final_business_owner_change_rejected(self):
        self.stage()
        self.finish()
        with self.assertRaises(ValueError):
            self.final(after=bindings(owner="22222222-2222-2222-2222-222222222222"))

    def test_42_final_phone_binding_loss_rejected(self):
        self.stage()
        self.finish()
        with self.assertRaises(ValueError):
            self.final(after="\n".join(bindings().splitlines()[:2]) + "\n")

    def test_43_final_independent_count_mismatch(self):
        self.stage()
        self.finish()
        with self.assertRaises(ValueError):
            self.final(phoneRows=2)

    def test_44_final_window_changed_rejected(self):
        self.stage()
        self.finish()
        self.a.final_window = False
        with self.assertRaisesRegex(ValueError, "FINAL_IDENTITY_WINDOW_NOT_CONTINUOUS"):
            self.final()

    def test_45_duplicate_dispatch_lock_prevents_write(self):
        self.stage()
        with exclusive(self.path):
            with self.assertRaisesRegex(ValueError, "COORDINATOR_BUSY"):
                self.step()
        self.assertEqual(self.a.calls, [])

    def test_46_completion_cursor_does_not_skip_hold(self):
        self.stage([record("a", lifecycle="DISABLED"), record("b"), record("c")])
        out = self.finish()
        self.assertEqual(out["states"], {"HOLD": 1, "DONE": 2})
        self.assertEqual(out["completedThroughOrdinal"], -1)
        self.assertEqual(out["completedThroughBatch"], -1)

    def test_47_completed_receipt_cannot_be_modified_by_repeat(self):
        self.stage()
        self.finish()
        proof = self.status()["proof"]
        self.step()
        self.assertEqual(self.status()["proof"], proof)
        self.assertEqual(len(self.a.calls), 1)

    def test_48_empty_cohort_cannot_claim_final_coverage(self):
        self.stage([])
        self.assertFalse(self.finish()["readyForIndependentFinalVerification"])

    def test_49_malformed_boolean_is_not_truthy_permission(self):
        self.stage()
        inspect = self.a.inspect

        def malformed(*args):
            return inspect(*args) | {"write_window_valid": "false"}

        self.a.inspect = malformed
        self.assertEqual(self.step(), "UNCERTAIN")
        self.assertEqual(self.a.calls, [])

    def test_50_normalized_state_never_contains_synthetic_factor_values(self):
        self.stage()
        self.finish()
        self.a.consume("synthetic-user-1")
        self.assertNotIn(b"synthetic-code-1", self.path.read_bytes())
        self.assertNotIn(b"synthetic-code-2", self.path.read_bytes())

    def test_51_first_import_preserves_source_consumed_codes(self):
        r = record(recovery_semantics="USED_STATE_PRESERVED_VERIFIED")
        self.a.source_used_by_handle[r["payload_handle"]] = {"synthetic-code-1"}
        self.stage([r])
        self.finish()
        self.assertIn("synthetic-code-1", self.a.users[r["subject"]]["used"])
        self.assertNotIn("synthetic-code-1", self.a.users[r["subject"]]["available"])

    def test_52_target_password_or_factor_changes_are_not_overwritten(self):
        self.stage()
        self.finish()
        self.a.target_changes = "UNPROVEN"
        self.stage([record(revision="rev2")], run="delta", parent="initial")
        self.assertEqual(self.step("delta"), "HOLD")
        self.assertEqual(len(self.a.calls), 1)

    def test_53_wrong_target_environment_rejected(self):
        self.stage()
        self.a.target_ref = "another-environment"
        self.assertEqual(self.step(), "UNCERTAIN")
        self.assertEqual(self.a.calls, [])

    def test_54_source_reactivation_requires_review(self):
        self.stage([record(lifecycle="DELETED")])
        self.stage(run="delta", parent="initial")
        out = self.finish("delta")
        self.assertEqual(out["holdReasons"], {"SOURCE_REACTIVATION_REQUIRES_REVIEW": 1})
        self.assertEqual(self.a.calls, [])

    def test_55_incremental_target_environment_change_rejected(self):
        self.stage()
        m, _ = manifest([record()], "delta", "initial")
        m["target_ref"] = "another-environment"
        with self.assertRaisesRegex(ValueError, "PARENT_BOUNDARY_MISMATCH"):
            self.c.begin(m, sha(m))

    def test_56_reactivation_hold_not_erased_by_another_delta(self):
        self.stage([record(lifecycle="DELETED")])
        self.stage(run="delta", parent="initial")
        self.stage(run="delta2", parent="delta")
        out = self.finish("delta2")
        self.assertEqual(out["holdReasons"], {"SOURCE_REACTIVATION_REQUIRES_REVIEW": 1})
        self.assertEqual(self.a.calls, [])

    def test_57_final_adapter_error_is_sanitized(self):
        self.stage()
        self.finish()

        def failed():
            raise RuntimeError("SYNTHETIC_PRIVATE_ERROR_MUST_NOT_ESCAPE")

        self.a.population = failed
        with self.assertRaisesRegex(
            ValueError, "^TARGET_POPULATION_READBACK_UNAVAILABLE$"
        ):
            self.final()

    def test_58_replay_verified_mfa_with_consumed_source_is_idempotent(self):
        r = record(
            mfa_semantics="TRANSFER_VERIFIED",
            recovery_semantics="USED_STATE_PRESERVED_VERIFIED",
        )
        self.a.source_used_by_handle[r["payload_handle"]] = {"synthetic-code-1"}
        self.stage([r])
        self.finish()
        self.a.consume(r["subject"], "synthetic-code-2")
        self.stage([r], run="delta", parent="initial")
        self.finish("delta")
        self.assertEqual(self.a.users[r["subject"]]["available"], set())
        self.assertEqual(len(self.a.calls), 1)

    def test_59_uncertain_first_item_cannot_starve_later_ready_items(self):
        self.stage([record("a"), record("b"), record("c")])
        self.a.failures = ["LATE"]
        first = self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(first["states"], {"UNCERTAIN": 1, "READY": 2})
        self.c.close()
        self.c = Coordinator(self.path)  # rotation survives process restart
        second = self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(second["states"], {"UNCERTAIN": 1, "DONE": 1, "READY": 1})
        third = self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(third["states"], {"UNCERTAIN": 1, "DONE": 2})
        before_reads = len(self.a.reads)
        before_writes = len(self.a.calls)
        fourth = self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(self.a.reads[before_reads:], ["a"])
        self.assertEqual(len(self.a.calls), before_writes)  # still pending: read only
        self.assertEqual(fourth["completedThroughOrdinal"], -1)
        self.assertFalse(fourth["readyForIndependentFinalVerification"])
        EVIDENCE["fairDispatchBeforeResolution"] = fourth
        self.a.resolve_pending()
        final = self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(final["states"], {"DONE": 3})
        self.assertEqual(len(self.a.calls), 3)
        EVIDENCE["fairDispatchAfterResolution"] = final

    def test_60_multiple_uncertain_items_each_receive_periodic_readback(self):
        self.stage([record("a"), record("b"), record("c")])
        self.a.failures = ["LATE", "LATE"]
        for _ in range(3):
            self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(
            self.c.report("initial")["states"], {"UNCERTAIN": 2, "DONE": 1}
        )
        before = len(self.a.reads)
        for _ in range(4):
            self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(self.a.reads[before:], ["a", "b", "a", "b"])
        self.assertEqual(len(self.a.calls), 3)

    def test_61_dispatch_crash_skips_temporarily_but_never_loses_job(self):
        self.stage([record("a"), record("b")])
        original = self.c.step

        def crash(*_args, **_kwargs):
            raise InterruptedError("SYNTHETIC_CRASH_AFTER_SCHEDULING")

        self.c.step = crash
        with self.assertRaises(InterruptedError):
            self.c.advance("initial", self.a, max_jobs=1)
        self.c.close()
        self.c = Coordinator(self.path)
        self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(self.status(subject="a")["status"], "READY")
        self.assertEqual(self.status(subject="b")["status"], "DONE")
        final = self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(final["states"], {"DONE": 2})
        self.assertEqual(len(self.a.calls), 2)

    def test_62_dispatch_cursor_not_a_completion_cursor(self):
        self.stage([record("a", lifecycle="DISABLED"), record("b"), record("c")])
        out = self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(out["nextDispatchOrdinal"], 2)
        self.assertEqual(out["completedThroughOrdinal"], -1)
        out = self.c.advance("initial", self.a, max_jobs=1)
        self.assertEqual(out["states"], {"HOLD": 1, "DONE": 2})
        self.assertFalse(out["readyForIndependentFinalVerification"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
