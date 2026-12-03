"""Locate shared references or verify the production MySQL identity without starting the app."""

import argparse
import json
import re
import shlex
import shutil
import subprocess
import sys
from pathlib import Path


REPO = Path(__file__).resolve().parents[1]
NODES = {
    "A": ("i-0xih5o4svh2jansn78nr", "172.30.192.184", "32d266cb-ee34-11f1-8307-00163e0e799a", "18601", "0"),
    "B": ("i-0xi1umbdz9rv1wxg1wiq", "172.23.40.163", "32c86a76-ee34-11f1-8f76-00163e0e732b", "18602", "1"),
}


def references():
    git_dir = subprocess.check_output(
        ["git", "-C", str(REPO), "rev-parse", "--path-format=absolute", "--git-common-dir"],
        text=True, encoding="utf-8",
    ).strip()
    private = Path(git_dir).parent / ".secrets"
    names = ("production-main.manifest.json", "production-main.local.properties", "local-hot-update.json")
    return {
        "sharedPrivateDirectory": str(private),
        "referenceFilesPresent": {name: (private / name).is_file() for name in names},
        "workbenchExecutable": shutil.which("workbench"),
        "workbenchUserProfilePresent": (Path.home() / ".workbench" / "config.json").is_file(),
        "databaseConnectionTested": False,
    }


def query_command(node):
    root = "/data/qf-singer-final-20261202-" + node.lower()
    # The options file is read on the ECS host only. No credential is passed to the CLI.
    select = (
        "START TRANSACTION READ ONLY; "
        "SELECT CURRENT_USER(),DATABASE(),@@GLOBAL.server_uuid,@@GLOBAL.server_id,"
        "@@GLOBAL.bind_address,@@GLOBAL.port,@@GLOBAL.read_only,@@GLOBAL.super_read_only,"
        "@@GLOBAL.require_secure_transport; ROLLBACK;"
    )
    return shlex.join([
        "env", "LD_LIBRARY_PATH=" + root + "/pkg/usr/lib64/mysql:" + root + "/pkg/usr/lib64",
        root + "/pkg/usr/bin/mysql", "--defaults-file=" + root + "/admin/my.cnf",
        "--protocol=SOCKET", "--socket=" + root + "/run/mysql.sock", "--database=qingfeng_music",
        "--batch", "--skip-column-names", "--skip-reconnect", "--local-infile=0",
        "--connect-timeout=5", "--execute=" + select,
    ])


def check_reply(node, reply, session):
    instance, ip, uuid, server_id, fence = NODES[node]
    if not isinstance(reply, dict):
        raise ValueError("Workbench did not return a command receipt")
    if session is not None and (not session.strip() or reply.get("session_id") != session):
        raise ValueError("Unexpected Workbench session")
    if reply.get("instance_id") != instance:
        raise ValueError("Unexpected ECS instance or Workbench session")
    request = reply.get("request_id", "")
    if not isinstance(request, str) or not re.fullmatch(r"r-[0-9]+", request):
        raise ValueError("Missing Workbench request ID")
    code = reply.get("exit_code")
    if type(code) is not int or code != 0:
        raise ValueError(f"{request}: remote MySQL client failed; check the socket and protected option file")
    expected = ["root@localhost", "qingfeng_music", uuid, server_id, ip, "3306", fence, fence, "1"]
    output = reply.get("stdout")
    if isinstance(output, str) and output.endswith("\n"):
        output = output[:-2] if output.endswith("\r\n") else output[:-1]
    if not isinstance(output, str) or output.split("\t") != expected:
        raise ValueError(f"{request}: missing or mismatched database identity, role, binding or TLS requirement")
    return dict(node=node, instance=instance, request=request, database=expected[1], uuid=uuid,
                serverId=server_id, address=ip, port=3306, readOnly=int(fence),
                superReadOnly=int(fence), transport="server-local Unix socket")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=["refs", "A", "B"])
    parser.add_argument("--session-id", help="use this chat's own Workbench session")
    args = parser.parse_args()
    if args.session_id is not None and (args.target == "refs" or not args.session_id.strip()):
        parser.error("--session-id requires a nonempty session ID and an A or B target")
    if args.target == "refs":
        return references()
    cli = shutil.which("workbench")
    if not cli:
        raise ValueError("Workbench CLI is missing from PATH")
    command = [cli, "exec", "--profile", "default", "--region", "us-east-1", "--instance-id", NODES[args.target][0],
               "--user-name", "root", "--timeout", "20", "--output", "json"]
    if args.session_id:
        command += ["--session-id", args.session_id]
    result = subprocess.run(command + ["--command", query_command(args.target)],
                            capture_output=True, timeout=40)
    if result.returncode:
        # Report only recognized diagnostics. The raw CLI response can contain private metadata.
        error = (result.stderr + result.stdout).decode("utf-8", errors="replace").lower()
        known = ("permission denied", "access denied", "expired", "not logged in", "closed",
                 "timed out", "timeout", "credential", "no such file", "can't connect")
        reason = next((word for word in known if word in error), "check the Workbench profile or session")
        raise ValueError(f"Workbench exit {result.returncode}: {reason}")
    return check_reply(args.target, json.loads(result.stdout.decode("utf-8-sig")), args.session_id)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    try:
        print(json.dumps(main(), ensure_ascii=False, indent=2))
    except (OSError, subprocess.SubprocessError, ValueError) as error:
        sys.exit(str(error))
