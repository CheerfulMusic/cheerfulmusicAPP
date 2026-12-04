"""Run one new isolated Windows capacity test from independently pinned inputs.

The default command prints a plan without starting processes or opening connections.
Execution consumes a fresh initialized population and does not start or seed MySQL.
"""
from __future__ import annotations

import argparse
import http.client
import base64
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import re
import secrets
import sys
import time

import stack_runner as stack

HERE = Path(__file__).resolve().parent
DRIVER_ROOT = HERE.parent / "driver"
REDIS_ROOT = HERE.parent / "redis"
REDIS_PROBE_CLASS = "com.qingfeng.music.server.security.ActualRedisLoginProbe"
PROBE_REL = "redis/enhanced13/" + REDIS_PROBE_CLASS.replace(".", "/") + ".java"
REDIS_PROBE_SOURCE = HERE.parent / PROBE_REL
REDIS_CASES = {
    "STRICT_TLS_AND_HOSTNAME", "TWO_AUTHENTICATED_CLIENTS_AND_FIXTURE_VERSION",
    "ACL_UNKNOWN_IDENTITY_BAD_PASSWORD_AND_NOPERM_FAIL_CLOSED", "NATIVE_CLAIM_CROSS_CONNECTION_EXCLUSIVE_CONSUMPTION",
    "ENCRYPTION_WRONG_KEY_AND_BINDING_REJECTED", "OAUTH_CROSS_SESSION_PROVIDER_AND_CONCURRENT_ONCE",
    "SHARED_PURPOSE_AND_NONCE_ISOLATION", "INVITE_SHARED_AND_CONCURRENT_BUDGET",
    "SMS_SENT_AND_UNKNOWN_RECEIPTS_NO_REDELIVERY", "NATIVE_BUDGET_SHARED_ATOMIC_AND_CONCURRENT",
    "YOUTUBE_30_DAY_CREDENTIAL_AND_7_DAY_RECEIPT_RETENTION", "HTTP_RATE_GATE_ATOMIC_CROSS_CONNECTION",
    "AGENT_REAL_MYSQL_RESERVATION_REDIS_GATES_REPLAY_AND_FAIL_CLOSED",
}
COMPLETE = "OBSERVATION_COMPLETE_SCORE_PENDING_C"
SMOKE = "ISOLATED_QUICK_SMOKE_COMPLETE"
PROFILE = "application-capacity-ceiling-v1"
PREHEAT_ORDERS = 200
PREHEAT_SEND_SECONDS = 30
START_LEAD_SECONDS = 180


def spec_inputs(path, pin):
    spec = stack.pinned_json({"path": str(path), "sha256": pin})
    keys = {"format", "stackManifest", "population", "chromium", "redisFixture", "readRps"}
    stack.require(keys <= set(spec) <= keys | {"smokeOnly"}
                  and spec["format"] == "qf-summit-capacity-launch-v2", "FRESH_CAPACITY_SPEC_FIELDS_REQUIRED")
    manifest_ref = spec["stackManifest"]
    manifest = stack.stack_document(manifest_ref["path"], manifest_ref["sha256"])
    stack.require(type(spec.get("smokeOnly", False)) is bool, "SMOKE_MODE_MUST_BE_BOOLEAN")
    stack.require(type(spec["readRps"]) is int and 500 <= spec["readRps"] <= 600, "BOUNDED_READ_RPS")
    stack.source_inventory(manifest["sourcePins"])
    for key in ("population", "chromium", "redisFixture"):
        ref = spec[key]
        stack.require(isinstance(ref, dict) and set(ref) == {"path", "sha256"}
                      and isinstance(ref["path"], str) and Path(ref["path"]).is_absolute(), "PINNED_REFERENCE_REQUIRED")
        stack.check_sha(ref["sha256"])
    return spec, manifest


def artifact_ref(path):
    return {"path": str(path), "sha256": stack.file_sha(stack.plain(path))}


def launch_spec(spec, manifest, stack_ready, start):
    return {"format": "qf-summit-b-load-driver-v2", "runId": manifest["runId"],
            "candidateCommit": manifest["candidate"]["commit"], "workRoot": manifest["workRoot"], "readRps": spec["readRps"],
            "scenario": "application-ceiling", "apiOrigins": stack_ready["apiOrigins"],
            "finalJar": manifest["candidate"]["jar"], "initializationReceipt": manifest["initializationReceipt"],
            "population": spec["population"], "chromium": spec["chromium"], "media": stack_ready["media"],
            "browserTlsValidation": "PINNED_SYNTHETIC_LEAF_EXCEPTION", "startUtc": start.isoformat(),
            "preheatSeconds": PREHEAT_SEND_SECONDS, "expectedQuoteTotal": 5}


