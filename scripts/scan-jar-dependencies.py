#!/usr/bin/env python3
"""Scan the third-party libraries inside a Spring Boot executable JAR against OSV.

Coordinates come from bundled Maven metadata or matching bytes in the Maven cache.

Usage:
    python3 scripts/scan-jar-dependencies.py path/to/app.jar [--json out.json]

Exit status is 1 for critical/high advisories, 2 for incomplete identification or
unknown severity, and 0 for a complete scan without critical/high advisories.
Network access to https://api.osv.dev is required.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from urllib.parse import quote

OSV_BATCH_URL = "https://api.osv.dev/v1/querybatch"
SEVERITY_ORDER = ["CRITICAL", "HIGH", "MODERATE", "LOW", "UNKNOWN"]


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


def cached_coordinates(repository, names):
    matches = {}
    for path in repository.rglob("*.jar"):
        if path.name not in names:
            continue
        parts = path.relative_to(repository).parts
        if len(parts) < 4:
            continue
        coordinate = (".".join(parts[:-3]), parts[-3], parts[-2])
        matches.setdefault(hashlib.sha256(path.read_bytes()).digest(), set()).add(coordinate)
    # Spring Boot embeds its jarmode JAR inside the Maven plugin's loader tools.
    for path in repository.glob("org/springframework/boot/spring-boot-loader-tools/*/*.jar"):
        with zipfile.ZipFile(path) as loader:
            for name in loader.namelist():
                if name.startswith("META-INF/jarmode/") and name.endswith(".jar"):
                    coordinate = ("org.springframework.boot", Path(name).stem, path.parent.name)
                    matches.setdefault(hashlib.sha256(loader.read(name)).digest(), set()).add(coordinate)
    return matches


def collect_libraries(jar_path: str, repository: Path | None = None) -> list[dict]:
    libraries = []
    with zipfile.ZipFile(jar_path) as outer:
        names = {Path(n).name for n in outer.namelist() if n.startswith("BOOT-INF/lib/")}
        cached = cached_coordinates(repository, names) if repository is not None else {}
        for name in sorted(outer.namelist()):
            if not name.startswith("BOOT-INF/lib/") or not name.endswith(".jar"):
                continue
            raw = outer.read(name)
            coordinates = read_coordinates(raw)
            if coordinates is None:
                candidates = cached.get(hashlib.sha256(raw).digest(), set())
                if len(candidates) == 1:
                    coordinates = next(iter(candidates))
            if coordinates is None:
                libraries.append({"jar": name, "group": None, "artifact": None, "version": None})
                continue
            group, artifact, version = coordinates
            libraries.append(
                {"jar": name, "group": group, "artifact": artifact, "version": version}
            )
    return libraries


def read_json(url: str, payload: dict | None = None, attempts: int = 3) -> dict:
    body = json.dumps(payload).encode("utf-8") if payload is not None else None
    last_error: Exception | None = None
    for attempt in range(attempts):
        request = urllib.request.Request(
            url, data=body, headers={"Content-Type": "application/json"}
        )
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return json.loads(response.read().decode("utf-8"))
        except (urllib.error.URLError, TimeoutError) as error:  # pragma: no cover - network
            last_error = error
            time.sleep(2 * (attempt + 1))
    raise RuntimeError(f"OSV request failed: {last_error}")


def severity_of(vulnerability: dict) -> str:
    database_specific = vulnerability.get("database_specific") or {}
    severity = database_specific.get("severity")
    if isinstance(severity, str):
        severity = severity.upper().replace("MEDIUM", "MODERATE")
        if severity in SEVERITY_ORDER:
            return severity
    for entry in vulnerability.get("severity") or []:
        if entry.get("type") == "CVSS_V3":
            try:
                score = float(entry.get("score", ""))
            except (TypeError, ValueError):
                continue
            if not 0 <= score <= 10:
                continue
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
    details = {}
    for start in range(0, len(queries), 1000):
        pending = list(zip(keys[start : start + 1000], queries[start : start + 1000]))
        seen_pages = set()
        while pending:
            response = read_json(OSV_BATCH_URL, {"queries": [query for _, query in pending]})
            batch = response.get("results")
            if not isinstance(batch, list) or len(batch) != len(pending):
                raise ValueError("OSV returned an incomplete batch")
            next_page = []
            for (key, query), item in zip(pending, batch):
                for finding in item.get("vulns", []):
                    identifier = finding["id"]
                    if identifier not in details:
                        detail = read_json("https://api.osv.dev/v1/vulns/" + quote(identifier, safe=""))
                        if detail.get("id") != identifier:
                            raise ValueError("OSV advisory identity mismatch")
                        details[identifier] = detail
                    if details[identifier] not in results[key]:
                        results[key].append(details[identifier])
                token = item.get("next_page_token")
                if token:
                    if (key, token) in seen_pages:
                        raise ValueError("OSV repeated a pagination token")
                    seen_pages.add((key, token))
                    next_page.append((key, {**query, "page_token": token}))
            pending = next_page
    return results


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("jar")
    parser.add_argument("--json", dest="json_path")
    parser.add_argument("--maven-repository", type=Path, default=Path.home() / ".m2/repository")
    args = parser.parse_args()

    libraries = collect_libraries(args.jar, args.maven_repository)
    if not libraries:
        raise ValueError("No bundled libraries found in the executable JAR")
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
    for name in report["unidentified"]:
        print(f"Unidentified library: {name}")
    for item in report["findings"]:
        print(f"- {item['package']}")
        for advisory in item["advisories"]:
            print(f"    {advisory['severity']:<8} {advisory['id']}  {advisory['summary'][:90]}")

    if args.json_path:
        with open(args.json_path, "w", encoding="utf-8") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=2)
        print(f"report written: {args.json_path}")

    if severity_counts["CRITICAL"] or severity_counts["HIGH"]:
        return 1
    return 2 if report["unidentified"] or severity_counts["UNKNOWN"] else 0


if __name__ == "__main__":
    sys.exit(main())
