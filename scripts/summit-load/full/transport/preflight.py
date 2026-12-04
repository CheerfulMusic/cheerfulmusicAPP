#!/usr/bin/env python3
"""Read-only gate checker. Never starts or stops a process or writes files."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import zipfile
from datetime import datetime, timezone

HEX64 = re.compile(r"^[0-9a-f]{64}$")
HEX40 = re.compile(r"^[0-9a-f]{40}$")
V76_FORMAT = "qf-c-v76-regression-handoff-v1"
AUTH_FORMAT = "qf-summit-c-run-authorization-v1"
NET_FORMAT = "qf-summit-network-namespace-v1"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def load_json(path: Path) -> dict:
    if path.is_symlink() or not path.is_file():
        raise ValueError("evidence must be a regular non-symlink file")
    value = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(value, dict):
        raise ValueError("evidence root must be an object")
    return value


def verify_release_jar(jar: Path, expected_commit: str, expected_sha: str) -> dict:
    if not HEX40.fullmatch(expected_commit.lower()) or not HEX64.fullmatch(expected_sha.lower()):
        raise ValueError("candidate identity must use full Git and SHA-256 values")
    if jar.is_symlink() or not jar.is_file():
        raise ValueError("candidate JAR must be a regular non-symlink file")
    actual_sha = sha256(jar)
    if actual_sha != expected_sha.lower():
        raise ValueError("candidate JAR digest mismatch")
    try:
        with zipfile.ZipFile(jar) as archive:
            release = archive.read("BOOT-INF/classes/release-commit.txt").decode("ascii").strip().lower()
    except (KeyError, OSError, zipfile.BadZipFile, UnicodeError) as exc:
        raise ValueError("candidate JAR has no readable release-commit marker") from exc
    if release != expected_commit.lower():
        raise ValueError("embedded release commit mismatch")
    return {"path": str(jar.resolve()), "bytes": jar.stat().st_size, "sha256": actual_sha,
            "releaseCommit": release}


def verify_v76(path: Path, expected_sha: str, expected_commit: str) -> dict:
    if sha256(path) != expected_sha.lower():
        raise ValueError("V76 receipt digest mismatch")
    receipt = load_json(path)
    if receipt.get("format") != V76_FORMAT or receipt.get("status") != "PASS_LOCAL_SYNTHETIC_REGRESSION":
        raise ValueError("V76 receipt format or status is not an accepted pass")
    candidate = receipt.get("candidate", {})
    if candidate.get("commit", "").lower() != expected_commit.lower():
        raise ValueError("V76 receipt is not bound to the final candidate commit")
    if candidate.get("baselineIsAncestor") is not True or candidate.get("diffCheck") != "PASS":
        raise ValueError("V76 source ancestry/diff gate is not proven")
    integration = receipt.get("integration", {})
    suites = integration.get("suites", [])
    if not suites:
        raise ValueError("V76 integration suite list is missing")
    totals = {name: sum(int(row.get(name, 0)) for row in suites)
              for name in ("tests", "failures", "errors", "skipped")}
    if totals != {"tests": 78, "failures": 0, "errors": 0, "skipped": 0}:
        raise ValueError("V76 totals must be exactly 78/0/0/0 for the final commit")
    schemas = receipt.get("schemaBootstrap", {}).get("schemas", [])
    if len(schemas) != 2:
        raise ValueError("V76 must provide both isolated schemas")
    for schema in schemas:
        if (schema.get("flywayVersion") != 76 or schema.get("flywayValidation") != "PASS"
                or schema.get("coreTableCount") != 124 or schema.get("businessTablesEmpty") is not True
                or schema.get("writerActivated") is not True or schema.get("failures") != 0
                or schema.get("errors") != 0 or schema.get("skipped") != 0):
            raise ValueError("V76 schema activation/readiness evidence failed")
    return {"path": str(path.resolve()), "sha256": expected_sha.lower(),
            "commit": expected_commit.lower(), "tests": totals["tests"], "failures": 0,
            "errors": 0, "skipped": 0, "flywayVersion": 76, "schemas": 2}


def verify_namespace(path: Path, expected_sha: str) -> dict:
    if not HEX64.fullmatch(expected_sha.lower()) or sha256(path) != expected_sha.lower():
        raise ValueError("network namespace receipt digest mismatch")
    receipt = load_json(path)
    expected_hosts = {"api.kie.ai", "api.acemusic.ai", "media.summit.invalid"}
    if (receipt.get("format") != NET_FORMAT or receipt.get("verified") is not True
            or receipt.get("interfaces") != ["lo"] or receipt.get("defaultRoute") is not None
            or receipt.get("fixtureAddress") != "203.0.113.1"
            or set(receipt.get("hosts", {})) != expected_hosts
            or set(receipt.get("hosts", {}).values()) != {"203.0.113.1"}):
        raise ValueError("isolated loopback-only network namespace is not proven")
    return {"path": str(path.resolve()), "sha256": expected_sha.lower(),
            "namespaceInode": receipt.get("networkNamespaceInode"), "externalEgress": "FENCED_NO_DEFAULT_ROUTE"}


def verify_authorization(path: Path, expected_commit: str, expected_jar_sha: str,
                         expected_v76_sha: str, expected_net_sha: str,
                         expected_profile: str) -> dict:
    receipt = load_json(path)
    if receipt.get("format") != AUTH_FORMAT or receipt.get("status") != "APPROVED_ISOLATED_RUN":
        raise ValueError("isolated-run authorization missing or not approved")
    binds = receipt.get("candidate", {})
    expected = {"commit": expected_commit.lower(), "jarSha256": expected_jar_sha.lower(),
                "v76ReceiptSha256": expected_v76_sha.lower(), "networkReceiptSha256": expected_net_sha.lower()}
    for key, value in expected.items():
        if str(binds.get(key, "")).lower() != value:
            raise ValueError("run authorization does not bind all final evidence digests")
    if receipt.get("scenarioProfileId") != expected_profile:
        raise ValueError("run authorization does not bind the selected fixed-delay scenario")
    resources = receipt.get("resourceLease", {})
    if (resources.get("approved") is not True or float(resources.get("minimumFreeMemoryGiB", 0)) < 2.0
            or resources.get("externalNetwork") != "FENCED_NO_DEFAULT_ROUTE"
            or not resources.get("runId") or not resources.get("allowedPorts")):
        raise ValueError("isolated resource lease is absent or below the safety floor")
    expiry = resources.get("expiresUtc")
    if not expiry:
        raise ValueError("resource lease has no expiry")
    try:
        expiry_time = datetime.fromisoformat(expiry.replace("Z", "+00:00"))
    except ValueError as exc:
        raise ValueError("resource lease expiry is invalid") from exc
    if expiry_time.tzinfo is None or expiry_time <= datetime.now(timezone.utc):
        raise ValueError("resource lease is expired")
    return {"path": str(path.resolve()), "runId": resources["runId"],
            "minimumFreeMemoryGiB": float(resources["minimumFreeMemoryGiB"]),
            "expiresUtc": expiry_time.astimezone(timezone.utc).isoformat()}


def verify_repo(repo: Path, expected_commit: str) -> dict:
    result = subprocess.run(["git", "-C", str(repo), "rev-parse", "HEAD"], check=True,
                            capture_output=True, text=True, timeout=5)
    head = result.stdout.strip().lower()
    if head != expected_commit.lower():
        raise ValueError("source worktree HEAD does not match final artifact commit")
    return {"path": str(repo.resolve()), "head": head}


def check(args: argparse.Namespace) -> dict:
    jar = verify_release_jar(args.artifact, args.commit, args.jar_sha256)
    repo = verify_repo(args.repo, args.commit)
    v76 = verify_v76(args.v76_receipt, args.v76_sha256, args.commit)
    namespace = verify_namespace(args.namespace_receipt, args.namespace_sha256)
    authorization = verify_authorization(args.authorization, args.commit, args.jar_sha256,
                                         args.v76_sha256, args.namespace_sha256, args.profile_id)
    return {"format": "qf-summit-c-preflight-v1", "ready": True, "mode": "READ_ONLY_CHECK",
            "candidate": jar, "repo": repo, "v76": v76, "network": namespace,
            "authorization": authorization, "servicesStarted": False}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="perform only read-only gate checks")
    parser.add_argument("--artifact", type=Path)
    parser.add_argument("--commit")
    parser.add_argument("--jar-sha256")
    parser.add_argument("--repo", type=Path)
    parser.add_argument("--v76-receipt", type=Path)
    parser.add_argument("--v76-sha256")
    parser.add_argument("--namespace-receipt", type=Path)
    parser.add_argument("--namespace-sha256")
    parser.add_argument("--authorization", type=Path)
    parser.add_argument("--profile-id")
    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    required = ("artifact", "commit", "jar_sha256", "repo", "v76_receipt", "v76_sha256",
                "namespace_receipt", "namespace_sha256", "authorization")
    required = required + ("profile_id",)
    if not args.check:
        print(json.dumps({"mode": "PLAN_ONLY", "checks": [
            "final JAR digest and embedded release commit", "source worktree exact HEAD",
            "same-commit V76: 78 tests, 0 failures/errors/skips, two validated V76 schemas",
            "loopback-only Linux network namespace with no default route",
            "unexpired resource authorization bound to all evidence SHAs and >=2GiB free memory"],
            "wouldNotDo": ["start or stop any process", "open a database", "send HTTP", "run load"]}, indent=2))
        return 0
    missing = [name for name in required if getattr(args, name) is None]
    if missing:
        parser.error("--check requires: " + ", ".join("--" + name.replace("_", "-") for name in missing))
    try:
        print(json.dumps(check(args), indent=2, allow_nan=False))
        return 0
    except (OSError, ValueError, subprocess.SubprocessError, json.JSONDecodeError, zipfile.BadZipFile) as exc:
        print(json.dumps({"ready": False, "reason": str(exc), "servicesStarted": False}), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