def verified_browser(ref):
    stack.require(set(ref) == {"path", "sha256"}, "B_BROWSER_REFERENCE_REQUIRED")
    browser = Path(ref["path"])
    stack.require(browser.is_absolute() and browser.drive.casefold() in ("c:", "d:")
                  and browser.resolve(strict=True) == browser and browser.is_file()
                  and browser.suffix.casefold() == ".exe"
                  and stack.file_sha(browser) == stack.check_sha(ref["sha256"]), "B_BROWSER_PIN_MISMATCH")


def redis_class(pins):
    base = stack.load_pinned_module(REDIS_ROOT / "import_probe.py", pins["redis/import_probe.py"], "import_probe")
    previous = sys.modules.get("import_probe")
    sys.modules["import_probe"] = base
    try:
        owner = stack.load_pinned_module(REDIS_ROOT / "redis_runtime_enhanced_owned.py",
                                         pins["redis/redis_runtime_enhanced_owned.py"], "_capacity_redis_enhanced_owner")
    finally:
        if previous is None:
            sys.modules.pop("import_probe", None)
        else:
            sys.modules["import_probe"] = previous
    return owner.OwnedRedis


def redis_probe_inputs(manifest):
    compile_receipt = stack.pinned_json(manifest["compileReceipt"])
    probe = compile_receipt["compiled"]["redis-storage"]
    probe_sha = stack.source_inventory(manifest["sourcePins"])[PROBE_REL]
    stack.require(probe["sourceSha256"] == probe_sha, "B_ENHANCED_REDIS13_SOURCE_PIN")
    stack.verified_bytes(REDIS_PROBE_SOURCE, probe_sha)
    classes = stack.plain(probe["directory"], directory=True)
    prefix = REDIS_PROBE_CLASS.replace(".", "/")
    actual = {}
    for path in classes.rglob("*"):
        if path.is_dir():
            stack.plain(path, directory=True)
            continue
        name = path.relative_to(classes).as_posix()
        stack.require(re.fullmatch(re.escape(prefix) + r"(?:\$[A-Za-z0-9_$]+)?\.class", name),
                      "B_ENHANCED_REDIS13_CLASS_DIRECTORY_CONTENT")
        actual[name] = stack.file_sha(stack.plain(path))
    expected = {name.replace("\\", "/"): digest for name, digest in probe["classes"].items()}
    stack.require(actual == expected and prefix + ".class" in actual and len(expected) == len(probe["classes"]),
                  "B_ENHANCED_REDIS13_CLASS_INVENTORY")
    return classes, stack.plain(compile_receipt["unpacked"], directory=True), probe_sha


def require_redis_probe_pass(report, owner_id, commit, jar_sha, ca_sha, probe_sha):
    stack.require(report.get("format") == "qf-actual-redis-login-probe-v1" and report.get("status") == "PASS"
                  and report.get("candidateCommit") == commit and report.get("finalJarSha256") == jar_sha
                  and report.get("sourceSha256") == probe_sha and report.get("caSha256") == ca_sha
                  and report.get("fixtureOwner") == owner_id, "B_ENHANCED_REDIS13_RECEIPT_IDENTITY")
    cases = report.get("cases", [])
    stack.require(len(cases) == 13 and {case["name"] for case in cases} == REDIS_CASES
                  and all(case["status"] == "PASS" for case in cases), "B_ENHANCED_REDIS13_GROUPS_REQUIRED")
    stack.require(report.get("cloudOrProviderCalls") == 0 and report.get("actualYoutubeUpload") is False
                  and report.get("httpOrAlbFailoverTested") is False, "REDIS_PROBE_SCOPE_MISMATCH")



