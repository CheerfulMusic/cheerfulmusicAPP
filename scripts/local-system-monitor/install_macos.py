"""Install the local monitor alongside an existing, user-owned summit collector."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import plistlib
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from urllib.request import ProxyHandler, build_opener

LABEL = "com.cheerfulmusic.local-system-monitor"
PORT = 15177
CODE = ("server.py", "snapshot.py", "business.py", "edge.py", "evidence.py")
RECEIPTS = {
    "capacity-B.json", "counts-A.json", "balance-receipt.json", "signup-A.json", "signup-B.json",
    "payment_watch_dec09-A.json", "payment_watch_pointer-A.json", "alb-snapshot.json", "media-receipt.json",
}


def atomic(path, data, mode=0o600):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as f:
        temp = Path(f.name)
        try:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
            os.chmod(temp, mode)
            os.replace(temp, path)
        finally:
            temp.unlink(missing_ok=True)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def install(args):
    if sys.platform != "darwin":
        raise SystemExit("此安装入口需要 macOS 用户 launchd。")
    os.umask(0o077)
    collector, observer = args.collector.resolve(), args.redis_observer.resolve()
    if not all((collector / name).is_file() for name in ("read.py", "live.py", "workbench")):
        raise SystemExit("请指定既有峰会采集器目录。")
    if not (observer / "scheduled-last.json").is_file():
        raise SystemExit("缺少既有 Redis 探针回执。")
    dist = args.dist.resolve()
    if not (dist / "system-monitor.html").is_file() or not (dist / "assets").is_dir():
        raise SystemExit("请先构建 local-monitor 模式的管理后台。")
    src = Path(__file__).resolve().parent
    home = Path.home()
    runtime = home / "Library/Application Support/CheerfulMusic/local-system-monitor"
    job = home / "Library/LaunchAgents" / (LABEL + ".plist")
    domain = f"gui/{os.getuid()}"
    target = domain + "/" + LABEL
    if job.exists() or runtime.exists() or subprocess.run(
            ["/bin/launchctl", "print", target], capture_output=True).returncode == 0:
        raise SystemExit("发现已有本机监控安装；为保留在运行的采集，本次未覆盖。")
    with socket.socket() as check:
        check.bind(("127.0.0.1", PORT))
    receipts = {}
    for path in args.receipt:
        if path.name not in RECEIPTS or path.name in receipts:
            raise ValueError("未知或重复的核验回执文件名")
        data = path.read_bytes()
        if len(data) > 262144 or not isinstance(json.loads(data), dict):
            raise ValueError("无效的核验回执")
        receipts[path.name] = data
    live_path = collector / "live.py"
    old = live_path.read_bytes()
    probe = (src / "auth_metrics.py").read_bytes() + b"\n" + (src / "live.py").read_bytes()
    compile(probe, "live.py", "exec")
    for filename in CODE:
        compile((src / filename).read_bytes(), filename, "exec")
    config = {"collector": str(collector), "redisObserver": str(observer)}
    launcher = {"Label": LABEL, "ProgramArguments": ["/usr/bin/python3", "-B", str(runtime / "server.py")],
                "WorkingDirectory": str(runtime), "RunAtLoad": True, "KeepAlive": True,
                "ThrottleInterval": 10, "StandardErrorPath": str(runtime / "monitor.err")}
    runtime.mkdir(mode=0o700)
    loaded = installed_job = replaced = False
    try:
        for filename in CODE:
            shutil.copyfile(src / filename, runtime / filename)
        shutil.copytree(dist, runtime / "site")
        (runtime / "receipts").mkdir()
        for name, data in receipts.items():
            atomic(runtime / "receipts" / name, data)
        atomic(runtime / "config.json", json.dumps(config).encode())
        atomic(runtime / "previous-live.py", old)
        if live_path.read_bytes() != old:
            raise RuntimeError("本机采集脚本已被其他任务更新")
        atomic(live_path, probe)
        replaced = True
        job.parent.mkdir(exist_ok=True)
        with job.open("xb") as out:
            installed_job = True
            plistlib.dump(launcher, out)
        subprocess.run(["/bin/launchctl", "bootstrap", domain, str(job)], check=True)
        loaded = True
        client = build_opener(ProxyHandler({}))
        for _ in range(30):
            try:
                with client.open(f"http://127.0.0.1:{PORT}/local-monitor/snapshot", timeout=2) as reply:
                    snap = json.load(reply)
                if len(snap["sections"]) == 5:
                    break
            except (OSError, ValueError, KeyError):
                pass
            time.sleep(0.5)
        else:
            raise RuntimeError("本机监控启动检查未通过")
    except BaseException:
        if loaded:
            subprocess.run(["/bin/launchctl", "bootout", target], capture_output=True)
        if installed_job:
            job.unlink(missing_ok=True)
        if replaced and live_path.read_bytes() == probe:
            atomic(live_path, old)
        # Preserve diagnostics and the original probe for review.
        runtime.rename(runtime.with_name(runtime.name + ".failed-" + str(time.time_ns())))
        raise
    print(json.dumps({"address": f"http://127.0.0.1:{PORT}/system-monitor", "label": LABEL,
                      "previousProbeSha256": digest(old), "probeSha256": digest(probe)}, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--collector", required=True, type=Path)
    parser.add_argument("--redis-observer", required=True, type=Path)
    parser.add_argument("--dist", required=True, type=Path)
    parser.add_argument("--receipt", type=Path, action="append", default=[])
    install(parser.parse_args())
