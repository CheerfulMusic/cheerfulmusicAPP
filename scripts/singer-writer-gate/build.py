#!/usr/bin/env python3
"""Reproduce the installed writer classes before building an exact, checksum-pinned schema transition."""
import argparse
import difflib
import hashlib
import json
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from release_gate import inspect_artifact, us_release_history, us_history_digest, us_v84_history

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
V86_SOURCE = 'b67bb3aef8a48693a832478b9e6e1f29e9e2555f0aec1a1be0eae62d9790061c'
# The Windows archive reproduces all four registered V86 classes byte-for-byte as well.
V86_SOURCES = frozenset((V86_SOURCE, '91e677f4fa359b5fc388343fa509a07c2e73de19a0d541373101a6de79758397'))
V86_REGISTERED = {
    **REGISTERED,
    CORE: '4caa10eb24d35ce6e7ced911ef5508377b385abc0831541562cf5632312b45d5',
    'FinalWriterJdbcGate$Candidate.class': 'd903c3098b3a0807bb9d607fc73bd0c46fec4846e5cfd240199d9fa012bd950b',
    'FinalWriterJdbcGate$CreditCheck.class': '56733bf17856b5fe5059e65d13a9249a49ba1a05f09bd41b5b39f2f6e07d61c5',
    'FinalWriterJdbcGate$Guard.class': 'ba9ebd250273a1e2ca79e2703be1401210908e3b15261e8a53435229bf833bff',
}
V87_REGISTERED = {**V86_REGISTERED, CORE: '6b32ded88195798c9eb68bc6fbefd907af90e7a1892852fc53f663abe5c156f8'}
V91_REGISTERED = {**V86_REGISTERED, CORE: '2fd00ff7d9e3b1a769d15aeff0d42fbedc4126fd1032f8646f5badcb4ca28b25'}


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


def patch_v86_source(text, history, *, baseline=86):
    target = len(history)
    if ((baseline, target) not in ((86, 87), (87, 91), (91, 93))
            or [r['version'] for r in history] != [str(i) for i in range(1, target + 1)]):
        raise ValueError('A writer transition requires a supported baseline and the complete canonical history')
    original = ('                try(ResultSet r=s.executeQuery("SELECT version,success FROM flyway_schema_history '
                'WHERE version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1")) {\n\n'
                '                    require(r.next() && "86".equals(r.getString(1)) && r.getBoolean(2),"UNEXPECTED_FLYWAY_VERSION");\n\n'
                '                }')
    if text.count(original) != 1:
        raise ValueError('The reproduced V86 source does not contain its registered schema check')
    patched = text.replace(original, '                checkReleaseHistory(s);').rstrip()
    if not patched.endswith('}'):
        raise ValueError('Missing class body')
    method = '''
    static void checkReleaseHistory(Statement statement) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        int count = 0;
        try (ResultSet row = statement.executeQuery("SELECT version,script,checksum,type,success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")) {
            while (row.next()) {
                count++;
                require(count <= 87 && Integer.toString(count).equals(row.getString(1)) && row.getBoolean(5), "UNEXPECTED_FLYWAY_VERSION");
                String line = count + "\\t" + row.getString(2) + "\\t" + row.getString(3) + "\\t" + row.getString(4) + "\\t1\\n";
                digest.update(line.getBytes(StandardCharsets.UTF_8));
            }
        }
        String actual = HexFormat.of().formatHex(digest.digest());
        require((count == 86 && actual.equals("BASELINE")) || (count == 87 && actual.equals("TARGET")), "UNEXPECTED_FLYWAY_VERSION");
    }
'''
    method = method.replace('count <= 87', f'count <= {target}').replace('count == 87', f'count == {target}').replace('count == 86', f'count == {baseline}')
    return patched[:-1] + method.replace('BASELINE', us_history_digest(history[:baseline])).replace('TARGET', us_history_digest(history)) + '}\n'


