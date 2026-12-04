"""Assemble one C-owned synthetic test stack. CLI is always read-only.

Credentials enter through the in-process StackRun constructor only. No business
requests, database bootstrap, Redis lifecycle, or scoring are performed here.
"""
from __future__ import annotations

import argparse
import base64
import errno
import hashlib
import http.client
import importlib.util
from datetime import datetime, timedelta, timezone
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import socket
import ssl
import stat
import subprocess
import sys
import threading
import time
from urllib.parse import unquote, urlsplit
import zipfile

from owned_process import OwnedProcess

HERE = Path(__file__).resolve().parent
ASSEMBLY = HERE.parent / "assembly"
BUNDLE = HERE.parent
TRANSPORT = BUNDLE / "transport"
SOURCE_INVENTORY = BUNDLE / "SOURCE-PINS.json"
ROLES = {"API-A": "api-a.properties", "API-B": "api-b.properties", "Worker-B": "worker-b.properties"}
FIXTURE_ROLES = {"musicProxy", "musicTls", "textTls", "textProxy", "oss", "cdn", "negativeTls"}
OLD_RUN = "20261204T145800Z-3bc1204"
DEFAULT_HEAPS = {"API-A": 384, "API-B": 384, "Worker-B": 512}
APPLICATION = "com.qingfeng.music.server.MusicApplication"
MEDIA_CLASS = "isolated.summit.SummitLoopbackMediaFixture"
MEDIA_CLASS_FILE = MEDIA_CLASS.replace(".", "/") + ".class"
LOOPBACK = "127.0.0.1"
PROFILES = {"application-capacity-ceiling-v1": (1000, 3), "supplier-feasibility-90s-v1": (90000, 1)}
STOP_FILES = {"music-proxy": "windows-connect.stop", "supplier": "windows-provider.stop",
              "text": "text-fixture.stop", "media": "media-fixture.stop", "negative-tls": "negative-probe.stop"}
STORE_PASS = "synthetic-public-ca-only"
GIB = 1024 ** 3
MANIFEST_FIELDS = {"format", "runId", "profileId", "candidate", "compileReceipt", "databaseReceipt",
                   "initializationReceipt", "supplierContract", "rolePorts", "maximumSeconds", "workRoot",
                   "sourcePins", "javaBin", "fixturePorts", "redisPort"}
INPUT_FILES = ("common.properties", *ROLES.values(), "signed-loopback-oss.properties",
               "redis-enhanced-isolated.properties", "c-redis-health-agent-overrides.properties",
               "fixture_runtime.py", "windows_text_fixture.py", "windows_media_fixture.py")
CLASS_LOAD = re.compile(r"\[class,load\]\s+(\S+) source: (.+)$")


class StackFailure(RuntimeError):
    pass


def require(condition, code):
    if not condition:
        raise StackFailure(code)


def stamp():
    return datetime.now(timezone.utc).isoformat()


def file_sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def check_sha(value):
    require(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value), "INDEPENDENT_SHA_REQUIRED")
    return value


def plain(path, *, directory=False):
    path = Path(path)
    mac_root = Path("/Users/itit/Documents/CodexBuilds/CheerfulMusic")
    allowed = path.drive.casefold() == "d:" if sys.platform == "win32" else (
        sys.platform == "darwin" and path.is_relative_to(mac_root))
    require(path.is_absolute() and allowed and path.resolve(strict=True) == path,
            "CANONICAL_BUILD_ROOT_PATH_REQUIRED")
    meta = path.lstat()
    kind = stat.S_ISDIR if directory else stat.S_ISREG
    require(kind(meta.st_mode) and not (getattr(meta, "st_file_attributes", 0) & 0x400),
            "REPARSE_OR_NONREGULAR_INPUT")
    return path


def reference(ref):
    require(isinstance(ref, dict) and set(ref) == {"path", "sha256"}, "PINNED_REFERENCE_REQUIRED")
    return plain(ref["path"]), check_sha(ref["sha256"])


def pinned(ref):
    path, expected = reference(ref)
    require(file_sha(path) == expected, "INPUT_SHA_MISMATCH")
    return path


def unique_pairs(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "DUPLICATE_JSON_KEY")
    return result


def control_bytes(ref):
    path, digest = reference(ref)
    require(path.stat().st_size <= 2 * 1024 * 1024, "CONTROL_DOCUMENT_TOO_LARGE")
    return verified_bytes(path, digest)


def pinned_json(ref):
    value = json.loads(control_bytes(ref).decode("utf-8-sig"), object_pairs_hook=unique_pairs)
    require(isinstance(value, dict), "CONTROL_OBJECT_REQUIRED")
    return value


def write_json(path, value):
    with path.open("x", encoding="utf-8", newline="\n") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write("\n")


def verified_bytes(path, expected):
    raw = plain(path).read_bytes()
    require(hashlib.sha256(raw).hexdigest() == expected, "REVIEWED_FILE_CHANGED")
    return raw


def load_pinned_module(path, expected, name):
    raw = verified_bytes(path, expected)
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    exec(compile(raw, str(path), "exec"), module.__dict__)
    return module


def source_inventory(ref):
    require(pinned(ref) == SOURCE_INVENTORY, "REVIEWED_SOURCE_INVENTORY_REQUIRED")
    inventory = pinned_json(ref)
    require(inventory.get("format") == "qf-summit-source-pins-v1", "SOURCE_INVENTORY_FORMAT")
    pins = inventory["files"]
    for rel, expected in pins.items():
        path = BUNDLE / rel
        require(path.is_relative_to(BUNDLE) and ".." not in Path(rel).parts, "SOURCE_PATH_OUTSIDE_BUNDLE")
        verified_bytes(path, check_sha(expected))
    return pins


def stack_document(path, pin):
    document = pinned_json({"path": str(path), "sha256": pin})
    require(MANIFEST_FIELDS <= set(document) <= MANIFEST_FIELDS | {"heapsMiB"}, "STACK_MANIFEST_FIELDS")
    require(document["format"] == "qf-summit-stack-v2", "FRESH_STACK_MANIFEST_FORMAT_REQUIRED")
    run_id, profile = document["runId"], document["profileId"]
    require(isinstance(run_id, str) and re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_-]{7,63}", run_id)
            and run_id != OLD_RUN and profile == "application-capacity-ceiling-v1", "FRESH_CAPACITY_RUN_REQUIRED")
    candidate = document["candidate"]
    require(set(candidate) == {"commit", "jar"} and isinstance(candidate["commit"], str)
            and re.fullmatch(r"[0-9a-f]{40}", candidate["commit"]), "CANDIDATE_COMMIT_REQUIRED")
    return document


