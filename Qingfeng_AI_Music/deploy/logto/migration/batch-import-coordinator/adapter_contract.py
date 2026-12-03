"""Internal contract only; no official export fields or API endpoints are assumed.

The normalized records never contain passwords/hashes, MFA material or recovery codes.
The eventual adapter owns private decoding, private payload handles, supported API calls,
version capabilities and independently authenticated operation/readback evidence.
"""

from typing import Protocol


class PrivateManagementAdapter(Protocol):
    def inspect(self, record: dict, manifest: dict, intent: str) -> dict:
        """Authoritatively resolve exact official ID AND aliases, lifecycle, ownership,
        current consumption state, pinned source and continuous exclusive write window.
        Pin the exact target environment using manifest.target_ref, not the shared issuer.
        Independently classify changes since the last proven import: only unchanged or
        verified consumption-only changes are safe. Target password/factor/alias edits
        must be held for reconciliation, never overwritten from an older source export.
        Intent provenance must come from independent trusted operation evidence, never
        from an editable user profile field or an ID/email/name match alone.
        operation_final_not_applied must exclude queued/late execution; absence alone
        cannot establish this. Unknown -> False. No response/error may expose secrets.
        """
        ...

    def mutate(
        self,
        record: dict,
        manifest: dict,
        intent: str,
        *,
        mode: str,
        expected_revision: str | None,
        preserve_consumption: bool,
        never_enable_or_resurrect: bool,
    ) -> None:
        """Atomically enforce exclusive window, unique original ID/aliases and CREATE
        absence or UPDATE CAS. No blind upsert. Repeated intent is idempotent.
        UPDATE requires a version-verified monotonic credential/MFA-state merge:
        an already consumed/revoked recovery factor may never become usable again.
        If the supported API cannot prove this contract, reject without writing.
        Reply alone is insufficient; coordinator independently inspects afterward.
        """
        ...

    def population(self) -> tuple[list[str], str, str]:
        """Independently exhaust target pagination with a pinned population watermark
        and evidence artifact SHA. Preserve duplicates so final verifier can reject.
        Return only original IDs; no email/profile/password/factor material.
        """
        ...

    def confirm_frozen_window(self, manifest: dict, target_watermark: str) -> bool:
        """Prove source remained pinned and target identity writes remained exclusively
        fenced throughout final per-ID readback + complete population collection.
        Coordinator's own authorized writes are the only exception during import.
        """
        ...


class PendingOfficialAdapter:
    """Explicit fail-closed placeholder. NOT a runnable real-account importer."""

    def __getattr__(self, _name):
        raise NotImplementedError(
            "OFFICIAL_EXPORT_AND_MANAGEMENT_CAPABILITIES_NOT_VERIFIED"
        )