def api_get(api_port, session, path):
    stack.require(re.fullmatch(r"[A-Za-z0-9._~+/=-]{16,512}", session) is not None, "SYNTHETIC_SESSION_REQUIRED")
    conn = http.client.HTTPConnection("127.0.0.1", api_port, timeout=8)
    try:
        conn.request("GET", path, headers={"Accept": "application/json", "Cookie": "QF_SESSION=" + session,
                                            "User-Agent": "QF-Redis-3b-Fault-Slice/1"})
        response = conn.getresponse()
        raw = response.read(65537)
        stack.require(len(raw) <= 65536, "API_RESPONSE_TOO_LARGE")
        headers = {key.lower(): value for key, value in response.getheaders()}
        try:
            body = json.loads(raw) if raw else None
        except (ValueError, UnicodeError):
            body = None
        return response.status, headers, body
    except Exception:
        raise stack.StackFailure("SYNTHETIC_API_GET_FAILED_NO_RETRY") from None
    finally:
        conn.close()


def create_agent_conversations(spec, runtime, output_dir):
    ref = spec["population"]
    path = stack.pinned(ref)
    try:
        data = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError, UnicodeError):
        raise stack.StackFailure("PRIVATE_POPULATION_UNREADABLE") from None
    stack.require(data.get("format") == "qf-summit-b-load-population-v1"
                  and data.get("runId") == runtime.manifest["runId"]
                  and data.get("candidateCommit") == runtime.manifest["candidate"]["commit"]
                  and len(data.get("readers", [])) == 5000 and len(data.get("formal", [])) == 3300
                  and len(data.get("preheat", [])) == 200, "PRIVATE_POPULATION_AGENT_INPUT_MISMATCH")
    readers = {row.get("creatorId"): row for row in data["readers"]}
    chosen = data["formal"][:2]
    stack.require(len(chosen) == 2 and chosen[0].get("creatorId") != chosen[1].get("creatorId"),
                  "TWO_DISTINCT_SYNTHETIC_AGENT_OWNERS_REQUIRED")
    owners, conversations = [], []
    port = runtime.manifest["rolePorts"]["API-A"]
    for assignment in chosen:
        owner_id = assignment["creatorId"]
        reader = readers.get(owner_id)
        stack.require(isinstance(reader, dict) and reader.get("initialBalance", 0) >= 10,
                      "FUNDED_SYNTHETIC_AGENT_OWNER_REQUIRED")
        status, _, body = api_get(port, reader["session"], "/api/app/agent/conversations/current")
        conversation = body.get("id") if isinstance(body, dict) else None
        stack.require(status == 200 and isinstance(conversation, str)
                      and re.fullmatch(r"[0-9a-f-]{36}", conversation) is not None,
                      "ACTUAL_AGENT_CONVERSATION_HTTP_CREATE_FAILED")
        owners.append(owner_id)
        conversations.append(conversation)
    stack.require(len(set(owners)) == len(set(conversations)) == 2, "DISTINCT_AGENT_CONVERSATION_BINDING_REQUIRED")
    receipt = {"format": "qf-c-3b-agent-conversations-created-v1", "runId": runtime.manifest["runId"],
               "candidateCommit": runtime.manifest["candidate"]["commit"], "apiRole": "API-A", "httpMethod": "GET",
               "path": "/api/app/agent/conversations/current", "httpStatuses": [200, 200],
               "owners": owners, "conversations": conversations, "modelCalls": 0,
               "tokenValuesLogged": False, "createdUtc": stack.stamp()}
    path_out = output_dir / "AGENT-CONVERSATION-SETUP.json"
    stack.write_json(path_out, receipt)
    return {"owners": owners, "conversations": conversations, "receipt": artifact_ref(path_out)}


