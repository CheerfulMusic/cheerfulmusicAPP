#!/usr/bin/env python3
"""Verify an already-created network namespace; never creates interfaces or firewall rules."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import stat
import subprocess
import sys

TEST_IP = "203.0.113.1"
ALLOWED_HOSTS = {
    "api.kie.ai",
    "api.acemusic.ai",
    "media.summit.invalid",
}


def read_hosts(path: Path) -> dict[str, str]:
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or path.is_symlink():
        raise ValueError("hosts file must be a regular non-symlink file")
    if info.st_mode & 0o077:
        raise ValueError("hosts file must be mode 0600 or stricter")
    mappings: dict[str, str] = {}
    for line in path.read_text(encoding="ascii").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        fields = line.split()
        if len(fields) < 2 or fields[0] != TEST_IP:
            raise ValueError("hosts file contains a non-fixture address")
        for host in fields[1:]:
            if host not in ALLOWED_HOSTS or host in mappings:
                raise ValueError("hosts file contains an unapproved or duplicate hostname")
            mappings[host] = fields[0]
    if set(mappings) != ALLOWED_HOSTS:
        raise ValueError("hosts file must contain exactly the three provider/media fixture names")
    return mappings


def _ip_json(*args: str) -> object:
    result = subprocess.run(
        ["ip", "-j", *args], check=True, capture_output=True, text=True, timeout=5
    )
    return json.loads(result.stdout)


def verify(hosts_path: Path) -> dict[str, object]:
    if not sys.platform.startswith("linux"):
        raise RuntimeError("network isolation verification is supported only inside the Linux test namespace")
    namespace = os.stat("/proc/self/ns/net").st_ino
    links = _ip_json("link", "show")
    names = sorted(str(row.get("ifname", "")) for row in links)
    if names != ["lo"]:
        raise RuntimeError(f"network namespace has unexpected interfaces: {names}")
    addresses = _ip_json("address", "show", "dev", "lo")
    found = {
        info.get("local")
        for row in addresses
        for info in row.get("addr_info", [])
        if info.get("family") == "inet"
    }
    if TEST_IP not in found or "127.0.0.1" not in found:
        raise RuntimeError("loopback must own 127.0.0.1 and the isolated provider fixture address")
    routes = subprocess.run(
        ["ip", "route", "show", "default"], check=True, capture_output=True, text=True, timeout=5
    ).stdout.strip()
    if routes:
        raise RuntimeError("network namespace has a default route; external egress is not fenced")
    mappings = read_hosts(hosts_path)
    return {
        "format": "qf-summit-network-namespace-v1",
        "verified": True,
        "networkNamespaceInode": namespace,
        "interfaces": names,
        "defaultRoute": None,
        "fixtureAddress": TEST_IP,
        "hostsFile": str(hosts_path.resolve()),
        "hosts": mappings,
        "externalNetworkProbe": "NOT_RUN",
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hosts-file", type=Path, required=True)
    parser.add_argument("--verify", action="store_true", help="verify current namespace; makes no changes")
    args = parser.parse_args()
    if not args.verify:
        print(json.dumps({
            "mode": "plan-only",
            "wouldVerify": ["Linux netns inode", "only lo interface", "no default route",
                            "127.0.0.1 and 203.0.113.1 on lo", "exact private hosts map"],
            "wouldNotDo": ["create namespace", "change routes", "edit hosts", "probe internet"],
        }, indent=2))
        return 0
    try:
        print(json.dumps(verify(args.hosts_file), indent=2))
        return 0
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError, json.JSONDecodeError) as exc:
        print(json.dumps({"verified": False, "reason": type(exc).__name__}), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
