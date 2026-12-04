"""Import and inspect one new D-drive WSL test distro; never start Redis."""
import argparse
import ctypes
import hashlib
import json
import re
import sys
from pathlib import Path
import subprocess
import time
from datetime import datetime, timezone

def configure(run_dir, owner, archive_sha):
    global RUN, NAME, ROOT, INSTALL, ARCHIVE, ARCHIVE_SHA
    require(re.fullmatch(r"r[0-9a-f]{12}", owner) is not None and owner != "rb976ef9a43de",
            "Fresh Redis fixture owner required")
    require(re.fullmatch(r"[0-9a-f]{64}", archive_sha) is not None, "Prepared rootfs digest required")
    root = Path(run_dir)
    require(root.drive.lower() == "d:" and root.resolve(strict=True) == root
            and root.is_dir() and root.name == owner, "Canonical D-drive owner directory required")
    RUN, NAME, ROOT = owner, "qf-ha-redis-" + owner, root
    INSTALL, ARCHIVE, ARCHIVE_SHA = ROOT / "distro", ROOT / "prepared-rootfs.tar", archive_sha
    require(ARCHIVE.resolve(strict=True) == ARCHIVE and ARCHIVE.is_file(), "Prepared archive path required")
    with ARCHIVE.open("rb") as source:
        require(hashlib.file_digest(source, "sha256").hexdigest() == ARCHIVE_SHA, "Prepared archive changed")


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def utc():
    return datetime.now(timezone.utc).isoformat()


class Memory(ctypes.Structure):
    _fields_ = [("length", ctypes.c_ulong), ("load", ctypes.c_ulong)] + [
        (key, ctypes.c_ulonglong) for key in (
            "totalPhys", "availPhys", "totalPageFile", "availPageFile",
            "totalVirtual", "availVirtual", "availExtendedVirtual")]


def memory():
    result = Memory()
    result.length = ctypes.sizeof(result)
    require(ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(result)), "Cannot observe host memory")
    return result.availPhys


def distributions():
    import winreg
    result = {}
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Lxss") as key:
        for index in range(winreg.QueryInfoKey(key)[0]):
            guid = winreg.EnumKey(key, index)
            with winreg.OpenKey(key, guid) as item:
                name = winreg.QueryValueEx(item, "DistributionName")[0]
                result[name] = {
                    "registryId": guid,
                    "basePath": winreg.QueryValueEx(item, "BasePath")[0],
                    "version": winreg.QueryValueEx(item, "Version")[0],
                }
    return result


def owned_registration():
    entry = distributions().get(NAME)
    require(entry is not None, "New test distro is not registered")
    base = str(entry["basePath"]).removeprefix("\\\\?\\")
    require(Path(base).resolve() == INSTALL.resolve() and entry["version"] == 2,
            "WSL registration does not match the exact new D-drive scope")
    return entry


