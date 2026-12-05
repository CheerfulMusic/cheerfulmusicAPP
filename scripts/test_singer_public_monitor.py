import json
import unittest
from unittest.mock import MagicMock, patch

from singer_public_monitor import probe


class PublicMonitorTest(unittest.TestCase):
    url = 'https://cheerfulmusic.com/api/public/invite/status'

    def observe(self, body, *, url=None, status=200):
        response = MagicMock()
        response.__enter__.return_value = response
        response.status = status
        response.geturl.return_value = url or self.url
        response.read.return_value = body
        with patch('singer_public_monitor.urlopen', return_value=response):
            return probe(self.url)

    def test_old_and_open_anonymous_entry_contracts(self):
        self.assertEqual(self.observe(b'{"enabled":true,"admitted":false}'), (True, 'invite gate active'))
        self.assertEqual(self.observe(b'{"enabled":false,"admitted":true}'), (True, 'public entry open'))

    def test_rejects_missing_invalid_and_contradictory_booleans(self):
        for view in (None, [], {}, {'enabled': True}, {'admitted': True},
                     {'enabled': True, 'admitted': True}, {'enabled': False, 'admitted': False},
                     {'enabled': 0, 'admitted': True}, {'enabled': True, 'admitted': 0}):
            with self.subTest(view=view):
                self.assertFalse(self.observe(json.dumps(view).encode())[0])

    def test_rejects_wrong_origin_status_and_invalid_json(self):
        body = b'{"enabled":false,"admitted":true}'
        self.assertFalse(self.observe(body, url='https://example.invalid/')[0])
        self.assertFalse(self.observe(body, status=502)[0])
        self.assertFalse(self.observe(b'<html>')[0])


if __name__ == '__main__':
    unittest.main()
