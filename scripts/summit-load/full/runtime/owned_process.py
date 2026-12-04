"""Windows owned-child supervisor for the isolated summit stack.

The helper waits on a private pipe until its parent has assigned it to a
non-breakaway Windows Job. It never enumerates or signals other process trees.
"""
from __future__ import annotations

import ctypes
from ctypes import wintypes
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
import os
import re
import socket
import ssl
import subprocess
import sys
import threading
import time


class _BasicLimits(ctypes.Structure):
    _fields_ = [
        ("process_time", ctypes.c_int64), ("job_time", ctypes.c_int64),
        ("flags", wintypes.DWORD), ("min_ws", ctypes.c_size_t), ("max_ws", ctypes.c_size_t),
        ("process_limit", wintypes.DWORD), ("affinity", ctypes.c_size_t),
        ("priority", wintypes.DWORD), ("scheduling", wintypes.DWORD),
    ]


class _IoCounters(ctypes.Structure):
    _fields_ = [(name, ctypes.c_uint64) for name in
                ("reads", "writes", "other", "bytes_read", "bytes_written", "bytes_other")]


class _ExtendedLimits(ctypes.Structure):
    _fields_ = [("basic", _BasicLimits), ("io", _IoCounters)] + [
        (name, ctypes.c_size_t) for name in ("process_memory", "job_memory", "peak_process", "peak_job")
    ]


def win_api(library, name, result, *arguments):
    function = getattr(ctypes.WinDLL(library, use_last_error=True), name)
    function.restype = result
    function.argtypes = arguments
    return function


class WindowsJob:
    def __init__(self):
        self.lock = threading.Lock()
        self.close_handle = win_api("kernel32", "CloseHandle", wintypes.BOOL, wintypes.HANDLE)
        create = win_api("kernel32", "CreateJobObjectW", wintypes.HANDLE, ctypes.c_void_p, wintypes.LPCWSTR)
        configure = win_api("kernel32", "SetInformationJobObject", wintypes.BOOL, wintypes.HANDLE,
                            ctypes.c_int, ctypes.c_void_p, wintypes.DWORD)
        self.assign_process = win_api("kernel32", "AssignProcessToJobObject", wintypes.BOOL,
                                      wintypes.HANDLE, wintypes.HANDLE)
        self.handle = create(None, None)
        if not self.handle:
            raise OSError("WINDOWS_JOB_CREATE_FAILED")
        limits = _ExtendedLimits()
        limits.basic.flags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if not configure(self.handle, 9, ctypes.byref(limits), ctypes.sizeof(limits)):
            self.close()
            raise OSError("WINDOWS_JOB_LIMITS_FAILED")

    def assign(self, process):
        # CPython Windows Popen retains the actual CreateProcess handle. The
        # waiting child is never rediscovered by process name or numeric PID.
        if not self.assign_process(self.handle, int(process._handle)):
            raise OSError("OWNED_HELPER_JOB_ASSIGN_FAILED")

    def close(self):
        with self.lock:
            if self.handle:
                if not self.close_handle(self.handle):
                    raise OSError("WINDOWS_JOB_CLOSE_FAILED")
                self.handle = None