def run_command(label, args, receipt, timeout=180, enforce_memory_floor=True):
    log = ROOT / ("wsl-" + label + ".log")
    require(not log.exists(), "Refusing to overwrite WSL evidence")
    started = utc()
    proc = None
    samples = []
    failure = None
    cleanup_failure = None
    observations_failed = 0
    terminated_child = False
    try:
        with log.open("xb") as stream:
            try:
                proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=stream,
                                        stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
                deadline = time.monotonic() + timeout
                while proc.poll() is None:
                    try:
                        free = memory()
                        samples.append(free)
                    except Exception:
                        observations_failed += 1
                        if enforce_memory_floor:
                            raise
                    if enforce_memory_floor and samples:
                        require(samples[-1] >= 2 * 1024**3, "Host memory floor reached")
                    require(time.monotonic() < deadline, "Bounded WSL command timed out")
                    time.sleep(0.5)
            except BaseException as error:
                failure = {"type": type(error).__name__, "message": str(error)}
                raise
            finally:
                if proc is not None and proc.poll() is None:
                    # Only the still-live Popen child is ours. Never kill by process name.
                    try:
                        terminated_child = True
                        subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                                       capture_output=True, timeout=15, creationflags=subprocess.CREATE_NO_WINDOW)
                        proc.wait(timeout=15)
                    except BaseException as error:
                        cleanup_failure = {"type": type(error).__name__, "message": str(error)}
                        raise
    finally:
        data = log.read_bytes() if log.exists() else b""
        receipt["commands"].append({"label": label, "startedUtc": started, "endedUtc": utc(),
                                    "exitCode": proc.poll() if proc is not None else None,
                                    "log": str(log), "sha256": hashlib.sha256(data).hexdigest(),
                                    "failure": failure, "childCleanupFailure": cleanup_failure,
                                    "terminatedOwnChild": terminated_child,
                                    "memoryFloorEnforced": enforce_memory_floor,
                                    "memoryObservationFailures": observations_failed,
                                    "minimumHostFreeBytes": min(samples) if samples else None})
    decoded = data.decode("utf-16-le" if b"\0" in data[:160] else "utf-8", errors="replace")
    return proc.returncode, decoded


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--execute-import-probe", action="store_true")
    parser.add_argument("--run-dir", required=True, type=Path)
    parser.add_argument("--owner", required=True)
    parser.add_argument("--prepared-sha256", required=True)
    args = parser.parse_args()
    require(sys.platform == "win32", "Windows WSL is required")
    configure(args.run_dir, args.owner, args.prepared_sha256)
    receipt = {"run": RUN, "distro": NAME, "startedUtc": utc(), "commands": [],
               "redisStarted": False, "productionChanged": False, "status": "PLAN_ONLY"}
    if not args.execute_import_probe:
        print(json.dumps(receipt))
        return
    before = distributions()
    require(NAME not in before and not INSTALL.exists(), "Import requires a fresh independent distro")
    require(memory() >= 4 * 1024**3, "Insufficient startup headroom")
    require(not (ROOT / "WSL-IMPORT-PROBE.json").exists(), "Refusing to overwrite import receipt")
    try:
        code, _ = run_command("import", ["wsl.exe", "--import", NAME, str(INSTALL), str(ARCHIVE), "--version", "2"], receipt)
        require(code == 0, "WSL import failed")
        receipt["registration"] = owned_registration()
        prefix = ["wsl.exe", "-d", NAME, "-u", "root", "--exec", "env", "-i",
                  "PATH=/usr/sbin:/usr/bin:/sbin:/bin", "HOME=/root"]
        code, owner = run_command("owner", prefix + ["/bin/cat", "/opt/qf-ha/owner.id"], receipt, 60)
        require(code == 0 and owner.strip() == RUN, "New distro owner marker mismatch")
        code, text = run_command("capability", prefix + ["/bin/sh", "/opt/qf-ha/capability_probe.sh"], receipt, 60)
        require(code in (0, 2), "Read-only capability probe failed unexpectedly")
        receipt["status"] = "CAPABILITY_NEEDS_SCOPE_REVIEW" if code == 0 else "CAPABILITY_BLOCKED"
        receipt["probeOutput"] = text
        receipt["bootstrapExecuted"] = False
    except BaseException as error:
        receipt["status"] = "CANCELLED" if isinstance(error, KeyboardInterrupt) else "FAILED"
        receipt["errorType"] = type(error).__name__
        receipt["error"] = str(error)
        raise
    finally:
        try:
            # Even a partially successful import may have registered this exact fresh name.
            if NAME in distributions():
                owned_registration()
                # Resource cleanup must remain possible precisely when memory is low.
                code, _ = run_command("terminate", ["wsl.exe", "--terminate", NAME], receipt, 60,
                                      enforce_memory_floor=False)
                receipt["terminateExit"] = code
                require(code == 0, "Could not stop the new test distro")
            after = distributions()
            require(all(after.get(name) == item for name, item in before.items()), "Existing WSL registrations changed")
            receipt["existingRegistrationsUnchanged"] = True
        except Exception as error:
            receipt["cleanupErrorType"] = type(error).__name__
            receipt["cleanupError"] = str(error)
            receipt["status"] = "CLEANUP_NEEDS_ATTENTION"
            raise
        finally:
            receipt["finishedUtc"] = utc()
            (ROOT / "WSL-IMPORT-PROBE.json").write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"status": receipt["status"], "distro": NAME, "redisStarted": False,
                      "terminateExit": receipt.get("terminateExit")}))


if __name__ == "__main__":
    main()
