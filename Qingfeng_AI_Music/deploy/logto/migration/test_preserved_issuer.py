"""Use synthetic ID projections to check the alias-free, same-issuer verification path."""

import csv
import io
import json

from verify_preserved_issuer import SOURCE, digest, verify


def stream(header, data):
    result = io.StringIO(newline="")
    csv.writer(result).writerows([header, *data])
    result.seek(0)
    return result


def user_stream(names):
    return stream(["subject"], [(name,) for name in names])


oidc = "creator_oidc_identity"
phone = "creator_phone_binding"
owner_a = "11111111-1111-1111-1111-111111111111"
owner_b = "22222222-2222-2222-2222-222222222222"
k = digest(SOURCE, "original-user")
assert k != digest("https://hslzwz.logto.app/oidc", "original-user")
control = dict(
    runId="fixture",
    sourceIssuer=SOURCE,
    targetIssuer=SOURCE,
    sourceUsers=2,
    targetUsersObserved=3,
    approvedExtraTargetUsers=1,
    oidcRows=1,
    phoneRows=1,
)
bindings = [(oidc, k, owner_a), (phone, k, owner_a)]
old = ["original-user", "unbound-user"]
new = [*old, "fixture-only"]
pairs = list(zip(old, old))
header = ["binding_table", "subject_hash", "creator_id"]


def run(
    target=new,
    imported=pairs,
    extras=("fixture-only",),
    before=bindings,
    after=bindings,
    count=control,
):
    return verify(
        user_stream(old),
        user_stream(target),
        stream(["source_subject", "target_subject"], imported),
        user_stream(extras),
        stream(header, before),
        stream(header, after),
        count,
    )


report = run()
assert (
    report["allMusicKeysAndOwnersPreserved"]
    and report["sourceUsersWithoutMusicBinding"] == 1
)
assert report["uniqueCreators"] == report["boundSubjects"] == 1
checks = [
    "same-domain original ID keeps OIDC and phone owner",
    "unbound Cloud user and explicit target-only account",
]
negatives = {
    "wrong original issuer": dict(
        count=dict(control, sourceIssuer="https://hslzwz.logto.app/oidc")
    ),
    "different final issuer": dict(
        count=dict(control, targetIssuer="https://id.cheerfulmusic.com/oidc")
    ),
    "missing independent target readback": dict(target=new[1:]),
    "unapproved extra target account": dict(extras=()),
    "duplicate target": dict(target=new + new[:1]),
    "renamed subject": dict(imported=[(old[0], new[2]), pairs[1]]),
    "missing verified import": dict(imported=pairs[1:]),
    "one duplicated import": dict(imported=pairs + pairs[:1]),
    "other issuer generated the business key": dict(
        before=[(oidc, digest("https://hslzwz.logto.app/oidc", old[0]), owner_a)]
    ),
    "original owner changed": dict(after=[(oidc, k, owner_b), (phone, k, owner_b)]),
    "phone binding disappeared": dict(after=bindings[:1]),
    "conflicting owners across binding tables": dict(
        after=[(oidc, k, owner_a), (phone, k, owner_b)]
    ),
    "independent count disagrees": dict(count=dict(control, phoneRows=2)),
}
for label, args in negatives.items():
    try:
        run(**args)
    except ValueError:
        checks.append(label)
    else:
        raise AssertionError(label)
print(
    json.dumps(
        {
            "synthetic": True,
            "passed": True,
            "checks": checks,
            "successfulExample": report,
        },
        indent=2,
    )
)