def build(javac, source, jar, out):
    original = source.read_bytes()
    source_hash = digest(original)
    if source_hash not in V86_SOURCES | {SOURCE_HASH} or source.name != "FinalWriterJdbcGate.java":
        raise ValueError("Expected the verified V78 or V86 guard source")
    if out.exists() and any(out.iterdir()):
        raise ValueError("Use an empty output directory")
    artifact = inspect_artifact(jar)
    text = original.decode().replace("\r\n", "\n").replace("\r", "\n")
    if source_hash in V86_SOURCES:
        rows = us_release_history(jar, artifact, first_version=1)
        target = rows[-1]['version']
        if target == '93':
            baseline = '91'
            baseline_text = patch_v86_source(text, rows[:91], baseline=87)
            patched = patch_v86_source(text, rows, baseline=91)
            registry = V91_REGISTERED
        elif target == '91':
            baseline = '87'
            # Recover the exact registered V87 source from the trusted V86 template, then reproduce its classes.
            baseline_text = patch_v86_source(text, rows[:87])
            patched = patch_v86_source(text, rows, baseline=87)
            registry = V87_REGISTERED
        else:
            baseline = '86'
            baseline_text = text
            patched = patch_v86_source(text, rows)
            registry = V86_REGISTERED
        history = rows[77:]
        extra = {'baselineHistorySha256': us_history_digest(rows[:int(baseline)]), 'targetHistorySha256': us_history_digest(rows)}
    else:
        baseline, target = '78', '84'
        history = us_v84_history(jar, artifact)
        if history[0]['script'] != 'V78__paypal_direct_memberships.sql' or history[0]['checksum'] != 413994186 or text.count(BEFORE_78) != 1:
            raise ValueError('Candidate package or source does not match the original V78 guard')
        patched = text.replace(BEFORE_78, transition_check(history) + BEFORE_78)
        extra = {}
        baseline_text = text
        registry = REGISTERED
    registered_classes = {k:v for k,v in registry.items() if k.endswith(".class")}
    out.mkdir(exist_ok=True, parents=True)
    with tempfile.TemporaryDirectory(dir=out) as tmpdir:
        tmp = Path(tmpdir)
        template_classes = V86_REGISTERED if source_hash in V86_SOURCES else REGISTERED
        if compile_classes(javac, source, tmp/"original") != {k:v for k,v in template_classes.items() if k.endswith('.class')}:
            raise ValueError("Compiler failed to reproduce production guard classes byte-for-byte")
        if baseline_text != text:
            baseline_source = tmp / 'baseline-source'
            baseline_source.mkdir()
            baseline_source = baseline_source / source.name
            baseline_source.write_bytes(baseline_text.encode())
            if compile_classes(javac, baseline_source, tmp/'baseline') != registered_classes:
                raise ValueError(f'Compiler failed to reproduce the registered V{baseline} guard classes')
        replacement = tmp/source.name
        replacement.write_bytes((patched if source_hash in V86_SOURCES else patched.replace("\n","\r\n")).encode())
        rebuilt = compile_classes(javac, replacement, tmp/"candidate")
        if set(rebuilt) != set(registered_classes) or {k for k in rebuilt if rebuilt[k] != registered_classes[k]} != {CORE}:
            raise ValueError("Only the main guard class may change")
        for name in rebuilt:
            (out/name).write_bytes((tmp/"candidate"/name).read_bytes())
    manifest = dict(registry)
    manifest[CORE] = rebuilt[CORE]
    (out/"jdbc-artifacts.json").write_bytes((json.dumps(manifest, sort_keys=True, indent=2) + "\n").encode('utf-8'))
    patch = difflib.unified_diff(baseline_text.splitlines(True), patched.splitlines(True),
                                  fromfile="current/FinalWriterJdbcGate.java", tofile="candidate/FinalWriterJdbcGate.java")
    patch_path = out / f'v{target}-transition.patch'
    patch_path.write_bytes("".join(patch).encode('utf-8'))
    record = {"baselineSourceSha256": digest(baseline_text.encode()) if baseline_text != text else source_hash,
              "templateSourceSha256": source_hash, "reproducedProductionClasses": registered_classes,
              "sourceCommit": artifact['sourceCommit'], "candidateJarSha256": artifact['jarSha256'],
              "baselineVersion": baseline, "targetVersion": target, "history": history, **extra,
              "newGuardSha256": rebuilt[CORE], "manifestSha256": digest((out/"jdbc-artifacts.json").read_bytes()),
              "patchSha256": digest(patch_path.read_bytes()),
              "compiler": subprocess.check_output([str(javac),"-version"],text=True).strip()}
    (out/"build.json").write_bytes((json.dumps(record, indent=2) + "\n").encode('utf-8'))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--javac", type=Path, required=True)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    build(args.javac.resolve(strict=True), args.source.resolve(strict=True), args.jar.resolve(strict=True), args.out.resolve())