def run_redis_probe(directory, runtime, owned, connection, state_key, manifest, probe_paths,
                    db_password, agent_sessions, redis_deadline):
    owner_id = connection["username"].removeprefix("qftest_")
    stack.require(re.fullmatch(r"r[0-9a-f]{12}", owner_id), "B_ENHANCED_REDIS_FIXTURE_IDENTITY")
    java = stack.plain(runtime.owner.JAVA / "java.exe")
    env = stack.clean_env(directory, java)
    for name in ("home", "tmp"):
        (directory / name).mkdir()
    ca = stack.plain(connection["caFile"])
    ca_sha = stack.file_sha(ca)
    database_receipt = stack.pinned_json(manifest["databaseReceipt"])
    descriptor_ref = database_receipt["bootstrap"]["descriptor"]
    stack.require(set(descriptor_ref) == {"path", "sha256"}, "V78_DESCRIPTOR_REFERENCE_REQUIRED")
    descriptor_path = stack.pinned(descriptor_ref)
    secrets_env = {
        "QF_REDIS_PROBE_USERNAME": connection["username"],
        "QF_REDIS_PROBE_PASSWORD": connection["password"],
        "QF_REDIS_PROBE_AES256_BASE64": state_key,
        "QF_REDIS_AGENT_DESCRIPTOR_FILE": str(descriptor_path),
        "QF_REDIS_AGENT_DESCRIPTOR_SHA256": descriptor_ref["sha256"],
        "QF_REDIS_AGENT_DB_USER": runtime.database["roles"]["API-A"],
        "QF_REDIS_AGENT_DB_PASSWORD": db_password,
        "QF_REDIS_AGENT_OWNER_A": agent_sessions["owners"][0],
        "QF_REDIS_AGENT_OWNER_B": agent_sessions["owners"][1],
        "QF_REDIS_AGENT_CONVERSATION_A": agent_sessions["conversations"][0],
        "QF_REDIS_AGENT_CONVERSATION_B": agent_sessions["conversations"][1],
    }
    helper = runtime.sources_dir / "owned_process.py"
    classes, exploded, probe_sha = probe_paths
    classpath = os.pathsep.join(map(str, (classes, exploded / "BOOT-INF/classes", exploded / "BOOT-INF/lib/*")))
    jar = manifest["candidate"]["jar"]
    source = REDIS_PROBE_SOURCE
    output = directory / "REDIS-ENHANCED13.json"
    log_path = directory / "REDIS-ENHANCED13.private.log"
    command = [str(java), "-Xms32m", "-Xmx256m", "-XX:ActiveProcessorCount=2", "-cp", classpath,
               REDIS_PROBE_CLASS, "--jar", jar["path"], "--jar-sha256", jar["sha256"],
               "--unpacked", str(exploded), "--source", str(source), "--source-sha256", probe_sha,
               "--commit", manifest["candidate"]["commit"], "--redis-port", str(connection["port"]),
               "--ca", str(ca), "--ca-sha256", ca_sha, "--run", owner_id, "--output", str(output), "--execute"]
    stop_at = min(time.monotonic() + 180, redis_deadline - 45)
    stack.resource_levels(directory, runtime.owner)
    owned.check()
    stack.require(time.monotonic() < stop_at, "B_ENHANCED_REDIS13_NO_RUNTIME_BUDGET")
    with log_path.open("x", encoding="utf-8") as log:
        def observe(line):
            for value in secrets_env.values():
                if isinstance(value, str) and value:
                    line = line.replace(value, "[redacted]")
            if log.tell() < 2 * 1024 * 1024:
                log.write(line + "\n")
            return False
        child = stack.OwnedProcess("B-enhanced-redis-13-probe", observe)
        try:
            child.start(helper, command, directory, {**env, **secrets_env})
            while child.process.poll() is None:
                owned.check()
                stack.resource_levels(directory, runtime.owner)
                stack.require(time.monotonic() < stop_at, "B_ENHANCED_REDIS13_180_SECOND_LIMIT")
                time.sleep(.2)
        finally:
            child.finish(0)
    stack.require(child.process.returncode == 0 and not child.read_failure,
                  "B_ENHANCED_REDIS13_FAILED_SEE_PRIVATE_LOG")
    ref = artifact_ref(output)
    report = stack.pinned_json(ref)
    require_redis_probe_pass(report, owner_id, manifest["candidate"]["commit"], jar["sha256"], ca_sha, probe_sha)
    return ref


