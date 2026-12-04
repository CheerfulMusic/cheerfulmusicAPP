"""Explicit candidate-backend prewarm. Never uses login cookies or writes database records."""
import argparse
import concurrent.futures
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def warm_cdn(location, origin):
    target = urllib.parse.urlsplit(location)
    configured = urllib.parse.urlsplit(origin)
    if target.scheme != 'https' or target.username or target.password or target.fragment or (
            target.scheme, target.netloc) != (configured.scheme, configured.netloc) or not re.fullmatch(
            r'/qingfeng/listening-previews/v1/[a-f0-9]{64}\.mp3', target.path):
        return False
    request = urllib.request.Request(location, headers={'Range': 'bytes=0-'})
    # HEAD prepares the OSS object but does not fill the CDN audio body cache.
    with urllib.request.build_opener(NoRedirect()).open(request, timeout=45) as response:
        if response.status not in (200, 206) or response.headers.get_content_type() != 'audio/mpeg':
            return False
        size = int(response.headers.get('Content-Length', '0'))
        if not 0 < size <= 1024 * 1024:
            return False
        read = 0
        deadline = time.monotonic() + 45
        while read < size:
            if time.monotonic() > deadline:
                return False
            chunk = response.read(min(64 * 1024, size - read))
            if not chunk:
                return False
            read += len(chunk)
        return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--origin', required=True)
    parser.add_argument('--manifest', required=True, help='JSON public audio path array or preview-media-manifest.json')
    parser.add_argument('--warm', action='store_true', help='Prepare clips; may upload to the configured preview OSS prefix')
    args = parser.parse_args()
    origin = urllib.parse.urlsplit(args.origin)
    if origin.username or origin.password or origin.query or origin.fragment or origin.path not in ('', '/') or (
            origin.scheme != 'https' and not (origin.scheme == 'http' and origin.hostname in ('127.0.0.1', 'localhost', '::1'))):
        parser.error('Use an HTTPS origin or a loopback candidate without credentials or path')
    with open(args.manifest, encoding='utf-8') as source:
        manifest = json.load(source)
    paths = manifest if isinstance(manifest, list) else [item['path'] for item in
        [*manifest.get('assets', []), *manifest.get('remoteAssets', [])] if item['path'].endswith('.mp3')]
    paths = list(dict.fromkeys(paths))
    allowed = re.compile(r'/(?:media/[a-zA-Z0-9/_-]+\.mp3|api/public/(?:listening/samples/(?:recommendations/)?[a-z0-9-]+\.mp3|artists/[a-zA-Z0-9_-]+/songs/[a-zA-Z0-9_-]+/\d+/(?:audio|profile-audio)|discover/songs/[a-zA-Z0-9_-]+/\d+/audio|editorial/uploads/[a-fA-F0-9-]{36}/audio|gifts/[a-zA-Z0-9_-]{43}/audio)|api/songs/[a-zA-Z0-9_-]{43}/audio)')
    if any(not isinstance(path, str) or not allowed.fullmatch(path) for path in paths):
        parser.error('Manifest contains a non-public-audio path')
    if not paths:
        parser.error('Manifest has no public audio paths; refusing an empty warmup')
    # Follow the same cookie-aware route as the player; do not mistake a legacy /media hop for a ready clip.
    paths = ['/api/public/listening/samples/' + path[len('/media/'):] if path.startswith('/media/') else path
             for path in paths]
    if not args.warm:
        print(json.dumps({'mode': 'preview', 'count': len(paths), 'writes': False}))
        return

    status_request = urllib.request.Request(args.origin.rstrip('/') + '/api/public/listening/status')
    with urllib.request.build_opener(NoRedirect()).open(status_request, timeout=15) as response:
        status = json.loads(response.read(8192))
    if status.get('authenticated') is not False or status.get('previewSeconds') != 30:
        parser.error('The candidate must confirm unauthenticated preview access')
    cdn_origin = status.get('cdnOrigin', '')

    def warm(path):
        request = urllib.request.Request(args.origin.rstrip('/') + path, method='HEAD', headers={'Cache-Control': 'no-cache'})
        try:
            response = urllib.request.build_opener(NoRedirect()).open(request, timeout=45)
        except urllib.error.HTTPError as error:
            response = error
        except OSError:
            return False
        with response:
            if response.status == 302:
                try:
                    return warm_cdn(response.headers.get('Location', ''), cdn_origin)
                except (OSError, ValueError):
                    return False
            return response.status == 200 and response.headers.get('X-QF-Audio-Preview') == '30'

    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(warm, paths))
    print(json.dumps({'count': len(paths), 'ready': sum(results), 'failed': len(paths) - sum(results)}))
    if not all(results):
        raise SystemExit(1)


if __name__ == '__main__':
    main()