def media_classes(row, source_sha):
    require(row["sourceSha256"] == source_sha, "MEDIA_SOURCE_PIN_MISMATCH")
    directory = plain(row["directory"], directory=True)
    found = {}
    for path in directory.rglob("*"):
        info = path.lstat()
        require(not stat.S_ISLNK(info.st_mode) and not (getattr(info, "st_file_attributes", 0) & 0x400),
                "MEDIA_CLASS_REPARSE_ENTRY")
        if stat.S_ISDIR(info.st_mode):
            continue
        name = path.relative_to(directory).as_posix()
        require(stat.S_ISREG(info.st_mode) and re.fullmatch(
            r"isolated/summit/SummitLoopbackMediaFixture(?:\$[A-Za-z0-9_$]+)?\.class", name),
            "UNREVIEWED_LOADER_PATH_FILE")
        found[name] = file_sha(path)
    expected = {name.replace("\\", "/"): value for name, value in row["classes"].items()}
    require(len(expected) == len(row["classes"]) and found == expected and MEDIA_CLASS_FILE in found,
            "MEDIA_COMPILED_FILE_SET_MISMATCH")
    return directory, found


def high_port(value):
    return type(value) is int and 49152 <= value <= 65535


def validated_inputs(path, pin):
    document = stack_document(path, pin)
    run_id, profile = document["runId"], document["profileId"]
    work_root = plain(document["workRoot"], directory=True)
    require(not work_root.is_relative_to(BUNDLE.parents[2]), "OUTPUT_MUST_STAY_OUTSIDE_SOURCE_TREE")
    plain(document["javaBin"], directory=True)
    require(type(document["maximumSeconds"]) is int and 1800 <= document["maximumSeconds"] <= 3300,
            "STACK_RUNTIME_BOUND")
    ports = document["rolePorts"]
    fixtures = document["fixturePorts"]
    redis_port = document["redisPort"]
    all_ports = [*ports.values(), *fixtures.values(), redis_port]
    require(set(ports) == set(ROLES) and set(fixtures) == FIXTURE_ROLES
            and all(high_port(p) for p in (*ports.values(), *fixtures.values()))
            and type(redis_port) is int and 1024 <= redis_port <= 65535 and redis_port != 6379
            and len(set(all_ports)) == len(all_ports), "DISTINCT_OWNED_LOOPBACK_PORTS")
    heaps = document.get("heapsMiB", DEFAULT_HEAPS)
    require(set(heaps) == set(ROLES) and all(type(n) is int and 256 <= n <= 640 for n in heaps.values())
            and sum(heaps.values()) <= 1536, "STACK_HEAP_BUDGET")

    candidate = document["candidate"]
    source_pins = source_inventory(document["sourcePins"])
    pins = {name: source_pins["assembly/" + name] for name in (*INPUT_FILES, "SummitLoopbackMediaFixture.java")}
    jar = pinned(candidate["jar"])
    with zipfile.ZipFile(jar) as archive:
        entries = archive.namelist()
        marker = "BOOT-INF/classes/release-commit.txt"
        require(entries.count(marker) == 1 and archive.read(marker).decode("ascii").strip() == candidate["commit"]
                and "BOOT-INF/classes/" + APPLICATION.replace(".", "/") + ".class" in entries
                and "org/springframework/boot/loader/launch/PropertiesLauncher.class" in entries,
                "FINAL_JAR_IDENTITY_MISMATCH")
    compiled = pinned_json(document["compileReceipt"])
    require(compiled["format"] == "qf-final-runtime-compile-v1"
            and compiled["candidateCommit"] == candidate["commit"]
            and compiled["status"] == "COMPILE_PASS_RUNTIME_NOT_STARTED"
            and compiled["finalJarSha256"] == candidate["jar"]["sha256"]
            and plain(compiled["finalJar"]) == jar, "COMPILE_RECEIPT_MISMATCH")
    classes = media_classes(compiled["compiled"]["media-fixture"], pins["SummitLoopbackMediaFixture.java"])
    redis_compiled = compiled["compiled"].get("redis-storage")
    require(isinstance(redis_compiled, dict)
            and redis_compiled.get("sourceSha256") == source_pins[
                "redis/enhanced13/com/qingfeng/music/server/security/ActualRedisLoginProbe.java"],
            "B_ENHANCED_REDIS13_COMPILE_PIN_REQUIRED")
    redis_dir = plain(redis_compiled["directory"], directory=True)
    redis_class = "com/qingfeng/music/server/security/ActualRedisLoginProbe.class"
    require(file_sha(redis_dir / redis_class) == redis_compiled["classes"].get(redis_class),
            "B_ENHANCED_REDIS13_CLASS_PIN_MISMATCH")
    unpacked = plain(compiled["unpacked"], directory=True)
    require(unpacked.is_relative_to(work_root), "UNPACKED_ARTIFACT_OUTSIDE_WORK_ROOT")

    database = pinned_json(document["databaseReceipt"])
    seed = pinned_json(document["initializationReceipt"])
    for receipt, format_id in ((database, "qf-summit-stack-database-v1"),
                               (seed, "qf-summit-load-initialization-v1")):
        require(receipt.get("format") == format_id and receipt.get("runId") == run_id
                and receipt.get("profileId") == profile and receipt.get("candidateCommit") == candidate["commit"]
                and receipt.get("syntheticOnly") is True and receipt.get("nonProduction") is True,
                "C_OWNED_RECEIPT_MISMATCH")
    descriptor_ref = database.get("bootstrap", {}).get("descriptor")
    created_ref = database.get("bootstrap", {}).get("created")
    activated_ref = database.get("bootstrap", {}).get("activated")
    grants_ref = database.get("bootstrap", {}).get("grants")
    visibility_ref = database.get("bootstrap", {}).get("visibility")
    refs = (descriptor_ref, created_ref, activated_ref, grants_ref, visibility_ref)
    require(all(isinstance(ref, dict) and set(ref) == {"path", "sha256"} for ref in refs),
            "V78_BOOTSTRAP_SOURCE_PINS_REQUIRED")
    descriptor = pinned_json(descriptor_ref)
    created = pinned_json(created_ref)
    activated = pinned_json(activated_ref)
    grants = pinned_json(grants_ref)
    visibility = pinned_json(visibility_ref)
    require(descriptor.get("format") == "qf-c-v78-run-descriptor-v2"
            and descriptor.get("candidateCommit") == candidate["commit"] and descriptor.get("runId") == run_id
            and descriptor.get("profileId") == profile and descriptor.get("databaseTlsVerified") is False,
            "V78_DESCRIPTOR_IDENTITY_MISMATCH")
    mysql = descriptor.get("mysql", {})
    schema = descriptor.get("schemas", {}).get("execution")
    datadir = plain(mysql["dataDir"], directory=True)
    mysql_port = mysql["port"]
    uuid = mysql.get("uuid", "")
    accounts = database.get("roles", {})
    require(mysql.get("host") == LOOPBACK and mysql.get("bindAddress") == LOOPBACK
            and high_port(mysql_port) and mysql_port not in all_ports
            and isinstance(uuid, str) and re.fullmatch(r"[0-9a-fA-F-]{36}", uuid)
            and uuid.casefold() != "2f01d40f-eff3-11f1-8e99-84a938421519"
            and mysql.get("version") == "8.0.46" and datadir.is_relative_to(work_root)
            and isinstance(schema, str) and re.fullmatch(r"qf_summit_[a-z0-9_]{6,42}_execution", schema)
            and schema != "qf_summit_20261204_3bc1204_execution", "V78_MYSQL_DESCRIPTOR_MISMATCH")
    require(set(accounts) == set(ROLES) and len(set(accounts.values())) == 3
            and all(isinstance(v, str) and re.fullmatch(r"c_cap_[a-z0-9_]{3,26}", v)
                    for v in accounts.values()), "THREE_SAME_SCHEMA_ACTORS_REQUIRED")
    require(database.get("host") == LOOPBACK and database.get("port") == mysql_port
            and database.get("schema") == schema and database.get("mysqlUuid") == uuid
            and plain(database["dataDirectory"], directory=True) == datadir
            and database.get("mysqlVersion") == "8.0.46" and database.get("flywayVersion") == 78
            and database.get("baseTables") == 127 and database.get("triggers") == 17
            and database.get("writerStatus") == "ACTIVE" and database.get("strictCreditsReady") is True
            and database.get("databaseTlsVerified") is False and database.get("roles") == accounts,
            "C_LOOPBACK_V78_WRITER_REQUIRED")
    require(created.get("format") == "qf-c-v78-schema-created-v1"
            and created.get("runId") == run_id and created.get("candidateCommit") == candidate["commit"]
            and created.get("mysqlUuid") == mysql["uuid"] and created.get("mysqlPort") == mysql_port
            and created.get("schema") == schema and created.get("tablesCreated") == 0
            and created.get("migrationsRun") == 0 and created.get("writerActivated") is False,
            "V78_SCHEMA_CREATED_RECEIPT_MISMATCH")
    require(activated.get("format") == "qf-c-v78-schema-activated-v1"
            and activated.get("runId") == run_id and activated.get("candidateCommit") == candidate["commit"]
            and activated.get("mysqlUuid") == mysql["uuid"] and activated.get("mysqlPort") == mysql_port
            and activated.get("schema") == schema and activated.get("writerActivated") is True
            and activated.get("flywayVersion") == 78
            and activated.get("baseTableCountAfterOptionalRuntimeSupport") == 127
            and activated.get("baseTableSetAfterOptionalRuntimeSupportSha256") == descriptor["pins"]["postOptionalTableSetSha256"]
            and activated.get("flywayValidation") == "PASS"
            and activated.get("businessTablesEmptyBeforeAndAfter") is True
            and activated.get("schemaCreatedReceiptSha256") == created_ref["sha256"],
            "V78_SCHEMA_ACTIVATION_RECEIPT_MISMATCH")
    require(set(grants) == {"execution-api", "execution-api-b", "execution-worker"}
            and all(isinstance(value, list) and value and all(isinstance(item, str) for item in value)
                    for value in grants.values())
            and visibility.get("format") == "qf-c-v78-actor-table-visibility-v1"
            and visibility.get("runId") == run_id and visibility.get("candidateCommit") == candidate["commit"]
            and visibility.get("mysqlUuid") == mysql["uuid"] and visibility.get("mysqlPort") == mysql_port
            and visibility.get("executionSchema") == schema and visibility.get("rootBaseTableCount") == 127
            and visibility.get("rootTableSetSha256") == descriptor["pins"]["postOptionalTableSetSha256"]
            and visibility.get("rootInventoryMatchesDescriptor") is True and visibility.get("readOnly") is True
            and visibility.get("noRowsQueried") is True and visibility.get("noDdlOrGrantMutation") is True,
            "V78_ACTOR_METADATA_RECEIPT_MISMATCH")
    require(database.get("roles") == accounts and set(accounts) == set(ROLES)
            and len(set(accounts.values())) == 3, "THREE_SAME_SCHEMA_ACTORS_REQUIRED")
    require(all(seed.get(key) == database.get(key) for key in ("schema", "mysqlUuid"))
            and seed.get("jarSha256") == candidate["jar"]["sha256"]
            and seed.get("sessionCount") == seed.get("distinctSessionCreators") == 5000
            and seed.get("formalCount") == 3300 and seed.get("preheatCount") == 200
            and seed.get("scenario") == "application-ceiling"
            and seed.get("initializationMethod") == "CONTROLLED_SYNTHETIC_SEED"
            and seed.get("sessionOwnerBindingsVerified") is True and seed.get("fundingVerified") is True
            and seed.get("httpOrVendorOrVerifiedLoginCalls") == 0, "C_SEED_RECEIPT_INVALID")
    check_sha(seed["populationSha256"])

    supplier_raw = control_bytes(document["supplierContract"])
    supplier = json.loads(supplier_raw.decode("utf-8-sig"), object_pairs_hook=unique_pairs)
    rows = [row for row in supplier["providerSimulationProfiles"] if row["profileId"] == profile]
    completion, windows = PROFILES[profile]
    delays = {"createDelayMs": 250, "queryRoundTripDelayMs": 50,
              "completionAfterSubmitMs": completion, "audioFetchDelayMs": 120}
    require(len(rows) == 1 and all(rows[0].get(k) == v for k, v in delays.items())
            and rows[0].get("zeroDelayAllowed") is False and rows[0].get("pollSeconds") == 15
            and rows[0].get("windows") == windows and rows[0].get("windowSeconds") == 300,
            "SUPPLIER_PROFILE_CONTRACT_MISMATCH")
    return document, jar, classes, database, seed, supplier_raw, pins, delays, heaps