def redis_fail_closed_slice(runtime, spec):
    population_path = stack.pinned(spec["population"])
    data = json.loads(population_path.read_text(encoding="utf-8-sig"))
    readers = {row["creatorId"]: row for row in data["readers"]}
    owner_id = data["formal"][2]["creatorId"]
    session = readers[owner_id]["session"]
    api_a = runtime.manifest["rolePorts"]["API-A"]
    api_b = runtime.manifest["rolePorts"]["API-B"]
    baseline_b = api_get(api_b, session, "/api/app/credits")
    stack.require(baseline_b[0] == 200, "API_B_BASELINE_CREDITS_READ_FAILED")
    stopped = runtime.stop_role("API-A", abrupt=True)
    through_b = api_get(api_b, session, "/api/app/credits")
    stack.require(through_b[0] == 200, "API_B_MUST_SERVE_WHILE_API_A_STOPPED")
    down = runtime.start_role("API-A", redis_password_override="INVALID_SYNTHETIC_REDIS_PASSWORD", expected_health="DOWN")
    failed = api_get(api_a, session, "/api/app/credits")
    other = api_get(api_b, session, "/api/app/credits")
    body = failed[2] if isinstance(failed[2], dict) else {}
    cache = failed[1].get("cache-control", "").lower()
    stack.require(failed[0] == 503 and body.get("code") == "RATE_LIMIT_UNAVAILABLE"
                  and "no-store" in cache and other[0] == 200,
                  "REDIS_CREDENTIAL_FAILURE_MUST_FAIL_CLOSED_NO_STORE")
    runtime.stop_role("API-A", abrupt=True)
    recovered = runtime.start_role("API-A")
    final_a = api_get(api_a, session, "/api/app/credits")
    final_b = api_get(api_b, session, "/api/app/credits")
    stack.require(final_a[0] == final_b[0] == 200, "API_RESTART_SHARED_SESSION_RECOVERY_FAILED")
    result = {"format": "qf-c-redis-api-fail-closed-slice-v1", "runId": runtime.manifest["runId"],
              "candidateCommit": runtime.manifest["candidate"]["commit"], "fault": "API-A synthetic invalid Redis ACL credential",
              "redisServerStopped": False, "ALBTested": False, "status": "PASS",
              "APIAStopped": stopped, "APIAWithBadSyntheticCredential": down,
              "APIARecovered": recovered, "whileStoppedAPI_BStatus": through_b[0],
              "badCredentialAPIA": {"status": failed[0], "code": body.get("code"), "cacheControlNoStore": "no-store" in cache},
              "whileBadCredentialAPI_BStatus": other[0], "recoveredStatuses": [final_a[0], final_b[0]],
              "sameSyntheticSession": True, "POSTAttempts": 0, "checkedUtc": stack.stamp()}
    out = runtime.run / "REDIS-API-FAIL-CLOSED-SLICE.json"
    stack.write_json(out, result)
    return artifact_ref(out)

def run_driver(runtime, directory, spec, manifest, start, driver_bytes, player_bytes, smoke_only=False):
    ready_ref = artifact_ref(runtime.ready_receipt)
    config = launch_spec(spec, manifest, stack.pinned_json(ready_ref), start)
    config["readinessReceipt"] = ready_ref
    sources, output = directory / "b-source", directory / "b-output"
    sources.mkdir()
    output.mkdir()
    (sources / "driver.py").write_bytes(driver_bytes)
    (sources / "browser_player.js").write_bytes(player_bytes)
    descriptor = directory / "B-DESCRIPTOR.json"
    stack.write_json(descriptor, config)
    if smoke_only:
        smoke_source = stack.verified_bytes(HERE / "quick_smoke.py", runtime.source_pins["runtime/quick_smoke.py"])
        (sources / "quick_smoke.py").write_bytes(smoke_source)
    observation_end = start + timedelta(seconds=3 * 300 + 480)
    lead = (start - datetime.now(timezone.utc)).total_seconds()
    stack.require(PREHEAT_SEND_SECONDS + 30 <= lead <= 600, "B_FIXED_T0_PREHEAT_WINDOW_LOST")
    remaining = (observation_end - datetime.now(timezone.utc)).total_seconds()
    stack.require(time.monotonic() + remaining + 45 <= runtime.deadline, "B_TAIL_WOULD_OUTLIVE_THE_STACK")

    child = stack.OwnedProcess("B-capacity-driver", lambda _: False)
    command = [sys.executable, "-s", "-B", "-u", str(sources / "driver.py"),
               "--config", str(descriptor), "--config-sha256", stack.file_sha(descriptor),
               "--execute", "--out", str(output)]
    if smoke_only:
        command = [sys.executable, "-s", "-B", "-u", str(sources / "quick_smoke.py"),
                   str(descriptor), stack.file_sha(descriptor), str(output), str(runtime.run)]
    # Track normal driver exit separately from application liveness. The
    # existing stack watchdog still owns this child's Job through history.
    try:
        with runtime.guard:
            runtime.check()
            runtime.history.append(child)
            child.start(runtime.sources_dir / "owned_process.py", command, directory, runtime.env)
        while child.process.poll() is None:
            runtime.check()
            time.sleep(.2)
    finally:
        child.finish(0)
    runtime.check()
    if smoke_only:
        record = artifact_ref(output / "SMOKE-RESULT.json")
        observation = stack.pinned_json(record)
        stack.require(child.process.returncode == 0 and observation["status"] == "QUICK_SMOKE_PASS"
                      and observation["runId"] == manifest["runId"] and observation["formalRequests"] == 0,
                      "C_QUOTE_SMOKE_FAILED_SEE_PRIVATE_RESULT")
        return {"result": record, "descriptor": artifact_ref(descriptor)}
    record = artifact_ref(output / "RESULT.json")
    ledger = artifact_ref(output / "MANIFEST.json")
    result, inventory = stack.pinned_json(record), stack.pinned_json(ledger)
    stack.require(child.process.returncode == 0 and all(
        row["status"] == COMPLETE and row["runId"] == manifest["runId"] and row["candidateCommit"] == manifest["candidate"]["commit"]
        for row in (result, inventory)), "B_DRIVER_FAILED_SEE_PRIVATE_RESULT")
    return {"result": record, "manifest": ledger, "descriptor": artifact_ref(descriptor)}