class OwnedProcess:
    def __init__(self, label, observe):
        self.label = label
        self.observe = observe
        self.ready = threading.Event()
        self.read_failure = None
        self.diagnostic_types = set()
        self.counts = {"lines": 0, "warningLines": 0, "errorLines": 0, "overlongLines": 0}
        self.job = None
        self.process = None
        self.reader = None
        self.pid = None
        self.forced = False
        self.graceful_requested = False

    def start(self, helper, command, cwd, env, *, java=False):
        self.job = WindowsJob()
        startup = subprocess.STARTUPINFO()
        startup.dwFlags = subprocess.STARTF_USESHOWWINDOW
        startup.wShowWindow = subprocess.SW_HIDE
        try:
            self.process = subprocess.Popen(
                [sys.executable, "-I", "-B", str(helper), "--owned-child", "java" if java else "plain", *command],
                env=env, cwd=cwd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                creationflags=subprocess.CREATE_NO_WINDOW, startupinfo=startup,
            )
            self.job.assign(self.process)
            self.reader = threading.Thread(name=f"{self.label}-redacted-output", target=self.read, daemon=True)
            self.reader.start()
            self.process.stdin.write(b"QF_STACK_RELEASE_PRIVATE_JOB\n")
            self.process.stdin.flush()
        except BaseException:
            try:
                self.job.close()
            finally:
                # Assignment can fail before the helper joined the Job. Its
                # input gate still prevents it from spawning any descendants.
                if self.process and self.process.poll() is None:
                    self.process.terminate()
                    self.process.wait(timeout=5)
                if self.reader and self.reader.ident is not None:
                    self.reader.join(timeout=5)
                if self.process:
                    self.process.stdin.close()
                    self.process.stdout.close()
            raise

    def read(self):
        try:
            discard_tail = False
            while raw := self.process.stdout.readline(16384):
                if not raw.endswith(b"\n"):
                    if not discard_tail:
                        self.counts["overlongLines"] += 1
                    discard_tail = True
                    continue
                if discard_tail:
                    discard_tail = False
                    continue
                line = raw.decode("utf-8", errors="replace").strip()
                match = re.fullmatch(r"@STACK_CHILD ([1-9][0-9]{0,9})", line)
                if match and self.pid is None:
                    self.pid = int(match.group(1))
                    continue
                self.counts["lines"] += 1
                if re.search(r"\bWARN(?:ING)?\s", line):
                    self.counts["warningLines"] += 1
                if re.search(r"\bERROR\s", line):
                    self.counts["errorLines"] += 1
                diagnostic = re.match(
                    r"^(?:@STACK_HELPER_ERROR |Caused by:\s+)((?:[\w$]+\.)*[\w$]+(?:Exception|Error))\b", line)
                if diagnostic and len(self.diagnostic_types) < 10:
                    self.diagnostic_types.add(diagnostic.group(1))
                if self.observe(line):
                    self.ready.set()
        except Exception as error:
            self.read_failure = type(error).__name__

    def request_graceful_stop(self):
        if self.process.poll() is None:
            try:
                self.process.stdin.write(b"QF_STACK_STOP_JAVA\n")
                self.process.stdin.flush()
                self.graceful_requested = True
            except (BrokenPipeError, OSError):
                pass

    def force_close(self):
        if self.process and self.process.poll() is None:
            self.forced = True
        if self.job:
            self.job.close()

    def finish(self, seconds):
        if not self.process:
            self.force_close()
            return
        try:
            self.process.wait(timeout=seconds)
        except subprocess.TimeoutExpired:
            self.force_close()
        finally:
            # Also close on KeyboardInterrupt or a successful supervisor exit
            # with an unexpectedly surviving descendant.
            self.force_close()
            self.process.wait(timeout=5)
            if self.reader and self.reader.ident is not None:
                self.reader.join(timeout=5)
            self.process.stdin.close()
            self.process.stdout.close()
        if self.reader and self.reader.is_alive():
            raise RuntimeError("OUTPUT_READER_DID_NOT_STOP")

    def evidence(self):
        return {"label": self.label, "supervisorPid": self.process.pid if self.process else None,
                "processPid": self.pid, "exitCode": self.process.poll() if self.process else None,
                "forcedTreeClose": self.forced,
                "gracefulJavaStopRequested": self.graceful_requested,
                "redactedOutputCounters": self.counts.copy(),
                "diagnosticTypes": sorted(self.diagnostic_types.copy()), "outputObserverFailure": self.read_failure}


