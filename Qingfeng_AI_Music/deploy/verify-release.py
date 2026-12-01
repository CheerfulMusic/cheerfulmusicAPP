#!/usr/bin/env python3
"""Fail closed before service start; policy is root-owned and outside releases."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import re
import zipfile



def gate_module():
    # Installed beside this guard on the new server, or loaded from this source tree.
    path = Path(__file__).with_name("release_gate.py")
    if not path.is_file():
        path = Path(__file__).resolve().parents[2] / "scripts" / "release_gate.py"
    spec = importlib.util.spec_from_file_location("release_gate", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def cdn_preview_audio(archive, manifest):
    remote = manifest.get('remoteAssets', [])
    if not isinstance(remote, list):
        raise ValueError('Invalid CDN preview manifest')
    if not remote:
        return set()
    static = 'BOOT-INF/classes/static/'
    catalog = json.loads(archive.read(static + 'recommendation-assets.json'))
    if catalog.get('version') != 1 or not isinstance(catalog.get('assets'), list):
        raise ValueError('Invalid CDN preview catalog')
    classes = 'BOOT-INF/classes/com/qingfeng/music/server/'
    routes = archive.read(classes + 'hotsong/RecommendationSamples.class')
    by_path = {}
    catalog_tracks = set()
    for item in catalog['assets']:
        track_id, path = item['trackId'], item['path']
        if (track_id, path) in catalog_tracks:
            raise ValueError('Duplicate CDN preview catalog track and path')
        catalog_tracks.add((track_id, path))
        by_path.setdefault(path, []).append(item)
    paths = set()
    audio = set()
    for asset in remote:
        path, key, size, digest = (asset.get(name) for name in ('path', 'key', 'bytes', 'sha256'))
        if (not isinstance(path, str) or not path.startswith('/media/') or path in paths
                or type(size) is not int or size <= 0 or not re.fullmatch('[0-9a-f]{64}', digest or '')):
            raise ValueError('Invalid CDN preview asset')
        route = path.removeprefix('/media/')
        filename = route.rsplit('/', 1)[-1]
        kind = 'audio' if filename.endswith('-preview-128.mp3') else 'cover'
        hash_prefix = digest[:12]
        suffix = 'preview-128.mp3' if kind == 'audio' else 'cover.jpg'
        legacy = (kind == 'audio' and re.fullmatch(r'sample-[a-z0-9-]+-v[12]-preview-128[.]mp3', route)
                  and key == 'qingfeng/recommendation-samples/preview-128-v1/' + filename)
        key_pattern = r'qingfeng/recommendation-samples/[0-9]{8}/' + kind + '/' + digest[:12] + '/' + re.escape(filename)
        entries = by_path.get(path, [])
        matches_catalog = bool(entries)
        for entry in entries:
            track_id = entry['trackId']
            valid_route = (legacy or route in (f'sample-{track_id}-v1-{suffix}', f'recommendations/{track_id}-{hash_prefix}-{suffix}')
                           or (kind == 'cover' and re.fullmatch(r'explore-[a-z0-9-]+-v1[.](?:jpg|webp|svg)', route)))
            matches_catalog &= bool(re.fullmatch(r'[a-z0-9-]+', track_id) and valid_route and entry == {
                'trackId': track_id, 'kind': kind, 'path': path, 'key': key, 'bytes': size, 'sha256': digest,
            })
        if legacy:
            legacy_routes = archive.read(classes + 'web/RecommendationOssRedirect.class')
            mapped = filename.encode() in legacy_routes and b'qingfeng/recommendation-samples/preview-128-v1/' in legacy_routes
        else:
            mapped = bool(re.fullmatch(key_pattern, key or '') and key.encode() in routes and route.encode() in routes)
        if not matches_catalog or not mapped:
            raise ValueError('CDN preview asset does not match catalog and server route')
        paths.add(path)
        if kind == 'audio':
            audio.add(path)
    return audio


def registered_playback_audio(archive, paths):
    """Check full recordings against the public runtime OSS mappings."""
    classes = 'BOOT-INF/classes/com/qingfeng/music/server/'
    accepted = set()
    summit = re.compile(r'/media/(?P<route>recommendations/nyc-summit-[a-z0-9-]+-(?P<digest>[a-f0-9]{12})-original[.]mp3)')
    legacy = re.compile(r'/media/(?P<file>sample-[a-z0-9-]+-v[12][.]mp3)')

    def java_string(body, value):
        data = value.encode('ascii')
        return b'\x01' + len(data).to_bytes(2, 'big') + data in body

    for path in paths:
        match = summit.fullmatch(path)
        if match:
            route, digest = match.group('route', 'digest')
            routes = archive.read(classes + 'hotsong/RecommendationSamples.class')
            filename = route.rsplit('/', 1)[-1]
            key = rb'qingfeng/recommendation-samples/[0-9]{8}/original/' + re.escape((digest + '/' + filename).encode())
            if java_string(routes, route) and any(java_string(routes, item.decode('ascii')) for item in re.findall(key, routes)):
                accepted.add(path)
        elif match := legacy.fullmatch(path):
            routes = archive.read(classes + 'web/RecommendationOssRedirect.class')
            if java_string(routes, match.group('file')) and java_string(routes, 'qingfeng/recommendation-samples/v1/'):
                accepted.add(path)
    return accepted


def verify(release, policy, *, require_image_review=False):
    release = Path(release).resolve()
    policy = json.loads(Path(policy).read_text(encoding='utf-8'))
    jar = release / 'app.jar'
    digest_builder = hashlib.sha256()
    with jar.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest_builder.update(chunk)
    digest = digest_builder.hexdigest()
    approval = policy['approved'].get(digest)
    if not approval:
        raise ValueError('Unapproved artifact: refusing to start an older or unverified release')
    source = (release / 'source-commit.txt').read_text().strip()
    if source != approval['sourceCommit'] or not re.fullmatch('[0-9a-f]{40}', source):
        raise ValueError('Source manifest does not match approved artifact')
    # Every entry point uses the same artifact contract; no legacy bypass.
    gate = gate_module()
    contract = gate.verify_contract(jar, release / 'release-contract.json',
                         approval.get('contractSha256', ''), source)
    if not re.fullmatch('[0-9a-f]{64}', approval.get('schemaEvidenceSha256', '')):
        raise ValueError('Schema compatibility evidence missing; refusing to start')
    if approval.get('legacyRollback'):
        raise ValueError('Legacy rollback bypass disabled; approve a verified compatible contract')
    with zipfile.ZipFile(jar) as z:
        if z.read('BOOT-INF/classes/release-commit.txt').decode().strip() != source:
            raise ValueError('Embedded build source does not match release manifest')
        names = z.namelist()
        if require_image_review:
            moderator = 'BOOT-INF/classes/com/qingfeng/music/server/moderation/'
            required = {moderator + name + '.class' for name in ('ImageModerationWorkflow', 'AliyunImageModeration')}
            if not required.issubset(names) or contract['migrationContract'].get('imageModerationVersion') != '61':
                raise ValueError('Profile image moderation or its V61 schema is missing')
            profile = 'BOOT-INF/classes/com/qingfeng/music/server/web/app/ArtistProfileController.class'
            if profile not in names or b'moderation/ImageModerationWorkflow' not in z.read(profile):
                raise ValueError('Profile saves are not connected to image moderation')
        index = z.read('BOOT-INF/classes/static/index.html').decode()
        entry = re.search(r'<script[^>]+src="([^"]+\.js)"', index).group(1)
        entry_js = z.read('BOOT-INF/classes/static/' + entry.lstrip('/')).decode()
        separate_orders = '/account/orders' in entry_js
        pages = {
            'IdentityPage': () if separate_orders else ('cancel-order', 'payment-orders'),
            'RechargePage': ('/account/orders' if separate_orders else '/account#payment-orders',),
            'AnalyticsPage': (),
        }
        if separate_orders:
            pages['CreditsPanel'] = ('cancel-order', 'payment-orders')
        for page, required in pages.items():
            match = re.search(page + r'-[A-Za-z0-9_-]+\.js', entry_js)
            if not match:
                raise ValueError('Missing reachable page: ' + page)
            body = z.read('BOOT-INF/classes/static/assets/' + match.group()).decode()
            if any(marker not in body for marker in required):
                raise ValueError('Missing order actions in ' + page)
        for cls in ('web/app/AnalyticsViewController', 'web/publicapi/SiteEventController', 'payment/PayPalPaymentController'):
            path = 'BOOT-INF/classes/com/qingfeng/music/server/' + cls + '.class'
            if path not in names:
                raise ValueError('Missing server feature: ' + cls)
        if b'/orders/{id}/close' not in z.read('BOOT-INF/classes/com/qingfeng/music/server/payment/PayPalPaymentController.class'):
            raise ValueError('Missing server cancellation endpoint')
        manifest_path = 'BOOT-INF/classes/static/preview-media-manifest.json'
        if manifest_path not in names:
            raise ValueError('Missing preview media manifest')
        manifest = json.loads(z.read(manifest_path))
        assets = manifest.get('assets')
        remote_assets = manifest.get('remoteAssets', [])
        if (manifest.get('version') != 1 or not isinstance(assets, list)
                or not isinstance(remote_assets, list) or not (assets or remote_assets)):
            raise ValueError('Invalid preview media manifest')
        declared_audio = set()
        for asset in assets:
            path = asset['path']
            if not path.startswith('/media/') or '..' in path.split('/'):
                raise ValueError('Invalid preview asset path')
            entry = 'BOOT-INF/classes/static' + path
            if entry not in names:
                raise ValueError('Missing preview asset: ' + path)
            data = z.read(entry)
            if not data or len(data) != asset['bytes'] or hashlib.sha256(data).hexdigest() != asset['sha256']:
                raise ValueError('Preview asset checksum mismatch: ' + path)
            if path.endswith('.mp3'):
                declared_audio.add(path)
        referenced_audio = set()
        for name in names:
            if name.startswith('BOOT-INF/classes/static/assets/') and name.endswith('.js'):
                referenced_audio.update(re.findall(r'''["'`](/media/[^"'`\\\s]+\.mp3)["'`]''', z.read(name).decode()))
        cdn_audio = cdn_preview_audio(z, manifest)
        previews = declared_audio | cdn_audio
        playback = registered_playback_audio(z, referenced_audio - previews)
        if not previews or declared_audio & cdn_audio or referenced_audio != previews | playback:
            raise ValueError('Preview audio references do not match verified assets')
    return digest


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--release', default='/opt/qingfeng-music/current')
    parser.add_argument('--policy', default='/etc/qingfeng-music/release-policy.json')
    parser.add_argument('--require-image-review', action='store_true')
    args = parser.parse_args()
    print('RELEASE_GUARD_OK ' + verify(args.release, args.policy, require_image_review=args.require_image_review))