def run_capacity(spec_path, spec_sha256, *, confirmation, db_check, role_env=None):
    stack.require(sys.platform == "win32" and confirmation == "C_EXECUTE_APPLICATION_CAPACITY_ONCE"
                  and callable(db_check), "C_OWNED_EXECUTION_REQUIRED")
    spec, manifest = spec_inputs(spec_path, spec_sha256)
    manifest_ref = spec["stackManifest"]
    _, _, _, database, seed, *_ = stack.validated_inputs(manifest_ref["path"], manifest_ref["sha256"])
    stack.require(seed.get("status") == "INITIALIZATION_VERIFIED"
                  and seed.get("jarSha256") == manifest["candidate"]["jar"]["sha256"]
                  and seed.get("scenario") == "application-ceiling" and seed.get("formalCount") == 3300
                  and seed.get("preheatCount") == PREHEAT_ORDERS, "B_FINAL_V78_INITIALIZATION_REQUIRED")
    stack.require(spec["population"]["sha256"] == seed["populationSha256"], "C_POPULATION_PIN_MISMATCH")
    stack.pinned(spec["population"])
    verified_browser(spec["chromium"])
    smoke_only = spec.get("smokeOnly", False)
    pins = stack.source_inventory(manifest["sourcePins"])
    driver_bytes = stack.verified_bytes(DRIVER_ROOT / "driver.py", pins["driver/driver.py"])
    player_bytes = stack.verified_bytes(DRIVER_ROOT / "browser_player.js", pins["driver/browser_player.js"])
    probe_paths = redis_probe_inputs(manifest)
    fixture = stack.pinned_json(spec["redisFixture"])
    work_root = stack.plain(manifest["workRoot"], directory=True)
    stack.require(stack.plain(fixture["runDir"], directory=True).is_relative_to(work_root),
                  "REDIS_FIXTURE_OUTSIDE_WORK_ROOT")
    redis_port = manifest["redisPort"]
    db_fields = ("host", "port", "schema", "mysqlUuid", "dataDirectory")
    stack.require(db_check() == {key: database[key] for key in db_fields}, "C_DATABASE_NOT_CURRENT")
    source_env = os.environ if role_env is None else role_env
    names = {role: "QF_TEST_" + role.upper().replace("-", "_") + "_DB_PASSWORD" for role in stack.ROLES}
    passwords = {role: source_env.get(key) for role, key in names.items()}
    stack.require(all(isinstance(value, str) and 16 <= len(value) <= 192 and value.isascii()
                      and value.isprintable() and " " not in value for value in passwords.values()),
                  "C_PRIVATE_ROLE_ENV_REQUIRED")
    clean_baseline = capacity_baseline(database, passwords["API-A"])
    owner_module = stack.load_pinned_module(stack.TRANSPORT / "transport_acceptance.py",
                                             pins["transport/transport_acceptance.py"], "_capacity_transport")
    root = work_root / "capacity-runs"
    root.mkdir(exist_ok=True)
    stack.plain(root, directory=True)
    directory = root / manifest["runId"]
    directory.mkdir()
    acl_env = {"SYSTEMROOT": os.environ["SystemRoot"]}
    owner_module.protect_directory(directory, acl_env)
    stack.verify_private_root(directory, acl_env)
    redis_owner = redis_class(pins)(directory / "redis-runtime", fixture, redis_port,
                                    pins["redis/fixture-redis-enhanced.sh"], pins["redis/delegation_guard.sh"])
    stack.require(stack.port_state(redis_port) == "CLOSED", "OWNED_REDIS_PORT_NOT_PROVEN_FREE")
    runtime_root = work_root / "runs" / manifest["runId"]
    stack.require(not os.path.lexists(runtime_root), "STACK_RUN_ID_ALREADY_CLAIMED")
    result = {"format": "qf-summit-capacity-launch-result-v1", "runId": manifest["runId"],
              "candidateCommit": manifest["candidate"]["commit"], "profileId": PROFILE, "preheatOrders": PREHEAT_ORDERS,
              "capacityScored": False, "inputSha256": spec_sha256, "redisPort": redis_port, "sendReadRps": spec["readRps"],
              "status": "NOT_STARTED", "startedUtc": stack.stamp(), "cloudOrProviderCalls": 0,
              "beforeCapacity": clean_baseline,
              "executionAttempt": "fresh-v78",
              "harnessSources": {"runCapacitySha256": stack.file_sha(Path(__file__)),
                                 "stackRunnerSha256": stack.file_sha(Path(stack.__file__))}}
    failure = None
    phase = "OWNED_REDIS_START"
    try:
        redis_deadline = time.monotonic() + 3600
        redis_owner.start()
        redis_connection = redis_owner.connection()
        stack.require(redis_connection["port"] == redis_port, "OWNED_DIRECT_ENHANCED_REDIS_REQUIRED")
        state_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
        phase = "APPLICATION_STACK_START"
        with stack.StackRun(manifest_ref["path"], manifest_ref["sha256"], confirmation="C_CONTROLLED_SYNTHETIC_STACK",
                            db_passwords=passwords, db_check=db_check, redis_connection=redis_connection,
                            redis_check=redis_owner.check, redis_deadline=redis_deadline,
                            shared_state_key=state_key) as runtime:
            phase = "FRESH_REDIS13_PROBE"
            sessions = create_agent_conversations(spec, runtime, directory)
            result["redisProbeResult"] = run_redis_probe(directory, runtime, redis_owner, redis_connection,
                                                       state_key, manifest, probe_paths, passwords["API-A"],
                                                       sessions, redis_deadline)
            phase = "REDIS_API_FAIL_CLOSED_SLICE"
            result["redisApiFailClosedSlice"] = redis_fail_closed_slice(runtime, spec)
            # Seal T0 once after preflight; retain the fixed windows if formal traffic starts.
            start = datetime.now(timezone.utc) + timedelta(seconds=START_LEAD_SECONDS)
            result["fixedStartUtc"] = start.isoformat()
            phase = "B_DRIVER_EXECUTION"
            result["driver"] = run_driver(runtime, directory, spec, manifest, start, driver_bytes, player_bytes, smoke_only)
            phase = "APPLICATION_STACK_CLOSE"
        result["status"] = SMOKE if smoke_only else COMPLETE
    except BaseException as error:
        failure = error
        result.update(status="FAILED", failurePhase=phase, failureType=type(error).__name__)
        if isinstance(error, stack.StackFailure) and re.fullmatch(r"[A-Z0-9_]{1,100}", str(error)):
            result["failureCode"] = str(error)
    finally:
        try:
            redis_owner.close()
        except BaseException as error:
            failure = failure or error
            result.update(status="REDIS_CLEANUP_FAILED", cleanupFailureType=type(error).__name__)
        passwords.clear()
    for name, path in (("redisProbeResult", directory / "REDIS-ENHANCED13.json"),
                       ("redisProbeLog", directory / "REDIS-ENHANCED13.private.log"),
                       ("apiFailClosedSlice", runtime_root / "REDIS-API-FAIL-CLOSED-SLICE.json"),
                       ("stackStopped", runtime_root / "STACK-STOPPED.json"),
                       ("redisStopped", directory / "redis-runtime" / "RUNTIME.json"),
                       ("driverResult", directory / "b-output/RESULT.json"),
                       ("driverManifest", directory / "b-output/MANIFEST.json")):
        if path.is_file():
            result[name] = artifact_ref(path)
    if result["status"] in (COMPLETE, SMOKE):
        try:
            stack.require(stack.pinned_json(result["stackStopped"])["status"] == "STACK_STOPPED"
                          and stack.pinned_json(result["redisStopped"])["status"] == "CLOSED"
                          and stack.port_state(redis_port) == "CLOSED", "CLEAN_SHUTDOWN_EVIDENCE_REQUIRED")
        except Exception as error:
            failure = error
            result.update(status="CLEANUP_NOT_PROVEN", cleanupFailureType=type(error).__name__)
    result["finishedUtc"] = stack.stamp()
    receipt = directory / "CAPACITY-RESULT.json"
    stack.write_json(receipt, result)
    print(json.dumps({"status": result["status"], "receipt": str(receipt)}), flush=True)
    if failure:
        raise stack.StackFailure("C_CAPACITY_EXECUTION_FAILED_SEE_PRIVATE_RECEIPT") from None
    return receipt