def exact_source(location, expected, *, jar=False):
    if jar:
        source = re.fullmatch(r"jar:(?:nested:|file:)(.+?)(?:/!|!/)/?BOOT-INF/classes(?:/!)?/?(?:!/)?", location)
        if source is None:
            return False
        return Path(unquote(source.group(1)).lstrip("/")) == expected
    parsed = urlsplit(location)
    return (parsed.scheme == "file" and not (parsed.netloc or parsed.query or parsed.fragment)
            and Path(unquote(parsed.path.lstrip("/"))) == expected)


class JavaSources:
    def __init__(self, jar, media):
        self.expected = {APPLICATION: jar, MEDIA_CLASS: media}
        self.sources = {}
        self.bad_source = False

    def observe(self, line):
        event = CLASS_LOAD.search(line)
        if event and event.group(1) in self.expected:
            name, source = event.groups()
            if exact_source(source, self.expected[name], jar=name == APPLICATION):
                self.sources[name] = "finalJar" if name == APPLICATION else "compiledMediaDirectory"
            else:
                self.bad_source = True
        return not self.bad_source and len(self.sources) == len(self.expected)


def port_state(port, timeout=3):
    try:
        with socket.socket() as channel:
            channel.settimeout(timeout)
            result = channel.connect_ex((LOOPBACK, port))
    except OSError:
        return "UNKNOWN"
    if result == 0:
        return "LISTENING"
    if result in {errno.ECONNREFUSED, 10061}:
        return "CLOSED"
    return "UNKNOWN"


