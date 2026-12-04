#!/usr/bin/env python3
"""Scan the third-party libraries inside a Spring Boot executable JAR against OSV.

Coordinates are read from each bundled JAR's META-INF/maven/*/pom.properties, so
the report reflects the bytes actually shipped rather than the resolved POM tree.

Usage:
    python3 scripts/scan-jar-dependencies.py path/to/app.jar [--json out.json]

Exit status is 1 when any critical or high advisory is found, 0 otherwise.
Network access to https://api.osv.dev is required.
"""

from __future__ import annotations

import argparse
import io
import json
import sys
import time
import urllib.error
import urllib.request
import zipfile

OSV_BATCH_URL = "https://api.osv.dev/v1/querybatch"
OSV_QUERY_URL = "https://api.osv.dev/v1/query"
SEVERITY_ORDER = ["CRITICAL", "HIGH", "MODERATE", "MEDIUM", "LOW"]


def read_coordinates(jar_bytes: bytes) -> tuple[str, str, str] | None:
    try:
        with zipfile.ZipFile(io.BytesIO(jar_bytes)) as nested:
            for name in nested.namelist():
                if not name.startswith("META-INF/maven/") or not name.endswith("/pom.properties"):
                    continue
                text = nested.read(name).decode("utf-8", "replace")
                props = {}
                for line in text.splitlines():
                    line = line.strip()
                    if not line or line.startswith("#") or "=" not in line:
                        continue
                    key, value = line.split("=", 1)
                    props[key.strip()] = value.strip()
                group = props.get("groupId")
                artifact = props.get("artifactId")
                version = props.get("version")
                if group and artifact and version:
                    return group, artifact, version
    except zipfile.BadZipFile:
        return None
    return None


def collect_libraries(jar_path: str) -> list[dict]:
    libraries = []
    with zipfile.ZipFile(jar_path) as outer:
        for name in sorted(outer.namelist()):
            if not name.startswith("BOOT-INF/lib/") or not name.endswith(".jar"):
                continue
            coordinates = read_coordinates(outer.read(name))
            if coordinates is None:
                libraries.append({"jar": name, "group": None, "artifact": None, "version": None})
                continue
            group, artifact, version = coordinates
            libraries.append(
                {"jar": name, "group": group, "artifact": artifact, "version": version}
            )
    return libraries


def post_json(url: str, payload: dict, attempts: int = 3) -> dict:
    body = json.dumps(payload).encode("utf-8")
    last_error: Exception | None = None
    for attempt in range(attempts):
        request = urllib.request.Request(
            url, data=body, headers={"Content-Type": "application/json"}
        )
        try:
            with urllib.request.urlopen(request, timeout=120) as response:
                return json.loads(response.read().decode("utf-8"))
        except (urllib.error.URLError, TimeoutError) as error:  # pragma: no cover - network
            last_error = error
            time.sleep(2 * (attempt + 1))
    raise RuntimeError(f"OSV request failed: {last_error}")


def severity_of(vulnerability: dict) -> str:
    database_specific = vulnerability.get("database_specific") or {}
    severity = database_specific.get("severity")
    if isinstance(severity, str):
        return severity.upper()
    for entry in vulnerability.get("severity") or []:
        if entry.get("type") == "CVSS_V3":
            score = float(entry.get("score", "0").split("/")[0]) if entry.get("score") else 0.0
            if score >= 9.0:
                return "CRITICAL"
            if score >= 7.0:
                return "HIGH"
            if score >= 4.0:
                return "MODERATE"
            return "LOW"
    return "UNKNOWN"


def query_osv(libraries: list[dict]) -> dict[str, list[dict]]:
    queries = []
    keys = []
    for library in libraries:
        if library["group"] is None:
            continue
        key = f"{library['group']}:{library['artifact']}:{library['version']}"
        if key in keys:
            continue
        keys.append(key)
        queries.append(
            {
                "package": {
                    "name": f"{library['group']}:{library['artifact']}",
                    "ecosystem": "Maven",
                },
                "version": library["version"],
            }
        )
    results: dict[str, list[dict]] = {key: [] for key in keys}
    for start in range(0, len(queries), 1000):
        batch = queries[start : start + 1000]
        response = post_json(OSV_BATCH_URL, {"queries": batch})
        for key, item in zip(keys[start : start + 1000], response.get("results", [])):
            results[key] = item.get("vulns", [])
    return results


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("jar")
    parser.add_argument("--json", dest="json_path")
    args = parser.parse_args()

    libraries = collect_libraries(args.jar)
    findings = query_osv(libraries)

    severity_counts = {name: 0 for name in SEVERITY_ORDER}
    advisory_ids: set[str] = set()
    vulnerable = []
    for key, vulnerabilities in findings.items():
        if not vulnerabilities:
            continue
        entries = []
        for vulnerability in vulnerabilities:
            severity = severity_of(vulnerability)
            severity_counts[severity] = severity_counts.get(severity, 0) + 1
            advisory_ids.add(vulnerability["id"])
            entries.append(
                {
                    "id": vulnerability["id"],
                    "severity": severity,
                    "summary": vulnerability.get("summary", ""),
                }
            )
        vulnerable.append({"package": key, "advisories": entries})

    total_advisories = sum(len(item["advisories"]) for item in vulnerable)
    report = {
        "jar": args.jar,
        "libraries": len(libraries),
        "unidentified": [item["jar"] for item in libraries if item["group"] is None],
        "vulnerableLibraries": len(vulnerable),
        "advisories": total_advisories,
        "uniqueAdvisories": len(advisory_ids),
        "severity": severity_counts,
        "findings": sorted(vulnerable, key=lambda item: item["package"]),
    }

    print(f"JAR: {args.jar}")
    print(f"libraries: {len(libraries)}  vulnerable: {len(vulnerable)}  advisories: {total_advisories}")
    print(
        "severity: "
        + "  ".join(f"{name}={severity_counts.get(name, 0)}" for name in SEVERITY_ORDER)
    )
    for item in report["findings"]:
        print(f"- {item['package']}")
        for advisory in item["advisories"]:
            print(f"    {advisory['severity']:<8} {advisory['id']}  {advisory['summary'][:90]}")

    if args.json_path:
        with open(args.json_path, "w", encoding="utf-8") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=2)
        print(f"report written: {args.json_path}")

    return 1 if severity_counts.get("CRITICAL") or severity_counts.get("HIGH") else 0


if __name__ == "__main__":
    sys.exit(main())