def private_console():
    free_console = win_api("kernel32", "FreeConsole", wintypes.BOOL)
    alloc_console = win_api("kernel32", "AllocConsole", wintypes.BOOL)
    get_window = win_api("kernel32", "GetConsoleWindow", wintypes.HWND)
    show_window = win_api("user32", "ShowWindow", wintypes.BOOL, wintypes.HWND, ctypes.c_int)
    ctrl_handler = win_api("kernel32", "SetConsoleCtrlHandler", wintypes.BOOL, ctypes.c_void_p, wintypes.BOOL)
    send_event = win_api("kernel32", "GenerateConsoleCtrlEvent", wintypes.BOOL, wintypes.DWORD, wintypes.DWORD)
    if not free_console() or not alloc_console() or not ctrl_handler(None, False):
        raise OSError("ISOLATED_CONSOLE_UNAVAILABLE")
    window = get_window()
    if window:
        show_window(window, 0)
    return ctrl_handler, send_event


def control_line(fd):
    # A Java child can exit while its daemon waits for a stop request. A raw
    # descriptor read holds no BufferedReader lock during Python finalization.
    line = bytearray()
    for _ in range(64):
        char = os.read(fd, 1)
        if not char:
            break
        line.extend(char)
        if char == b"\n":
            break
    return bytes(line)


def run_child(arguments):
    kind, *command = arguments
    control_fd = sys.stdin.fileno()
    if (kind not in {"java", "plain"} or not command
            or control_line(control_fd) != b"QF_STACK_RELEASE_PRIVATE_JOB\n"):
        return 2
    if kind == "java":
        ignore_ctrl_c, send_ctrl_c = private_console()
    child = subprocess.Popen(command, stdin=subprocess.DEVNULL)
    print(f"@STACK_CHILD {child.pid}", flush=True)
    if kind == "java":
        if not ignore_ctrl_c(None, True):
            raise OSError("SUPERVISOR_CONSOLE_HANDLER_FAILED")

        def stop_signal():
            if control_line(control_fd) == b"QF_STACK_STOP_JAVA\n" and child.poll() is None:
                # Both processes are attached to the fresh private console.
                # Other apps and Codex do not share it.
                send_ctrl_c(0, 0)

        threading.Thread(target=stop_signal, daemon=True).start()
    return child.wait()


class ProbeHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        valid = (self.path == "/__driver_tls_probe"
                 and self.headers.get_all("Host") == [f"127.0.0.1:{self.server.server_port}"])
        self.send_response(200 if valid else 404)
        self.send_header("Content-Length", "0")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()

    def log_message(self, *_):
        pass


class ProbeServer(HTTPServer):
    allow_reuse_address = False
    timeout = .2

    def server_bind(self):
        self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()

    def get_request(self):
        raw, address = super().get_request()
        try:
            raw.settimeout(2)
            return self.context.wrap_socket(raw, server_side=True), address
        except BaseException:
            raw.close()
            raise

    def handle_error(self, *_):
        pass


def browser_negative_probe(run, seconds, port):
    port = int(port)
    if not 49152 <= port <= 65535:
        raise ValueError("BROWSER_NEGATIVE_PORT")
    run = Path(run).resolve(strict=True)
    seconds = int(seconds)
    if not 1 <= seconds <= 3600 or not (run / "negative-probe.enable").is_file():
        return 2
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(run / "negative-leaf.pem", run / "negative-leaf-key.pem")
    with ProbeServer(("127.0.0.1", port), ProbeHandler, bind_and_activate=False) as server:
        server.context = context
        server.server_bind()
        server.server_activate()
        print("STACK_NEGATIVE_TLS_READY", flush=True)
        end = time.monotonic() + seconds
        while time.monotonic() < end and not (run / "negative-probe.stop").exists():
            server.handle_request()
    return 0


if __name__ == "__main__":
    try:
        if sys.argv[1:2] == ["--owned-child"]:
            raise SystemExit(run_child(sys.argv[2:]))
        if sys.argv[1:2] == ["--internal-negative-probe"] and len(sys.argv) == 5:
            raise SystemExit(browser_negative_probe(*sys.argv[2:]))
        raise SystemExit(2)
    except Exception as failure:
        print("@STACK_HELPER_ERROR " + type(failure).__name__, flush=True)
        raise SystemExit(2) from None