def wait_port_closed(port, seconds=10):
    started = time.monotonic()
    deadline = started + seconds
    states = []
    while True:
        remaining = max(0.05, deadline - time.monotonic())
        state = port_state(port, timeout=min(3.0, remaining))
        states.append(state)
        if state == "CLOSED" or time.monotonic() >= deadline:
            return {"state": state, "elapsedMs": round((time.monotonic() - started) * 1000),
                    "observations": states}
        time.sleep(0.1)


def resource_levels(run, helper):
    free = shutil.disk_usage(run).free
    memory = helper.memory()
    require(memory >= 2 * GIB, "HOST_AVAILABLE_MEMORY_FLOOR")
    require(free >= GIB, "RUN_DISK_SPACE_FLOOR")
    return memory, free


def clean_env(run, java):
    system = os.environ.get("SystemRoot")
    require(system and Path(system).is_absolute(), "SYSTEMROOT_REQUIRED")
    windows = Path(system)
    home, temp = run / "home", run / "tmp"
    return {"SYSTEMROOT": str(windows), "WINDIR": str(windows),
            "COMSPEC": str(windows / "System32/cmd.exe"),
            "PATH": os.pathsep.join((str(java.parent), str(windows / "System32"), str(windows))),
            "HOME": str(home), "USERPROFILE": str(home), "APPDATA": str(home), "LOCALAPPDATA": str(home),
            "TEMP": str(temp), "TMP": str(temp), "PYTHONDONTWRITEBYTECODE": "1", "PYTHONUTF8": "1"}