def capacity_baseline(database, password):
    import pymysql
    connection = pymysql.connect(host="127.0.0.1", port=database["port"], user=database["roles"]["API-A"],
                                 password=password, database=database["schema"], connect_timeout=4,
                                 read_timeout=4, write_timeout=4, autocommit=True, ssl_disabled=True)
    try:
        with connection.cursor() as cursor:
            cursor.execute("SELECT @@server_uuid,@@port,DATABASE(),CURRENT_USER()")
            stack.require(cursor.fetchone() == (database["mysqlUuid"], database["port"], database["schema"],
                                                 database["roles"]["API-A"] + "@127.0.0.1"),
                          "SYNTHETIC_CAPACITY_BASELINE_WRONG_IDENTITY")
            cursor.execute("SELECT (SELECT COUNT(*) FROM generation_task),"
                           "(SELECT COUNT(*) FROM quick_creation),"
                           "(SELECT COUNT(*) FROM credit_ledger WHERE entry_type='DEBIT')")
            generation, quick, debits = cursor.fetchone()
            stack.require((generation, quick, debits) == (0, 0, 0), "CAPACITY_POPULATION_ALREADY_USED")
    finally:
        connection.close()
    return {"generationTasks": generation, "quickCreations": quick, "debits": debits,
            "actor": "API-A", "readOnly": True, "atUtc": stack.stamp()}


