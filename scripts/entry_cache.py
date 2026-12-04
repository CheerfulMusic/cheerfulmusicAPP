"""Check built entry/login assets against a recent, pinned ESA configuration export.

Read-only: this module never changes CDN configuration or contacts production.
"""
import argparse
import datetime as dt
import json
from pathlib import Path
import re
import zipfile

SITE = 192562614474880
MANIFEST = '.vite/manifest.json'
PREFIX = 'BOOT-INF/classes/static/'
ROOTS = ('index.html', 'src/modules/home/pages/PremiumHomePage.vue',
         'src/modules/artist/pages/DiscoverPage.vue', 'src/modules/identity/components/LoginModal.vue')
ASSET = re.compile(r'assets/[A-Za-z0-9_.-]+-[A-Za-z0-9_-]{8}\.(?:js|css)')
SCOPE = (r'\(ip\.geoip\.country eq "CN"\) and '
         r'\(http\.host in \{"cheerfulmusic\.com" "www\.cheerfulmusic\.com"\}\) and '
         r'\(http\.request\.method in \{"GET" "HEAD"\}\) and '
         r'\(http\.request\.uri in \{((?:"/[A-Za-z0-9/_.-]+"\s*)+)\}\)')


def required_assets(manifest):
    paths, visited = set(), set()

    def visit(key):
        if key in visited:
            return
        visited.add(key)
        if key not in manifest:
            raise ValueError('Missing build manifest entry: ' + key)
        chunk = manifest[key]
        for path in [chunk['file'], *chunk.get('css', [])]:
            if not ASSET.fullmatch(path):
                raise ValueError('Expected a versioned JS/CSS asset: ' + path)
            paths.add('/' + path)
        for dependency in chunk.get('imports', []):
            visit(dependency)

    for root in ROOTS:
        visit(root)
    return paths


def rule_paths(rule, *, response=False):
    suffix = r' and \(http\.response\.code eq 200\)' if response else ''
    match = re.fullmatch(SCOPE + suffix, rule.get('Rule', ''))
    if rule.get('RuleEnable') != 'on' or not match:
        raise ValueError('Disabled or unsupported cache scope: ' + rule.get('RuleName', 'unnamed'))
    return set(re.findall(r'"([^"]+)"', match[1]))


def verify_rules(paths, snapshot, *, now=None):
    now = now or dt.datetime.now(dt.timezone.utc)
    observed = dt.datetime.fromisoformat(snapshot['observedAt'].replace('Z', '+00:00'))
    if observed.tzinfo is None or not -60 <= (now - observed).total_seconds() <= 1800:
        raise ValueError('ESA export must be from the last 30 minutes')
    if snapshot.get('siteId') != SITE:
        raise ValueError('ESA export belongs to a different site')
    exported = snapshot['listSiteFunctions']
    if not exported.get('RequestId') or exported.get('TotalPage') != 1:
        raise ValueError('ESA export is incomplete')
    configs = exported['Configs']

    def named(group, name):
        rows = [r for r in configs.get(group, []) if r.get('RuleName') == name]
        if len(rows) != 1:
            raise ValueError('Missing or duplicate ESA rule: ' + name)
        return rows[0]

    cache = named('CacheRules', 'qf-cn-verified-browser-cache')
    header = named('HttpIncomingResponseHeaderModificationRules', 'qf-cn-versioned-success-cache-control')
    cached = rule_paths(cache)
    controlled = rule_paths(header, response=True)
    if any(not ASSET.fullmatch(path.lstrip('/')) for path in cached | controlled):
        raise ValueError('ESA entry whitelist contains an unversioned or non-asset path')
    expected = {'BypassCache': 'cache_all', 'PostCache': 'off', 'UserGeo': 'on',
                'QueryStringMode': 'reserve_all', 'EdgeCacheMode': 'follow_origin_override',
                'EdgeCacheTtl': '86400', 'BrowserCacheMode': 'follow_origin',
                'EdgeStatusCodeCacheTtl': '3xx=0,4xx=0,5xx=0'}
    if any(cache.get(k) != v for k, v in expected.items()):
        raise ValueError('ESA entry cache policy differs from the verified policy')
    modifications = header.get('ResponseHeaderModification', [])
    if modifications != [{'Value': 'public, max-age=86400, immutable', 'Operation': 'add', 'Name': 'Cache-Control'}]:
        raise ValueError('ESA successful-response Cache-Control policy differs')
    for name in ('qf-private-and-dynamic-bypass', 'qf-public-assets-cache'):
        other = named('CacheRules', name)
        if other.get('RuleEnable') != 'on' or int(cache['Sequence']) >= int(other['Sequence']):
            raise ValueError('ESA entry cache rule has lost its priority')
    for other in configs['CacheRules']:
        if other.get('RuleEnable') == 'on' and int(other['Sequence']) < int(cache['Sequence']):
            if rule_paths(other) & paths:
                raise ValueError('An earlier ESA rule overrides entry assets: ' + other['RuleName'])
    missing = sorted(paths - (cached & controlled))
    if missing:
        raise ValueError('ESA entry assets missing from cache/header rules:\n' + '\n'.join(missing))
    return {'checkedAssets': len(paths), 'esaObservedAt': snapshot['observedAt'], 'status': 'PASS'}


def verify(jar, snapshot):
    with zipfile.ZipFile(jar) as archive:
        paths = required_assets(json.loads(archive.read(PREFIX + MANIFEST)))
        for path in paths:
            if not archive.read(PREFIX + path.lstrip('/')):
                raise ValueError('Empty packaged entry asset: ' + path)
    return verify_rules(paths, snapshot)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', required=True, type=Path)
    parser.add_argument('--esa-snapshot', required=True, type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(verify(args.jar, json.loads(args.esa_snapshot.read_text()))))
    except (KeyError, ValueError, OSError, zipfile.BadZipFile) as error:
        parser.exit(1, str(error) + '\n')
