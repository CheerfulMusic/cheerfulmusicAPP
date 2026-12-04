import email.message
import io
import unittest
from unittest.mock import patch, MagicMock
from importlib.util import module_from_spec, spec_from_file_location
from pathlib import Path

spec = spec_from_file_location('warm_previews', Path(__file__).with_name('warm-listening-previews.py'))
warm = module_from_spec(spec)
spec.loader.exec_module(warm)


class CdnWarmTest(unittest.TestCase):
    origin = 'https://media.example.test'
    clip = origin + '/qingfeng/listening-previews/v1/' + 'a' * 64 + '.mp3?auth_key=test-fixture'

    def response(self, data=b'clip', length=4, content_type='audio/mpeg'):
        response = MagicMock()
        response.status = 206
        response.headers = email.message.Message()
        response.headers['Content-Length'] = str(length)
        response.headers['Content-Type'] = content_type
        response.read.side_effect = io.BytesIO(data).read
        response.__enter__.return_value = response
        return response

    def test_downloads_bounded_preview_body_with_browser_range(self):
        with patch.object(warm.urllib.request, 'build_opener') as opener:
            response = self.response()
            opener.return_value.open.return_value = response
            self.assertTrue(warm.warm_cdn(self.clip, self.origin))
            request = opener.return_value.open.call_args.args[0]
            self.assertEqual('bytes=0-', request.get_header('Range'))
            response.read.assert_called_once_with(4)

    def test_does_not_request_originals_foreign_hosts_or_embedded_credentials(self):
        with patch.object(warm.urllib.request, 'build_opener') as opener:
            for target in [self.clip.replace('media.example.test', 'unknown.example.test'),
                           self.origin + '/qingfeng/audio/original.mp3',
                           self.clip.replace('https://', 'https://user@'), self.clip + '#fragment']:
                self.assertFalse(warm.warm_cdn(target, self.origin))
            opener.assert_not_called()

    def test_rejects_large_truncated_or_non_audio_responses(self):
        for response in [self.response(length=2 * 1024 * 1024), self.response(data=b'ab'),
                         self.response(content_type='text/html')]:
            with self.subTest(response=response), patch.object(warm.urllib.request, 'build_opener') as opener:
                opener.return_value.open.return_value = response
                self.assertFalse(warm.warm_cdn(self.clip, self.origin))


if __name__ == '__main__':
    unittest.main()