def database_check(spec_path, spec_sha256, role_env):
    spec, manifest = spec_inputs(spec_path, spec_sha256)
    _, _, _, database, *_ = stack.validated_inputs(spec["stackManifest"]["path"], spec["stackManifest"]["sha256"])
    username = database["roles"]["API-A"]
    password = role_env.get("QF_TEST_API_A_DB_PASSWORD")
    stack.require(isinstance(password, str) and password, "C_DATABASE_CHECK_CREDENTIAL_REQUIRED")
    try:
        import pymysql
        connection = pymysql.connect(host="127.0.0.1", port=database["port"], user=username, password=password,
                                     database=database["schema"], connect_timeout=4, read_timeout=4,
                                     write_timeout=4, autocommit=True, ssl_disabled=True)
        try:
            with connection.cursor() as cursor:
                cursor.execute("SELECT @@server_uuid,@@port,@@datadir,DATABASE()")
                row = cursor.fetchone()
        finally:
            connection.close()
    except Exception:
        raise stack.StackFailure("C_SYNTHETIC_DB_IDENTITY_READ_FAILED") from None
    return {"host": "127.0.0.1", "mysqlUuid": str(row[0]), "port": int(row[1]),
            "dataDirectory": str(Path(str(row[2])).resolve()), "schema": str(row[3])}


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--spec", type=Path, required=True)
    args.add_argument("--spec-sha256", required=True)
    args.add_argument("--execute", action="store_true")
    options = args.parse_args()
    spec, manifest = spec_inputs(options.spec, options.spec_sha256)
    if not options.execute:
        print(json.dumps({"status": "PLAN_ONLY", "runId": manifest["runId"], "candidateCommit": manifest["candidate"]["commit"],
                          "profileId": PROFILE, "windows": 0 if spec.get("smokeOnly", False) else 3,
                          "formalPerWindow": 0 if spec.get("smokeOnly", False) else 1100,
                          "preheatExcluded": PREHEAT_ORDERS, "redisEnhancedGroups": 13, "sendReadRps": spec["readRps"],
                          "productionAccess": False, "processesStarted": 0}))
        return
    env = os.environ
    check = lambda: database_check(options.spec, options.spec_sha256, env)
    run_capacity(options.spec, options.spec_sha256, confirmation="C_EXECUTE_APPLICATION_CAPACITY_ONCE",
                 db_check=check, role_env=env)


if __name__ == "__main__":
    try:
        main()
    except stack.StackFailure as failure:
        print(json.dumps({"status": "REJECTED_OR_FAILED", "code": str(failure)}))
        raise SystemExit(2) from None
    except Exception as failure:
        print(json.dumps({"status": "REJECTED_OR_FAILED", "failureType": type(failure).__name__}))
        raise SystemExit(2) from None
