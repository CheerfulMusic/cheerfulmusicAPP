import unittest
from unittest.mock import patch
import edge


class EdgeTests(unittest.TestCase):
    def test_rate_limit(self):
        with patch.object(edge, "_last", float("-inf")), patch.object(edge, "cdn_health", return_value={}) as probe, patch.object(edge, "alb_data_health", return_value={}):
            edge.refresh_edge(None)
            edge.refresh_edge(None)
            probe.assert_called_once()

    def test_missing_receipt(self):
        with patch.object(edge.Path, "read_text", side_effect=FileNotFoundError):
            self.assertIsNone(edge.alb_health("missing")["healthy"])

    def test_redirect_whitelist(self):
        from urllib.error import HTTPError
        from io import BytesIO
        with patch.object(edge, "build_opener") as fake:
            fake.return_value.open.side_effect = HTTPError(edge.SONG, 302, "", {"Location":"https://elsewhere.invalid/song"}, BytesIO())
            self.assertIsNone(edge.cdn_health()["healthy"])
            self.assertEqual(fake.return_value.open.call_count, 1)

    def test_explicit_fault_and_drained_node(self):
        import json
        for faults, expected in [("{'A'}", False), ("set()", True)]:
            receipt = {"observed": "2020-01-01T00:00:00Z", "snapshot": [{"A": [0,"Available"],"B":[50,"Available"]},faults]}
            with patch.object(edge.Path, "read_text", return_value=json.dumps(receipt)):
                self.assertIs(edge.alb_health("test")["healthy"], expected)
