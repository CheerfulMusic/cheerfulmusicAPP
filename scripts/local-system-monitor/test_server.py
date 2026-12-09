import http.client
from http.server import ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
import threading
import unittest
from unittest.mock import patch

import server


class ServerTests(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        root = Path(directory.name)
        self.monitor = server.Monitor(root, {"collector":root,"redisObserver":root})
        self.http = ThreadingHTTPServer(("127.0.0.1",0), server.Handler)
        self.http.monitor = self.monitor
        self.http.static = root
        self.thread = threading.Thread(target=self.http.serve_forever, kwargs={"poll_interval":0.01}, daemon=True)
        self.thread.start()
        self.addCleanup(self.stop_http)

    def stop_http(self):
        self.http.shutdown()
        self.thread.join(timeout=2)
        self.http.server_close()

    def request(self, method="GET", headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.http.server_port, timeout=3)
        try:
            conn.request(method, "/local-monitor/snapshot", headers=headers or {})
            response = conn.getresponse()
            return response.status, response.read(), response.headers
        finally:
            conn.close()

    def test_same_origin_owner_reads_only_cached_bytes(self):
        expected = self.monitor.snapshot
        with patch.object(server, "same_user", return_value=True), \
             patch.object(self.monitor, "update") as update, \
             patch.object(self.monitor.view, "read") as read, \
             patch.object(server, "refresh_edge") as refresh:
            for _ in range(3):
                status, body, headers = self.request(headers={"Origin":f"http://127.0.0.1:{self.http.server_port}"})
                self.assertEqual((status,body),(200,expected))
                self.assertEqual(headers["Cache-Control"], "no-store")
            status, body, headers = self.request("HEAD")
            self.assertEqual((status,body),(200,b""))
            self.assertEqual(int(headers["Content-Length"]),len(expected))
            update.assert_not_called()
            read.assert_not_called()
            refresh.assert_not_called()

    def test_api_denies_foreign_origin_host_nonowner_and_writes(self):
        with patch.object(server, "same_user", return_value=True):
            for headers in ({"Origin":"https://outside.example"}, {"Sec-Fetch-Site":"cross-site"},
                            {"Host":"outside.example"}):
                self.assertEqual(self.request(headers=headers)[:2], (403,b""))
            for method in ("POST","PUT","PATCH","DELETE","OPTIONS"):
                self.assertEqual(self.request(method)[:2], (405,b""))
        with patch.object(server, "same_user", return_value=False):
            self.assertEqual(self.request()[:2], (403,b""))

    def test_owner_check_requires_client_end_and_fails_closed(self):
        client = ("127.0.0.1",59000)
        with patch.object(server.subprocess, "run") as run:
            run.return_value.stdout = "n127.0.0.1:15177->127.0.0.1:59000\n"
            self.assertFalse(server.same_user(client,15177))
            run.return_value.stdout = "n127.0.0.1:59000->127.0.0.1:15177\n"
            self.assertTrue(server.same_user(client,15177))
            run.side_effect = OSError()
            self.assertFalse(server.same_user(client,15177))

    def test_launchd_handoff_waits_and_never_overlaps_a_running_dispatch(self):
        with patch.object(server, "legacy_owns_collection") as owns, \
             patch.object(server.time, "monotonic") as now, \
             patch.object(server.subprocess, "Popen") as start, \
             patch.object(server, "refresh_edge", return_value={}):
            now.return_value = 100
            owns.return_value = True
            self.monitor.update()
            owns.return_value = False
            now.return_value = 110
            self.monitor.update()
            start.assert_not_called()
            now.return_value = 130
            start.return_value.poll.return_value = None
            self.monitor.update()
            self.monitor.update()
            start.assert_called_once()
