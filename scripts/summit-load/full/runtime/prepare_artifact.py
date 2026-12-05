"""Prepare pinned, separate Java fixtures from one JAR without starting a service."""

import argparse
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import zipfile

import stack_runner as stack

PROBE = "com/qingfeng/music/server/security/ActualRedisLoginProbe.java"
SOURCES = {
    "media-fixture": "assembly/SummitLoopbackMediaFixture.java",
    "redis-storage": "redis/enhanced13/" + PROBE,
    "redis-auth11": "redis/auth11/" + PROBE,
}


def extract_archive(jar, unpacked, commit):
    with zipfile.ZipFile(jar) as archive:
        marker = "BOOT-INF/classes/release-commit.txt"
        stack.require(archive.namelist().count(marker) == 1
                      and archive.read(marker).decode("ascii").strip() == commit, "JAR_COMMIT_MISMATCH")
        selected = set()
        for entry in archive.infolist():
            name = PurePosixPath(entry.filename)
            if entry.is_dir() or not entry.filename.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                continue
            stack.require(not name.is_absolute() and ".." not in name.parts and "\\" not in entry.filename
                          and ":" not in entry.filename and entry.filename.casefold() not in selected,
                          "INVALID_JAR_ENTRY")
            selected.add(entry.filename.casefold())
            destination = unpacked.joinpath(*name.parts)
            destination.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(entry) as source, destination.open("xb") as output:
                shutil.copyfileobj(source, output)


def prepare(args):
    stack.require(re.fullmatch(r"[0-9a-f]{40}", args.commit) is not None, "EXPECTED_COMMIT_REQUIRED")
    jar = stack.pinned({"path": str(args.jar), "sha256": args.jar_sha256})
    pins = stack.source_inventory({"path": str(stack.SOURCE_INVENTORY), "sha256": args.source_pins_sha256})
    output_parent = stack.plain(args.output.parent, directory=True)
    output = output_parent / args.output.name
    stack.require(output == args.output, "CANONICAL_OUTPUT_PATH_REQUIRED")
    java_bin = stack.plain(args.java_bin, directory=True)
    javac = stack.plain(java_bin / ("javac.exe" if os.name == "nt" else "javac"))
    if shutil.disk_usage(output_parent).free < 1024 ** 3:
        raise stack.StackFailure("DISK_FLOOR")
    output.mkdir(mode=0o700)
    unpacked = output / "unpacked"
    extract_archive(jar, unpacked, args.commit)
    classpath = os.pathsep.join(str(unpacked / suffix) for suffix in ("BOOT-INF/classes", "BOOT-INF/lib/*"))
    compiled = {}
    for label, relative in SOURCES.items():
        source = stack.BUNDLE / relative
        content = stack.verified_bytes(source, pins[relative])
        staged = output / label / "source" / source.name
        staged.parent.mkdir(parents=True)
        staged.write_bytes(content)
        classes = output / label / "classes"
        classes.mkdir()
        subprocess.run([str(javac), "-encoding", "UTF-8", "-cp", classpath, "-d", str(classes), str(staged)],
                       cwd=output, check=True, timeout=120)
        compiled[label] = {"directory": str(classes), "sourceSha256": pins[relative],
                           "classes": {file.relative_to(classes).as_posix(): stack.file_sha(file)
                                       for file in sorted(classes.rglob("*.class"))}}
        stack.require(compiled[label]["classes"], "MISSING_COMPILED_FIXTURE")
    path = output / "COMPILE-RECEIPT.json"
    stack.write_json(path, {"format": "qf-final-runtime-compile-v1", "status": "COMPILE_PASS_RUNTIME_NOT_STARTED",
                           "candidateCommit": args.commit, "finalJar": str(jar), "finalJarSha256": args.jar_sha256,
                           "unpacked": str(unpacked), "compiled": compiled})
    print(f"Compile receipt {path} SHA-256 {stack.file_sha(path)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--jar-sha256", required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--source-pins-sha256", required=True)
    parser.add_argument("--java-bin", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True, help="New directory in the approved build workspace")
    try:
        prepare(parser.parse_args())
    except (OSError, ValueError, stack.StackFailure, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        parser.exit(2, f"Artifact preparation failed: {type(error).__name__}\n")


if __name__ == "__main__":
    sys.exit(main())
