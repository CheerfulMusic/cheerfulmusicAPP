import datetime as dt
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import types
import unittest
from unittest.mock import patch
import zipfile

import entry_cache as cache


class EntryCacheTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.manifest = {key: {'file': f'assets/entry-{i:08d}.js', 'imports': ['_shared.js']}
                         for i, key in enumerate(cache.ROOTS)}
        self.manifest['_shared.js'] = {'file': 'assets/shared-ABCDEFGH.js', 'imports': ['index.html'],
                                       'css': ['assets/shared-ABCDEFGH.css'], 'dynamicImports': ['unused']}
        self.paths = cache.required_assets(self.manifest)
        scope = ('(ip.geoip.country eq "CN") and (http.host in {"cheerfulmusic.com" "www.cheerfulmusic.com"}) '
                 'and (http.request.method in {"GET" "HEAD"}) and (http.request.uri in {'
                 + ' '.join(json.dumps(p) for p in sorted(self.paths)) + '})')
        self.snapshot = {'siteId': cache.SITE, 'observedAt': dt.datetime.now(dt.timezone.utc).isoformat(),
                         'listSiteFunctions': {'RequestId': 'api-observation', 'TotalPage': 1, 'Configs': {
            'CacheRules': [dict(RuleName='qf-cn-verified-browser-cache', Rule=scope, RuleEnable='on', Sequence=2,
                                BypassCache='cache_all', PostCache='off', UserGeo='on', QueryStringMode='reserve_all',
                                EdgeCacheMode='follow_origin_override', EdgeCacheTtl='86400', BrowserCacheMode='follow_origin',
                                EdgeStatusCodeCacheTtl='3xx=0,4xx=0,5xx=0'),
                           dict(RuleName='qf-private-and-dynamic-bypass', RuleEnable='on', Sequence=3),
                           dict(RuleName='qf-public-assets-cache', RuleEnable='on', Sequence=4)],
            'HttpIncomingResponseHeaderModificationRules': [dict(
                RuleName='qf-cn-versioned-success-cache-control', Rule=scope + ' and (http.response.code eq 200)', RuleEnable='on',
                ResponseHeaderModification=[dict(Value='public, max-age=86400, immutable', Operation='add', Name='Cache-Control')])],
        }}}
        self.configs = self.snapshot['listSiteFunctions']['Configs']
        self.jar = self.root / 'app.jar'
        self.write_jar()

    def write_jar(self, omit=None):
        with zipfile.ZipFile(self.jar, 'w') as archive:
            archive.writestr(cache.PREFIX + cache.MANIFEST, json.dumps(self.manifest))
            for path in self.paths - {omit}:
                archive.writestr(cache.PREFIX + path[1:], 'built bytes')

    def test_walks_entry_and_login_static_dependencies_with_cycles(self):
        self.assertEqual(len(self.paths), len(cache.ROOTS) + 2)
        self.assertEqual(cache.verify(self.jar, self.snapshot)['checkedAssets'], len(self.paths))

    def test_missing_or_unversioned_manifest_entry_stops_release(self):
        del self.manifest[cache.ROOTS[-1]]
        with self.assertRaisesRegex(ValueError, 'Missing build manifest'):
            cache.required_assets(self.manifest)
        self.manifest[cache.ROOTS[-1]] = {'file': '../private.js'}
        with self.assertRaisesRegex(ValueError, 'versioned'):
            cache.required_assets(self.manifest)

    def test_missing_packaged_dependency_stops_release(self):
        self.write_jar(omit='/assets/shared-ABCDEFGH.js')
        with self.assertRaises(KeyError):
            cache.verify(self.jar, self.snapshot)

    def test_detects_new_filename_missing_from_either_rule(self):
        for group in ('CacheRules', 'HttpIncomingResponseHeaderModificationRules'):
            with self.subTest(group=group):
                row = self.configs[group][0]
                old = row['Rule']
                row['Rule'] = old.replace('"/assets/shared-ABCDEFGH.css"', '')
                with self.assertRaisesRegex(ValueError, '/assets/shared-ABCDEFGH.css'):
                    cache.verify(self.jar, self.snapshot)
                row['Rule'] = old

    def test_rejects_disabled_broadened_or_error_caching_rules(self):
        row = self.configs['CacheRules'][0]
        for field, value in [('RuleEnable', 'off'), ('UserGeo', 'off'), ('EdgeStatusCodeCacheTtl', '4xx=300'),
                             ('Rule', row['Rule'].replace('http.request.uri in', 'http.request.uri.path in'))]:
            with self.subTest(field=field):
                old = row[field]
                row[field] = value
                with self.assertRaises(ValueError):
                    cache.verify(self.jar, self.snapshot)
                row[field] = old
        header = self.configs['HttpIncomingResponseHeaderModificationRules'][0]
        header['Rule'] = header['Rule'].replace(' and (http.response.code eq 200)', '')
        with self.assertRaisesRegex(ValueError, 'scope'):
            cache.verify(self.jar, self.snapshot)

    def test_requires_recent_complete_export_for_correct_site(self):
        for field, value in [('siteId', 1), ('observedAt', '2020-01-01T00:00:00Z')]:
            with self.subTest(field=field):
                old = self.snapshot[field]
                self.snapshot[field] = value
                with self.assertRaises(ValueError):
                    cache.verify(self.jar, self.snapshot)
                self.snapshot[field] = old
        self.snapshot['listSiteFunctions']['TotalPage'] = 2
        with self.assertRaisesRegex(ValueError, 'incomplete'):
            cache.verify(self.jar, self.snapshot)

    def test_rejects_changed_rule_priority(self):
        self.configs['CacheRules'][0]['Sequence'] = 5
        with self.assertRaisesRegex(ValueError, 'priority'):
            cache.verify(self.jar, self.snapshot)

    def test_rejects_non_asset_whitelist_and_earlier_override(self):
        row = self.configs['CacheRules'][0]
        original = row['Rule']
        row['Rule'] = original.replace('"/assets/shared-ABCDEFGH.js"', '"/api/private"')
        with self.assertRaisesRegex(ValueError, 'non-asset'):
            cache.verify(self.jar, self.snapshot)
        row['Rule'] = original
        self.configs['CacheRules'].append({**row, 'Sequence': 1, 'RuleName': 'unreviewed-override'})
        with self.assertRaisesRegex(ValueError, 'earlier ESA rule'):
            cache.verify(self.jar, self.snapshot)

    def test_release_blocks_missing_rule_before_opening_production_window(self):
        spec = importlib.util.spec_from_file_location('singer', Path(__file__).with_name('singer-release.py'))
        singer = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(singer)
        sha = 'a' * 40
        (self.root / 'source-commit.txt').write_text(sha)
        self.configs['CacheRules'][0]['Rule'] = self.configs['CacheRules'][0]['Rule'].replace('"/assets/shared-ABCDEFGH.css"', '')
        path = self.root / 'esa-cache-snapshot.json'
        path.write_text(json.dumps(self.snapshot))
        plan = {'sourceCommit': sha, 'jarSha256': 'b' * 64, 'contractSha256': 'c' * 64,
                'topology': 'us-api-a-b-worker-b', 'approvedActions': ['deploy'], 'blockers': [],
                'esaCacheSnapshotSha256': hashlib.sha256(path.read_bytes()).hexdigest()}
        plan_path = self.root / 'plan.json'
        plan_path.write_text(json.dumps(plan))
        args = types.SimpleNamespace(package=self.root, contract_sha256='c' * 64, action='deploy',
                                     plan=plan_path, plan_sha256=singer.digest(plan_path))
        with patch.object(singer, 'verify_contract', return_value={'jarSha256': 'b' * 64}), patch.object(singer, 'window') as window:
            with self.assertRaisesRegex(ValueError, '/assets/shared-ABCDEFGH.css'):
                singer.run(args)
            window.assert_not_called()
        path.write_text('{}')
        with self.assertRaisesRegex(ValueError, 'digest mismatch'):
            singer.check_entry_cache(self.root, self.root, plan)


if __name__ == '__main__':
    unittest.main()