def verify_private_root(path, env):
    code = r"""
$ErrorActionPreference = 'Stop'
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$acl = Get-Acl -LiteralPath $env:QF_STACK_ACL_CHECK
$t = [Security.Principal.SecurityIdentifier]
$rules = @($acl.GetAccessRules($true, $true, $t))
if (-not $acl.AreAccessRulesProtected -or $acl.GetOwner($t).Value -ne $sid -or $rules.Count -ne 2) { exit 2 }
$expected = @($sid, 'S-1-5-18')
foreach ($rule in $rules) {
    if ($rule.IdentityReference.Value -notin $expected -or $rule.IsInherited -or
        $rule.AccessControlType -ne 'Allow' -or -not ($rule.FileSystemRights.HasFlag([Security.AccessControl.FileSystemRights]::FullControl)) -or
        -not $rule.InheritanceFlags.HasFlag([Security.AccessControl.InheritanceFlags]::ContainerInherit) -or
        -not $rule.InheritanceFlags.HasFlag([Security.AccessControl.InheritanceFlags]::ObjectInherit) -or
        $rule.PropagationFlags -ne 'None') { exit 2 }
}
if (@($rules.IdentityReference.Value | Select-Object -Unique).Count -ne 2) { exit 2 }
"""
    shell = Path(env["SYSTEMROOT"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    result = subprocess.run([str(shell), "-NoProfile", "-NonInteractive", "-EncodedCommand",
                            base64.b64encode(code.encode("utf-16-le")).decode("ascii")],
                            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                            env={**env, "QF_STACK_ACL_CHECK": str(path)}, timeout=15,
                            creationflags=subprocess.CREATE_NO_WINDOW)
    require(result.returncode == 0, "RUN_PRIVATE_NATIVE_DACL_NOT_PROVEN")


def fixture_certificates(run, supplier_hosts):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import pkcs12
    from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

    now = datetime.now(timezone.utc)
    ca_key = ec.generate_private_key(ec.SECP256R1())
    ca_name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Summit synthetic stack CA")])

    def builder(name, key):
        return (x509.CertificateBuilder().subject_name(name).issuer_name(ca_name).public_key(key.public_key())
                .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(minutes=5))
                .not_valid_after(now + timedelta(hours=2)))

    ca = (builder(ca_name, ca_key).add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
          .add_extension(x509.KeyUsage(True, False, False, False, False, True, True, False, False), critical=True)
          .sign(ca_key, hashes.SHA256()))
    (run / "stack-ca.pem").write_bytes(ca.public_bytes(serialization.Encoding.PEM))
    (run / "stack-trust.p12").write_bytes(pkcs12.serialize_java_truststore(
        [pkcs12.PKCS12Certificate(ca, b"summit")], serialization.BestAvailableEncryption(STORE_PASS.encode("ascii"))
    ))
    ip = x509.IPAddress(ipaddress.ip_address(LOOPBACK))
    media_pins = {}
    for label, names in (("supplier", [x509.DNSName(host) for host in supplier_hosts]),
                         ("text", [x509.DNSName("api.openai.com")]), ("media", [ip]), ("negative", [ip])):
        key = ec.generate_private_key(ec.SECP256R1())
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, str(names[0].value))])
        leaf = (builder(name, key).add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
                .add_extension(x509.SubjectAlternativeName(names), critical=False)
                .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
                .sign(ca_key, hashes.SHA256()))
        (run / f"{label}-leaf.pem").write_bytes(leaf.public_bytes(serialization.Encoding.PEM))
        (run / f"{label}-leaf-key.pem").write_bytes(key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        if label in {"media", "negative"}:
            spki = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
            media_pins[label] = base64.b64encode(hashlib.sha256(spki).digest()).decode("ascii")
    require(media_pins["media"] != media_pins["negative"], "NEGATIVE_LEAF_KEY_MUST_DIFFER")
    return media_pins["media"]


def http_status(port, path, *, tls=None):
    connection = (http.client.HTTPSConnection(LOOPBACK, port, timeout=1.25, context=tls) if tls
                  else http.client.HTTPConnection(LOOPBACK, port, timeout=1.25))
    try:
        connection.request("GET", path, headers={"Connection": "close"})
        response = connection.getresponse()
        return response.status, response.read(4097)
    finally:
        connection.close()


def observed_mode(mode):
    def observe(line):
        if not line.startswith("{"):
            return False
        try:
            event = json.loads(line)
        except ValueError:
            return False
        return isinstance(event, dict) and (event.get("mode") == mode or event.get("event") == mode)
    return observe


class StackRun:
    """Owner-call API. Enter once; pass only synthetic, private in-memory credentials."""

    def __init__(self, manifest, sha256, *, confirmation, db_passwords, db_check,
                 redis_connection, redis_check, redis_deadline, shared_state_key):
        require(confirmation == "C_CONTROLLED_SYNTHETIC_STACK", "C_EXECUTION_CONFIRMATION_REQUIRED")
        require(sys.platform == "win32", "WINDOWS_EXECUTION_REQUIRED")
        (self.manifest, self.jar, self.classes, self.database, self.seed, self.supplier,
         self.pins, self.delays, self.heaps) = validated_inputs(manifest, sha256)
        self.hash = check_sha(sha256)
        self.work_root = plain(self.manifest["workRoot"], directory=True)
        self.run = self.work_root / "runs" / self.manifest["runId"]
        self.sources_dir = self.run / "reviewed"
        self.source_pins = source_inventory(self.manifest["sourcePins"])
        self.owner = load_pinned_module(TRANSPORT / "transport_acceptance.py",
                                        self.source_pins["transport/transport_acceptance.py"],
                                        "_reviewed_stack_transport")
        self.owner.JAVA = plain(self.manifest["javaBin"], directory=True)
        self.fixture_ports = self.manifest["fixturePorts"]
        self.media_origin = f"https://127.0.0.1:{self.fixture_ports['cdn']}"
        self.negative_origin = f"https://127.0.0.1:{self.fixture_ports['negativeTls']}"
        self.redis = dict(redis_connection)
        self.redis_check = redis_check
        self.redis_deadline = redis_deadline
        self.db_check = db_check
        self.passwords = dict(db_passwords)
        self.shared_state_key = shared_state_key
        self.require_credentials()
        self.active = {}
        self.history = []
        self.guard = threading.RLock()
        self.closed = threading.Event()
        self.failure = None
        self.monitor = None
        self.evidence_open = False
        self.ready_receipt = None
        self.health = {}
        self.resource_min = {}
        self.faults = []
        self.port_close_observations = []

    def require_credentials(self):
        require(set(self.passwords) == set(ROLES)
                and all(isinstance(value, str) and re.fullmatch(r"[\x21-\x7e]{16,192}", value)
                        for value in self.passwords.values()), "PRIVATE_SYNTHETIC_DB_PASSWORDS_REQUIRED")
        require(set(self.redis) == {"host", "port", "username", "password", "caFile", "serverName"}
                and self.redis["host"] == LOOPBACK and type(self.redis["port"]) is int
                and self.redis["port"] == self.manifest["redisPort"]
                and self.redis["serverName"] == "localhost"
                and re.fullmatch(r"qftest_[A-Za-z0-9_-]{4,80}", self.redis["username"])
                and re.fullmatch(r"[0-9a-f]{48}", self.redis["password"]), "OWNED_REDIS_CONNECTION_REQUIRED")
        require(len(base64.b64decode(self.shared_state_key, validate=True)) == 32
                and callable(self.db_check) and callable(self.redis_check)
                and type(self.redis_deadline) in (int, float)
                and 0 < self.redis_deadline - time.monotonic() <= 3600,
                "PRIVATE_STATE_AND_OWNER_CHECKS_REQUIRED")

    def check_redis(self):
        try:
            self.redis_check()
        except Exception:
            raise StackFailure("OWNED_REDIS_WINDOW_LOST") from None
        require(time.monotonic() + 30 < self.redis_deadline, "OWNED_REDIS_STOP_MARGIN")

    def db_identity(self):
        expected = {key: self.database[key] for key in ("host", "port", "schema", "mysqlUuid", "dataDirectory")}
        try:
            observed = self.db_check()
        except Exception:
            raise StackFailure("C_DATABASE_OWNER_CHECK_FAILED") from None
        require(isinstance(observed, dict) and set(observed) == set(expected)
                and all(observed[key] == value for key, value in expected.items()), "LIVE_C_DATABASE_IDENTITY_MISMATCH")

    def check(self):
        require(not self.closed.is_set(), self.failure or "STACK_CLOSED")
        require(not self.failure, self.failure)
        require(time.monotonic() < self.deadline, "STACK_DEADLINE_EXPIRED")
        self.check_redis()
        with self.guard:
            for child in self.active.values():
                require(child.process.poll() is None and not child.read_failure, "OWNED_PROCESS_EXITED")

    def watch(self):
        try:
            while not self.closed.wait(1):
                self.check()
                memory, disk = resource_levels(self.run, self.owner)
                self.resource_min["availableMemoryBytes"] = min(self.resource_min["availableMemoryBytes"], memory)
                self.resource_min["diskFreeBytes"] = min(self.resource_min["diskFreeBytes"], disk)
        except Exception as error:
            with self.guard:
                if self.closed.is_set():
                    return
                self.failure = str(error) if isinstance(error, StackFailure) else "STACK_WATCHDOG_ERROR"
                for child in reversed(self.history):
                    try:
                        child.force_close()
                    except Exception:
                        self.failure = "STACK_WATCHDOG_CLEANUP_FAILED"

    def stage_sources(self):
        self.sources_dir.mkdir()
        transport = self.sources_dir / "transport"
        transport.mkdir()
        for name in INPUT_FILES:
            (self.sources_dir / name).write_bytes(verified_bytes(ASSEMBLY / name, self.pins[name]))
        for name in ("provider_stub.py", "windows_provider_stub.py", "windows_connect_proxy.py",
                     "WindowsTransportSmoke.java", "network_fence.py", "preflight.py"):
            (transport / name).write_bytes(verified_bytes(TRANSPORT / name, self.source_pins["transport/" + name]))
        (transport / "contract.json").write_bytes(self.supplier)
        (self.sources_dir / "owned_process.py").write_bytes(verified_bytes(HERE / "owned_process.py", self.source_pins["runtime/owned_process.py"]))
        return transport

    def claim_test_data(self):
        registry = self.work_root / "input-claims"
        if not registry.exists():
            try:
                registry.mkdir()
            except FileExistsError:
                pass
            else:
                self.owner.protect_directory(registry, self.env)
        plain(registry, directory=True)
        verify_private_root(registry, self.env)
        values = {"mysql_uuid": self.database["mysqlUuid"], "directory": self.database["dataDirectory"].casefold(),
                  "schema": self.database["schema"], "population": self.seed["populationSha256"]}
        claims = [registry / (label + "-" + hashlib.sha256(value.encode()).hexdigest() + ".json")
                  for label, value in values.items()]
        binding = {"runId": self.manifest["runId"], "profileId": self.manifest["profileId"]}
        for claim in claims:
            try:
                write_json(claim, binding)
            except FileExistsError:
                raise StackFailure("C_SYNTHETIC_INPUT_ALREADY_CLAIMED") from None

    def begin(self):
        require(not self.closed.is_set(), "STACK_CONTEXT_NOT_REUSABLE")
        self.deadline = time.monotonic() + self.manifest["maximumSeconds"]
        require(self.deadline + 60 < self.redis_deadline, "INSUFFICIENT_RUNTIME_WITHIN_OWNED_REDIS_WINDOW")
        self.check_redis()
        self.redis_transport = "DIRECT_TLS"
        self.db_identity()
        self.ports = tuple(self.fixture_ports.values()) + tuple(self.manifest["rolePorts"].values())
        require(all(port_state(port) == "CLOSED" for port in self.ports), "TEST_PORT_NOT_PROVEN_FREE")
        memory, disk = resource_levels(self.work_root, self.owner)
        self.resource_min = {"availableMemoryBytes": memory, "diskFreeBytes": disk}
        self.run.parent.mkdir(exist_ok=True)
        plain(self.run.parent, directory=True)
        self.run.mkdir()
        plain(self.run, directory=True)
        self.java = plain(self.owner.JAVA / "java.exe")
        self.env = clean_env(self.run, self.java)
        acl_env = {name: self.env[name] for name in ("SYSTEMROOT", "WINDIR", "COMSPEC", "PATH")}
        self.owner.protect_directory(self.run, acl_env)
        verify_private_root(self.run, acl_env)
        for name in ("home", "tmp"):
            (self.run / name).mkdir()
        self.evidence_open = True
        self.transport = self.stage_sources()
        self.monitor = threading.Thread(name="isolated-stack-watch", target=self.watch, daemon=True)
        self.monitor.start()
        self.spki = fixture_certificates(self.run, self.owner.HOSTS)
        (self.run / "redis-ca.pem").write_bytes(plain(self.redis["caFile"]).read_bytes())
        hosts = (LOOPBACK + " localhost\n" + "".join("203.0.113.1 " + host + "\n" for host in
                  (*self.owner.HOSTS, "api.openai.com")))
        (self.run / "hosts.txt").write_text(hosts, encoding="ascii", newline="\n")
        self.shared = self.fixture_env()
        self.claim_test_data()
        self.start_fixtures()
        for role in ("Worker-B", "API-A", "API-B"):
            self.launch_role(role)
        self.check_artifact()
        self.check()
        self.ready_receipt = self.run / "STACK-READY.json"
        self.write_ready()

    def fixture_env(self):
        output = {"QF_TEST_OSS_LOOPBACK_ENDPOINT": f"http://127.0.0.1:{self.fixture_ports['oss']}",
                  "QF_TEST_OSS_BUCKET": "qf-summit-fixture-" + secrets.token_hex(6),
                  "QF_TEST_CDN_HTTPS_ORIGIN": self.media_origin, "QF_TEST_FIXTURE_RUN_DIR": str(self.run),
                  "QF_TEST_TEXT_MODEL": "summit-synthetic-responses",
                  "QF_TEST_TEXT_CONNECT_PORT": str(self.fixture_ports["textProxy"]), "QF_TEST_TEXT_ACCOUNT": "summit-synthetic-text",
                  "QF_TEST_TEXT_RPM": "1200", "QF_TEST_TEXT_TPM": "8000000",
                  "QF_TEST_TEXT_DAILY_TOKENS": "300000000", "QF_TEST_TEXT_DAILY_REQUESTS": "30000",
                  "QF_TEST_CLOUD_ISSUER": "https://auth.cheerfulmusic.com/oidc",
                  "QF_TEST_DB_PORT": str(self.database["port"]), "QF_TEST_DB_SCHEMA": self.database["schema"]}
        output.update(QF_TEST_TEXT_TLS_PORT=str(self.fixture_ports["textTls"]),
                      QF_TEST_OSS_PORT=str(self.fixture_ports["oss"]), QF_TEST_CDN_PORT=str(self.fixture_ports["cdn"]))
        for name in ("KIE_PRIMARY_TOKEN", "KIE_MUSIC_B_TOKEN", "KIE_MUSIC_C_TOKEN", "ACE_TOKEN", "TEXT_TOKEN",
                     "OSS_ACCESS_ID", "OSS_ACCESS_SECRET", "CDN_SIGNING_KEY"):
            output[f"QF_TEST_{name}"] = "SYNTHETIC_ONLY_" + secrets.token_hex(24)
        for role, port in self.manifest["rolePorts"].items():
            output[f"QF_TEST_{role.upper().replace('-', '_')}_HTTP_PORT"] = str(port)
        shared_media = self.run / "shared-media"
        shared_media.mkdir()
        output["QF_TEST_SHARED_MEDIA_DIR"] = str(shared_media)
        return output

    def launch(self, label, command, env, observe, *, java=False, cwd=None):
        with self.guard:
            self.check()
            resource_levels(self.run, self.owner)
            require(label not in self.active, "PROCESS_ALREADY_ACTIVE")
            child = OwnedProcess(label, observe)
            self.history.append(child)
            child.start(self.sources_dir / "owned_process.py", command, cwd or self.run, {**self.env, **env}, java=java)
            self.active[label] = child
        return child

    def ready(self, child, seconds):
        stop_at = min(self.deadline, time.monotonic() + seconds)
        while not (child.ready.is_set() and child.pid is not None):
            self.check()
            require(time.monotonic() < stop_at, "OWNED_PROCESS_READY_TIMEOUT")
            time.sleep(.1)
        self.check()

    def start_fixtures(self):
        seconds = str(max(1, int(self.deadline - time.monotonic())))
        runargs = ["--serve", "--execute", "--run-dir", str(self.run)]

        def certargs(label):
            return ["--tls-ca", "stack-ca.pem", "--tls-cert", f"{label}-leaf.pem",
                    "--tls-key", f"{label}-leaf-key.pem"]

        python = [sys.executable, "-s", "-B", "-u"]
        script = self.transport / "windows_provider_stub.py"
        tokens = {f"QF_TEST_{key}": self.shared[f"QF_TEST_{key}"]
                  for key in ("KIE_PRIMARY_TOKEN", "KIE_MUSIC_B_TOKEN", "KIE_MUSIC_C_TOKEN", "ACE_TOKEN")}
        self.ready(self.launch("supplier", [*python, str(script), *runargs, "--port", str(self.fixture_ports["musicTls"]), *certargs("supplier"),
                   "--events-out", "provider-events.jsonl", "--profile-id", self.manifest["profileId"],
                   "--run-seconds", seconds], tokens, observed_mode("SERVING_SYNTHETIC_FIXTURE")), 25)
        proxy = {"format": "qf-summit-windows-connect-v1", "runId": self.run.name, "syntheticOnly": True,
                 "listenPort": self.fixture_ports["musicProxy"],
                 "stubPorts": {host + ":443": self.fixture_ports["musicTls"] for host in self.owner.HOSTS},
                 "maxConnections": 64, "idleSeconds": 45, "runSeconds": int(seconds)}
        write_json(self.run / "proxy.json", proxy)
        self.ready(self.launch("music-proxy", [*python, str(self.transport / "windows_connect_proxy.py"), *runargs,
                   "--config", str(self.run / "proxy.json")], {}, observed_mode("ready")), 20)
        fixture_args = [*runargs, "--transport-dir", str(self.transport), "--run-seconds", seconds]
        for label, keys in (("text", ("TEXT_TOKEN", "TEXT_MODEL", "TEXT_TLS_PORT", "TEXT_CONNECT_PORT")),
                            ("media", ("OSS_LOOPBACK_ENDPOINT", "OSS_ACCESS_ID", "OSS_ACCESS_SECRET", "OSS_BUCKET",
                                       "CDN_HTTPS_ORIGIN", "CDN_SIGNING_KEY", "API_A_HTTP_PORT", "API_B_HTTP_PORT", "OSS_PORT", "CDN_PORT"))):
            env = {f"QF_TEST_{key}": self.shared[f"QF_TEST_{key}"] for key in keys}
            self.ready(self.launch(label, [*python, str(self.sources_dir / f"windows_{label}_fixture.py"),
                       *fixture_args, *certargs(label)], env, observed_mode("SERVING")), 25)

        (self.run / "negative-probe.enable").touch(exist_ok=False)
        self.ready(self.launch("negative-tls", [*python, str(self.sources_dir / "owned_process.py"), "--internal-negative-probe",
                   str(self.run), seconds, str(self.fixture_ports["negativeTls"])], {}, lambda line: line == "STACK_NEGATIVE_TLS_READY"), 15)
        context = ssl.create_default_context(cafile=str(self.run / "stack-ca.pem"))
        require(http_status(self.fixture_ports["negativeTls"], "/__driver_tls_probe", tls=context) == (200, b""),
                "BROWSER_NEGATIVE_CONTROL_NOT_REACHABLE_WITH_CA")
        require(all(port_state(port) == "LISTENING" for port in self.fixture_ports.values()), "FIXTURE_LISTENER_NOT_READY")

    def launch_role(self, role, *, redis_password_override=None, expected_health="UP"):
        role_dir = self.run / role
        if not role_dir.exists():
            role_dir.mkdir()
            (role_dir / "staging").mkdir()
        name = role.upper().replace("-", "_")
        env = {**self.shared, f"QF_TEST_{name}_DB_USER": self.database["roles"][role],
               f"QF_TEST_{name}_DB_PASSWORD": self.passwords[role],
               f"QF_TEST_{name}_STAGING_DIR": str(role_dir / "staging")}
        if role.startswith("API"):
            api_redis_password = redis_password_override if redis_password_override is not None else self.redis["password"]
            env.update(QF_TEST_SHARED_STATE_KEY=self.shared_state_key, QF_TEST_REDIS_PORT=str(self.redis["port"]),
                       QF_TEST_REDIS_USER=self.redis["username"], QF_TEST_REDIS_PASSWORD=api_redis_password,
                       QF_TEST_REDIS_CA_FILE_URI=(self.run / "redis-ca.pem").as_uri(),
                       QF_SYNTHETIC_LOGIN_STATE_KEY=self.shared_state_key,
                       QF_REDIS_USERNAME=self.redis["username"], QF_REDIS_PASSWORD=api_redis_password,
                       QF_REDIS_CA=str(self.run / "redis-ca.pem"))
        config_files = ["common.properties", ROLES[role], "signed-loopback-oss.properties"]
        if role.startswith("API"):
            config_files.extend(("redis-enhanced-isolated.properties", "c-redis-health-agent-overrides.properties"))
        configs = ["classpath:/application.yml", *((self.sources_dir / file).as_uri() for file in config_files)]
        sources = JavaSources(self.jar, self.classes[0])
        command = [str(self.java), f"-Xmx{self.heaps[role]}m", "-XX:ActiveProcessorCount=2",
                   "-Duser.home=" + str(self.run / "home"), "-Djava.io.tmpdir=" + str(self.run / "tmp"),
                   "-Djdk.net.hosts.file=" + str(self.run / "hosts.txt"),
                   "-Djavax.net.ssl.trustStore=" + str(self.run / "stack-trust.p12"),
                   "-Djavax.net.ssl.trustStoreType=PKCS12", "-Djavax.net.ssl.trustStorePassword=" + STORE_PASS,
                   "-Dhttp.proxyHost=127.0.0.1", "-Dhttps.proxyHost=127.0.0.1",
                   f"-Dhttp.proxyPort={self.fixture_ports['musicProxy']}", f"-Dhttps.proxyPort={self.fixture_ports['musicProxy']}", "-Dhttp.nonProxyHosts=127.0.0.1|localhost",
                   "-Djava.net.useSystemProxies=false", "-Djdk.internal.httpclient.disableHostnameVerification=false",
                   "-Djsse.enableSNIExtension=true", "-Djdk.httpclient.enableAllMethodRetry=false",
                   "-Dloader.path=" + str(self.classes[0]), "-Dloader.main=" + APPLICATION,
                   "-Xlog:class+load=info", "-cp", str(self.jar), "org.springframework.boot.loader.launch.PropertiesLauncher",
                   "--spring.config.location=" + ",".join(configs), "--spring.output.ansi.enabled=never",
                   "--logging.file.name=", "--logging.file.path=", "--server.tomcat.accesslog.enabled=false",
                   "--server.shutdown=graceful", "--spring.lifecycle.timeout-per-shutdown-phase=8s"]
        port = self.manifest["rolePorts"][role]
        require(port_state(port) == "CLOSED", "ROLE_PORT_NOT_FREE")
        child = self.launch(role, command, env, sources.observe, java=True, cwd=role_dir)
        self.ready(child, 100)
        deadline = min(self.deadline, time.monotonic() + 90)
        paths = ["/actuator/health/traffic"]
        if role.startswith("API"):
            paths.append("/actuator/health/loginState")
        while True:
            self.check()
            require(not sources.bad_source, "AMBIGUOUS_APPLICATION_CLASS_SOURCE")
            healthy = {}
            for path in paths:
                try:
                    status, body = http_status(port, path)
                    observed = json.loads(body) if len(body) <= 4096 else {}
                    if expected_health == "UP":
                        healthy[path] = status == 200 and observed.get("status") == "UP"
                    elif expected_health == "DOWN":
                        healthy[path] = status == 503 and observed.get("status") == "DOWN"
                    else:
                        raise StackFailure("EXPECTED_HEALTH_STATE_UNSUPPORTED")
                except (OSError, http.client.HTTPException, ValueError, AttributeError):
                    healthy[path] = False
            if all(healthy.values()):
                self.health[role] = {"atUtc": stamp(), "pid": child.pid, "checks": healthy,
                                     "classSources": sources.sources.copy(), "heapMiB": self.heaps[role]}
                return
            require(time.monotonic() < deadline, "ROLE_HEALTH_NOT_READY")
            time.sleep(.5)

    def check_artifact(self):
        require(file_sha(self.jar) == self.manifest["candidate"]["jar"]["sha256"], "FINAL_JAR_CHANGED")
        directory, files = self.classes
        media_pin = self.pins["SummitLoopbackMediaFixture.java"]
        media_classes({"directory": str(directory), "classes": files, "sourceSha256": media_pin}, media_pin)

    def write_ready(self):
        paths = {"ca": "stack-ca.pem", "leaf": "media-leaf.pem", "negativeLeaf": "negative-leaf.pem"}
        browser = {key: {"path": str(self.run / name), "sha256": file_sha(self.run / name)}
                   for key, name in paths.items()}
        browser.update(origin=self.media_origin, negativeTlsOrigin=self.negative_origin, leafSpkiSha256Base64=self.spki)
        origins = {role: f"http://{LOOPBACK}:{port}" for role, port in self.manifest["rolePorts"].items()}
        write_json(self.ready_receipt, {"format": "qf-summit-load-ready-v1", "ready": True, "atUtc": stamp(),
                   "runId": self.manifest["runId"], "profileId": self.manifest["profileId"],
                   "candidateCommit": self.manifest["candidate"]["commit"], "jarSha256": self.manifest["candidate"]["jar"]["sha256"],
                   "inputManifestSha256": self.hash, "compiledReceiptSha256": self.manifest["compileReceipt"]["sha256"],
                   "databaseReceiptSha256": self.manifest["databaseReceipt"]["sha256"],
                   "initializationReceiptSha256": self.manifest["initializationReceipt"]["sha256"],
                   "supplierContractSha256": self.manifest["supplierContract"]["sha256"], "syntheticDelaysMs": self.delays,
                   "apiOrigins": [origins["API-A"], origins["API-B"]], "workerHealthOrigin": origins["Worker-B"],
                   "media": browser, "roles": self.health.copy(), "ownedProcesses": [child.evidence() for child in self.history],
                   "redisTransport": self.redis_transport, "redisPort": self.redis["port"],
                   "kernelEgressIsolation": False, "productionTopologyValidated": False,
                   "executionAttempt": "fresh-v78", "runnerSourceSha256": file_sha(Path(__file__))})

    def stop_role(self, role, *, abrupt=False):
        """Deliberate C fault step. Default is a graceful owner-only stop."""
        require(role in ROLES and self.ready_receipt is not None, "ONLY_READY_APP_ROLE_CAN_BE_STOPPED")
        with self.guard:
            self.check()
            require(role in self.active, "OWNED_ROLE_NOT_RUNNING")
            child = self.active.pop(role)
        if abrupt:
            child.force_close()
        else:
            child.request_graceful_stop()
        child.finish(12)
        closure = wait_port_closed(self.manifest["rolePorts"][role], seconds=10)
        self.port_close_observations.append({"role": role, **closure})
        require(closure["state"] == "CLOSED", "STOPPED_ROLE_PORT_NOT_CLOSED")
        evidence = {**child.evidence(), "listenerClose": closure, "requestedAbrupt": abrupt, "atUtc": stamp()}
        self.faults.append(evidence)
        return evidence

    def start_role(self, role, *, redis_password_override=None, expected_health="UP"):
        """Explicitly restart one stopped role using this run's same pins and database."""
        require(role in ROLES and self.ready_receipt is not None, "ONLY_READY_APP_ROLE_CAN_BE_RESTARTED")
        self.check()
        self.db_identity()
        if role.startswith("API"):
            self.redis_transport_ready()
        self.check_artifact()
        self.launch_role(role, redis_password_override=redis_password_override, expected_health=expected_health)
        evidence = {**self.health[role], "replacementForRole": role,
                    "expectedHealthState": expected_health,
                    "syntheticRedisCredentialOverride": redis_password_override is not None}
        self.faults.append(evidence)
        return evidence

    def close(self, body_error=None):
        with self.guard:
            if self.closed.is_set():
                return
            self.closed.set()
            active = dict(self.active)
        terminal = None
        # Emit no raw exception text, class-source logs, or child environment.
        for role in ("API-B", "API-A", "Worker-B", *STOP_FILES):
            child = active.get(role)
            if child is None:
                continue
            try:
                if child.process.poll() is None:
                    if role in ROLES:
                        child.request_graceful_stop()
                    else:
                        (self.run / STOP_FILES[role]).touch(exist_ok=True)
                child.finish(12 if role in ROLES else 7)
                if role in STOP_FILES and (child.forced or child.process.returncode != 0):
                    terminal = terminal or "FixtureDidNotExitCleanly"
            except BaseException as failure:
                terminal = terminal or type(failure).__name__
            finally:
                try:
                    child.force_close()
                except BaseException as failure:
                    terminal = terminal or type(failure).__name__
        for child in reversed(self.history):
            try:
                child.finish(0)
            except BaseException as failure:
                terminal = terminal or type(failure).__name__
        if self.monitor and self.monitor.ident is not None:
            self.monitor.join(timeout=5)
            if self.monitor.is_alive():
                terminal = terminal or "MonitorDidNotStop"
        if self.evidence_open:
            observed = {str(port): port_state(port) for port in self.ports}
            if any(state != "CLOSED" for state in observed.values()):
                terminal = terminal or "OwnedPortNotClosed"
            ledgers = {}
            for name in ("provider-events.jsonl", "text-fixture-events.jsonl", "media-fixture-events.jsonl"):
                path = self.run / name
                try:
                    if path.exists():
                        ledgers[name] = {"sha256": file_sha(plain(path)), "bytes": path.stat().st_size}
                    else:
                        ledgers[name] = {"status": "NOT_CREATED"}
                except (OSError, StackFailure):
                    ledgers[name] = {"status": "UNREADABLE"}
                    terminal = terminal or "FixtureEvidenceUnreadable"
            status = ("CLEANUP_FAILED" if terminal else "STOPPED_WITH_FAILURE" if body_error or self.failure
                      else "STACK_STOPPED")
            write_json(self.run / "STACK-STOPPED.json", {"format": "qf-summit-stack-result-v1", "status": status,
                       "atUtc": stamp(), "runId": self.manifest["runId"], "profileId": self.manifest["profileId"],
                       "candidateCommit": self.manifest["candidate"]["commit"], "ownerFailure": self.failure,
                       "executionFailureType": type(body_error).__name__ if body_error else None,
                       "executionFailureCode": str(body_error) if isinstance(body_error, StackFailure)
                       and re.fullmatch(r"[A-Z0-9_]{1,100}", str(body_error)) else None,
                       "cleanupFailure": terminal, "ports": observed, "minimumResources": self.resource_min,
                       "ownedProcesses": [child.evidence() for child in self.history], "CRequestedRoleFaults": self.faults,
                       "ledgers": ledgers, "rolePortCloseObservations": self.port_close_observations,
                       "executionAttempt": "fresh-v78", "runnerSourceSha256": file_sha(Path(__file__)),
                       "redisOrDatabaseLifecycleOperations": 0, "kernelEgressIsolation": False})
        self.passwords.clear()
        self.redis.clear()
        self.shared_state_key = None
        if hasattr(self, "shared"):
            self.shared.clear()
        if terminal:
            raise StackFailure("STACK_CLEANUP_FAILED")

    def __enter__(self):
        try:
            self.begin()
            return self
        except BaseException as error:
            self.close(error)
            raise

    def __exit__(self, error_type, error, traceback):
        self.close(error)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--manifest", type=Path)
    cli.add_argument("--manifest-sha256")
    args = cli.parse_args()
    if not (args.manifest or args.manifest_sha256):
        print(json.dumps({"status": "PLAN_ONLY", "profiles": list(PROFILES), "kernelEgressIsolation": False}))
        return
    require(args.manifest and args.manifest_sha256, "MANIFEST_AND_INDEPENDENT_PIN_REQUIRED")
    manifest, *_ = validated_inputs(args.manifest, args.manifest_sha256)
    print(json.dumps({"status": "PLAN_ONLY", "runId": manifest["runId"], "profileId": manifest["profileId"],
                      "candidateCommit": manifest["candidate"]["commit"], "kernelEgressIsolation": False}))


if __name__ == "__main__":
    try:
        main()
    except StackFailure as failure:
        print(json.dumps({"status": "PLAN_REJECTED", "code": str(failure)}))
        raise SystemExit(2) from None
    except Exception as failure:
        print(json.dumps({"status": "PLAN_REJECTED", "failureType": type(failure).__name__}))
        raise SystemExit(2) from None
