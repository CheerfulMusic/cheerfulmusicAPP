import contextlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

SPEC = importlib.util.spec_from_file_location("jar_scan", Path(__file__).with_name("scan-jar-dependencies.py"))
scan = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(scan)


def archive(entries):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w") as jar:
        for name, content in entries.items():
            jar.writestr(name, content)
    return data.getvalue()


class JarDependencyScanTest(unittest.TestCase):
    def setUp(self):
        self.tmp = self.enterContext(tempfile.TemporaryDirectory())
        self.root = Path(self.tmp)
        self.repo = self.root / "repository"
        self.repo.mkdir()
        self.jar = self.root / "app.jar"
        self.report = self.root / "report.json"
        self.library = {"group": "example", "artifact": "library", "version": "1"}

    def execute(self, raw, responses):
        self.jar.write_bytes(archive({"BOOT-INF/lib/library-1.jar": raw}))
        with patch.object(scan, "read_json", side_effect=responses), \
                patch("sys.argv", ["scan", str(self.jar), "--maven-repository", str(self.repo),
                                   "--json", str(self.report)]), contextlib.redirect_stdout(io.StringIO()):
            code = scan.main()
        return code, json.loads(self.report.read_text())

    def metadata_jar(self):
        return archive({"META-INF/maven/example/library/pom.properties":
                        "groupId=example\nartifactId=library\nversion=1\n"})

    def test_cache_identifies_missing_metadata_only_when_bytes_match(self):
        raw = archive({"Example.class": b"actual library"})
        cached = self.repo / "example/library/1/library-1.jar"
        cached.parent.mkdir(parents=True)
        cached.write_bytes(raw)
        code, report = self.execute(raw, [{"results": [{}]}])
        self.assertEqual(code, 0)
        self.assertEqual(report["unidentified"], [])
        cached.write_bytes(archive({"Example.class": b"different bytes"}))
        code, report = self.execute(raw, [])
        self.assertEqual(code, 2)
        self.assertEqual(len(report["unidentified"]), 1)

    def test_boot_jarmode_is_identified_from_loader_tools_bytes(self):
        raw = archive({"Tools.class": b"jarmode"})
        loader = self.repo / "org/springframework/boot/spring-boot-loader-tools/4.1.2/loader.jar"
        loader.parent.mkdir(parents=True)
        loader.write_bytes(archive({"META-INF/jarmode/spring-boot-jarmode-tools.jar": raw}))
        self.jar.write_bytes(archive({"BOOT-INF/lib/spring-boot-jarmode-tools-4.1.2.jar": raw}))
        library = scan.collect_libraries(self.jar, self.repo)[0]
        self.assertEqual((library["group"], library["artifact"], library["version"]),
                         ("org.springframework.boot", "spring-boot-jarmode-tools", "4.1.2"))

    def test_batch_ids_are_resolved_to_severity_and_fail_for_critical_advisory(self):
        code, report = self.execute(self.metadata_jar(), [
            {"results": [{"vulns": [{"id": "GHSA-fixture", "modified": "2026-12-04"}]}]},
            {"id": "GHSA-fixture", "summary": "Verified advisory",
             "database_specific": {"severity": "CRITICAL"}},
        ])
        self.assertEqual(code, 1)
        self.assertEqual(report["severity"]["CRITICAL"], 1)
        self.assertEqual(report["findings"][0]["advisories"][0]["summary"], "Verified advisory")

    def test_unknown_cvss_vector_is_reported_as_incomplete(self):
        code, report = self.execute(self.metadata_jar(), [
            {"results": [{"vulns": [{"id": "fixture"}]}]},
            {"id": "fixture", "severity": [{"type": "CVSS_V3", "score": "CVSS:3.1/AV:N/AC:L"}]},
        ])
        self.assertEqual(code, 2)
        self.assertEqual(report["severity"]["UNKNOWN"], 1)

    def test_pagination_fetches_every_advisory_once(self):
        with patch.object(scan, "read_json", side_effect=[
            {"results": [{"vulns": [{"id": "one"}], "next_page_token": "page2"}]},
            {"id": "one", "database_specific": {"severity": "HIGH"}},
            {"results": [{"vulns": [{"id": "one"}, {"id": "two"}]}]},
            {"id": "two", "database_specific": {"severity": "LOW"}},
        ]) as read:
            result = scan.query_osv([self.library])
        self.assertEqual([x["id"] for x in result["example:library:1"]], ["one", "two"])
        self.assertEqual(read.call_args_list[2].args[1]["queries"][0]["page_token"], "page2")
        self.assertEqual(read.call_count, 4)

    def test_incomplete_batch_and_repeated_page_fail(self):
        with patch.object(scan, "read_json", return_value={"results": []}):
            with self.assertRaisesRegex(ValueError, "incomplete batch"):
                scan.query_osv([self.library])
        with patch.object(scan, "read_json", return_value={"results": [{"next_page_token": "repeat"}]}):
            with self.assertRaisesRegex(ValueError, "repeated"):
                scan.query_osv([self.library])

    def test_empty_artifact_cannot_pass(self):
        self.jar.write_bytes(archive({}))
        with patch("sys.argv", ["scan", str(self.jar)]):
            with self.assertRaisesRegex(ValueError, "No bundled libraries"):
                scan.main()


if __name__ == "__main__":
    unittest.main()
