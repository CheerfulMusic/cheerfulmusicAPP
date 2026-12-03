"""Verify the same-domain identity migration using ID-only projections from the private cutover window."""

import argparse
import json
from collections import Counter
from contextlib import ExitStack
from pathlib import Path

from identity_projection import (
    CREATOR,
    HASH,
    SOURCE,
    TABLES,
    digest,
    fail_unless,
    rows,
    subjects,
)


def binding_owners(stream, eligible_keys):
    owners = {}
    by_table = {}
    unique_creator = set()
    for table, key, creator in rows(
        stream, ["binding_table", "subject_hash", "creator_id"]
    ):
        fail_unless(
            table in TABLES and HASH.fullmatch(key) and CREATOR.fullmatch(creator),
            "invalid binding projection",
        )
        fail_unless(
            key in eligible_keys, "music account omitted from original issuer cohort"
        )
        fail_unless(
            (table, key) not in by_table and (table, creator) not in unique_creator,
            "binding uniqueness differs",
        )
        fail_unless(
            owners.setdefault(key, creator) == creator,
            "one subject is linked to different music accounts",
        )
        by_table[table, key] = creator
        unique_creator.add((table, creator))
    fail_unless(bool(by_table), "no music bindings")
    return by_table


def verify(source, target, imported, extras, before, after, control):
    fail_unless(
        isinstance(control.get("runId"), str) and bool(control["runId"].strip()),
        "missing import run",
    )
    fail_unless(
        control.get("sourceIssuer") == SOURCE == control.get("targetIssuer"),
        "both endpoints must attest the original music issuer",
    )
    old = subjects(source)
    new = subjects(target)
    extra = subjects(extras)
    fail_unless(
        bool(old) and old.isdisjoint(extra) and new == old | extra,
        "target population differs from source plus approved target-only IDs",
    )
    seen = set()
    for old_id, new_id in rows(imported, ["source_subject", "target_subject"]):
        fail_unless(
            old_id == new_id and old_id in old and old_id not in seen,
            "import did not preserve this subject exactly once",
        )
        seen.add(old_id)
    fail_unless(seen == old, "missing verified import")
    allowed = {digest(SOURCE, sub) for sub in old}
    original = binding_owners(before, allowed)
    final = binding_owners(after, allowed)
    fail_unless(
        original == final,
        "subject or owner changed in the protected business identity snapshot",
    )
    kinds = Counter(t for t, _ in final)
    counts = {
        "sourceUsers": len(old),
        "targetUsersObserved": len(new),
        "approvedExtraTargetUsers": len(extra),
        "oidcRows": kinds["creator_oidc_identity"],
        "phoneRows": kinds["creator_phone_binding"],
    }
    for key, count in counts.items():
        fail_unless(
            type(control.get(key)) is int and control[key] == count,
            "independent count differs: " + key,
        )
    bound_keys = {key for _, key in final}
    return {
        **counts,
        "boundSubjects": len(bound_keys),
        "uniqueCreators": len(set(final.values())),
        "sourceUsersWithoutMusicBinding": len(old) - len(bound_keys),
        "runId": control["runId"],
        "issuer": SOURCE,
        "allOriginalSubjectsPreserved": True,
        "allMusicKeysAndOwnersPreserved": True,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    inputs = (
        "source",
        "target",
        "verified-imports",
        "target-extras",
        "bindings-before",
        "bindings-after",
    )
    for key in inputs:
        parser.add_argument("--" + key, required=True, type=Path)
    parser.add_argument("--control", required=True, type=Path)
    args = vars(parser.parse_args())
    with ExitStack() as stack:
        streams = [
            stack.enter_context(
                args[key.replace("-", "_")].open(encoding="utf-8", newline="")
            )
            for key in inputs
        ]
        result = verify(*streams, json.loads(args["control"].read_bytes()))
    print(json.dumps(result))


if __name__ == "__main__":
    main()
