#!/usr/bin/env python3
"""Build the historical V78/V84 transition. V86 windows use the observed, registered V86 guard."""
import argparse
import difflib
import hashlib
import json
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from release_gate import inspect_artifact, us_v84_history

SOURCE_HASH = "23f7a7ddfce170dc5c1ecd0b0c99b6e6538fbf38b87446efe31609484e0fc820"
CORE = "FinalWriterJdbcGate.class"
REGISTERED = {
    CORE: "c28fa43c0e717ac313a2a8a416713299dcf244d98e7a703e4b4811fc78c966cf",
    "FinalWriterJdbcGate$Candidate.class": "b47685c989d228cadd4f7b0c2e8af1e02039124795dc289f893d5094e8c6baac",
    "FinalWriterJdbcGate$CreditCheck.class": "a20e11198c888223293cbf478c32f8394a5b172c9814ed94241f2778cdef4052",
    "FinalWriterJdbcGate$Guard.class": "513bcdd6524f1fa0fa086dffd2dfcc292753f5dc57f36ceef1feef0f902e4a48",
    "credit-checks-a107.tsv": "4cab869cda3cd572fb9958326721a64b0cf63616d2ee4fa42225fdd921671961",
    "mysql-connector-j-9.7.0.jar": "0353648eaa1c91e0f4020c959abf756bc866ffd583df22ae6b6f6e0cbd43eb44",
}
BEFORE_78 = '            if ("78".equals(r.getString(1))) {'


def transition_check(history):
    if [row['version'] for row in history] != [str(n) for n in range(78, 85)]:
        raise ValueError('Only the canonical V78 to V84 history can be used for this historical transition')
    checks = ['            if ("84".equals(r.getString(1))) {']
    for index, row in enumerate(reversed(history[1:])):
        advance = 'r.next() && ' if index else ''
        checks.append(f'                require({advance}exactMigration(r,"{row["version"]}","{row["script"]}",{row["checksum"]}),'
                      '"UNEXPECTED_FLYWAY_VERSION");')
    checks.extend(['                require(r.next() && "78".equals(r.getString(1)),"UNEXPECTED_FLYWAY_VERSION");',
                   '            }', ''])
    return '\n'.join(checks)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def compile_classes(javac, source, folder):
    folder.mkdir()
    subprocess.run([str(javac), "--release", "17", "-d", str(folder), str(source)], check=True)
    return {p.name: digest(p.read_bytes()) for p in folder.glob("*.class")}


def build(javac, source, jar, out):
    original = source.read_bytes()
    if digest(original) != SOURCE_HASH or source.name != "FinalWriterJdbcGate.java":
        raise ValueError("Expected the verified V78 guard source")
    if out.exists() and any(out.iterdir()):
        raise ValueError("Use an empty output directory")
    artifact = inspect_artifact(jar)
    history = us_v84_history(jar, artifact)
    if history[0]['script'] != 'V78__paypal_direct_memberships.sql' or history[0]['checksum'] != 413994186:
        raise ValueError('Candidate package does not match the original guard at V78')
    text = original.decode().replace("\r\n", "\n")
    if text.count(BEFORE_78) != 1:
        raise ValueError("Unexpected V78 history check")
    patched = text.replace(BEFORE_78, transition_check(history) + BEFORE_78)
    registered_classes = {k:v for k,v in REGISTERED.items() if k.endswith(".class")}
    out.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(dir=out) as tmpdir:
        tmp = Path(tmpdir)
        if compile_classes(javac, source, tmp/"original") != registered_classes:
            raise ValueError("Compiler failed to reproduce production guard classes byte-for-byte")
        replacement = tmp/source.name
        replacement.write_bytes(patched.replace("\n","\r\n").encode())
        rebuilt = compile_classes(javac, replacement, tmp/"candidate")
        if set(rebuilt) != set(registered_classes) or {k for k in rebuilt if rebuilt[k] != registered_classes[k]} != {CORE}:
            raise ValueError("Only the main guard class may change")
        (out/CORE).write_bytes((tmp/"candidate"/CORE).read_bytes())
    manifest = dict(REGISTERED)
    manifest[CORE] = rebuilt[CORE]
    (out/"jdbc-artifacts.json").write_text(json.dumps(manifest, sort_keys=True, indent=2) + "\n")
    patch = difflib.unified_diff(text.splitlines(True), patched.splitlines(True),
                                  fromfile="current/FinalWriterJdbcGate.java", tofile="candidate/FinalWriterJdbcGate.java")
    (out/"v84-transition.patch").write_text("".join(patch))
    record = {"baselineSourceSha256": SOURCE_HASH, "reproducedProductionClasses": registered_classes,
              "sourceCommit": artifact['sourceCommit'], "candidateJarSha256": artifact['jarSha256'],
              "baselineVersion": "78", "targetVersion": "84", "history": history,
              "newGuardSha256": rebuilt[CORE], "manifestSha256": digest((out/"jdbc-artifacts.json").read_bytes()),
              "patchSha256": digest((out/"v84-transition.patch").read_bytes()),
              "compiler": subprocess.check_output([str(javac),"-version"],text=True).strip()}
    (out/"build.json").write_text(json.dumps(record, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--javac", type=Path, required=True)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    build(args.javac.resolve(strict=True), args.source.resolve(strict=True), args.jar.resolve(strict=True), args.out.resolve())
