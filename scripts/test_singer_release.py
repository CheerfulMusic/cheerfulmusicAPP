import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import types
import unittest
from unittest.mock import patch

import singer_rollback_node as rollback

spec = importlib.util.spec_from_file_location('singer', Path(__file__).with_name('singer-release.py'))
singer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(singer)


class ReleaseStepsTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.sha = 'a' * 40

    def test_all_phases_have_destinations_and_rollback_skips_db_stages(self):
        used = set().union(*singer.PHASES.values())
        self.assertEqual(used, set(singer.TARGETS) | set(singer.ALB_STEPS))
        self.assertEqual(singer.TARGETS['backup-and-restore-drill'], ('A', 'B'))
        self.assertEqual(singer.TARGETS['verify-writer-guards'], ('A', 'B'))
        order = singer.PHASES['deploy']
        sequence = ('stage-both', 'verify-writer-guards', 'quiesce-writers', 'migration-and-replica',
                    'verify-post-migration-guards', 'switch-api-a')
        self.assertEqual(tuple(sorted(sequence, key=order.index)), sequence)
        self.assertFalse({'backup-and-restore-drill', 'migration-and-replica', 'stage-both'} & set(singer.PHASES['rollback']))
        self.assertEqual(set(singer.RESTORE), {'restore-api-and-web-a', 'restore-api-and-web-b', 'restore-worker-b'})
        self.assertLess(singer.PHASES['deploy'].index('canary-a'), singer.PHASES['deploy'].index('verify-public-a'))
        self.assertLess(singer.PHASES['deploy'].index('verify-public-a'), singer.PHASES['deploy'].index('drain-b'))
        self.assertEqual(singer.PHASES['prestage'], ('baseline', 'stage-both'))
        early_worker = singer.window_phases('deploy', {'workerBeforePublicA': True})
        self.assertLess(early_worker.index('verify-a'), early_worker.index('switch-worker-b'))
        self.assertLess(early_worker.index('verify-worker-b'), early_worker.index('verify-public-a'))
        self.assertLess(early_worker.index('verify-public-a'), early_worker.index('switch-api-b'))
        self.assertEqual(set(early_worker), set(order))

    def test_canary_requires_all_business_results_from_this_window(self):
        runner = self.root / 'public-canary.py'
        runner.write_text('# pinned test runner')
        now = singer.dt.datetime.now(singer.dt.timezone.utc).isoformat()
        plan = {'sourceCommit': self.sha, 'jarSha256': 'c' * 64, 'publicCanarySha256': singer.digest(runner)}
        result = dict(sourceCommit=self.sha, jarSha256=plan['jarSha256'], node='A', officialHost='cheerfulmusic.com',
                      owner='d' * 40, startedAt=now, completedAt=now, status='PASS', requestId='test-request-123',
                      creationId='work-22', steps={})
        with patch.object(subprocess, 'check_output', return_value=json.dumps(result)):
            with self.assertRaisesRegex(RuntimeError, 'core checks'):
                singer.public_canary(self.root, plan, result['owner'])
        result['steps'] = {key: {'status': 'PASS'} for key in ('login','ordersClosed','twoUserIsolation','lyricsSaved',
                           'generation','refreshRecovery','playback','download','singleDebit')}
        with patch.object(subprocess, 'check_output', return_value=json.dumps(result)):
            self.assertEqual(singer.public_canary(self.root, plan, result['owner'])['requestId'], result['requestId'])
            with self.assertRaisesRegex(RuntimeError, 'this release'):
                singer.public_canary(self.root, plan, 'e' * 40)

    def test_old_jar_starts_but_loses_an_active_credit_window(self):
        digest = 'b' * 64
        guard = {'targetVersion': '84', 'newGuardSha256': 'e' * 64}
        record = {'candidateJarSha256': 'c' * 64, 'rollbackJarSha256': digest, 'beforeRecordsSha256': 'd' * 64,
                  'afterRecordsSha256': 'd' * 64, 'activeWindowCredits': 100, 'candidateBalance': 116,
                  'rollbackBalance': 16, 'futureAndExpiredExcluded': True, 'schemaVersion': '84',
                  'paymentPaused': True, 'guardSha256': guard['newGuardSha256']}
        role = {'previousJarSha256': digest}
        plan = {'jarSha256': 'c' * 64, 'rollback': {'A': {'api': role}, 'B': {'api': role, 'worker': role}}}
        proof = self.root / 'rollback-proof.json'
        proof.write_text(json.dumps(record))
        plan['rollbackProofSha256'] = singer.digest(proof)
        with self.assertRaisesRegex(ValueError, 'credit entitlement'):
            singer.verify_rollback_proof(self.root, plan, guard)
        record['rollbackBalance'] = 116
        proof.write_text(json.dumps(record))
        plan['rollbackProofSha256'] = singer.digest(proof)
        singer.verify_rollback_proof(self.root, plan, guard)
        record['schemaVersion'] = '82'
        proof.write_text(json.dumps(record))
        plan['rollbackProofSha256'] = singer.digest(proof)
        with self.assertRaisesRegex(ValueError, 'credit entitlement'):
            singer.verify_rollback_proof(self.root, plan, guard)

    def test_migration_receipt_fences_writes_and_binds_replica_and_roles(self):
        rows = [{'version': str(n)} for n in range(78, 85)]
        guard = {'history': rows, 'newGuardSha256':'a' * 64, 'manifestSha256':'b' * 64, 'windowStartVersion':'78'}
        primary = {'history': rows, 'readOnly':False, 'primaryGtidSha256':'1' * 64,
                   'migratedVersions':[row['version'] for row in rows[1:]]}
        receipt = singer.check_transition_observations('migration-and-replica','A', primary, guard, None)
        replica = {**primary, 'readOnly':True,'migratedVersions':[],'gtidCaughtUp':True}
        singer.check_transition_observations('migration-and-replica','B', replica, guard, receipt)
        already_v84 = {**guard, 'windowStartVersion':'84'}
        singer.check_transition_observations('baseline','A',{'history':rows},already_v84,None)
        singer.check_transition_observations('migration-and-replica','A',{**primary,'migratedVersions':[]},already_v84,None)
        with self.assertRaises(RuntimeError):
            singer.check_transition_observations('baseline','A',{'history':rows},guard,None)
        with self.assertRaises(RuntimeError):
            singer.check_transition_observations('migration-and-replica','A',primary,already_v84,None)
        for bad in ({**replica,'history':rows[:5]}, {**replica,'primaryGtidSha256':'2' * 64},
                    {**replica,'readOnly':False}, {**replica,'migratedVersions':['84']}):
            with self.assertRaises(RuntimeError):
                singer.check_transition_observations('migration-and-replica','B', bad, guard, receipt)
        stopped = {'writesPaused':True,'newWorkIntakePaused':True,'inFlightWrites':0,'paymentPaused':True}
        singer.check_transition_observations('quiesce-writers','B', stopped, guard, None)
        with self.assertRaisesRegex(RuntimeError, 'quiesced'):
            singer.check_transition_observations('quiesce-writers','B', {**stopped,'inFlightWrites':1}, guard, None)
        roles = {'history':rows, 'guardSha256':guard['newGuardSha256'], 'guardManifestSha256':guard['manifestSha256'],
                 'verifiedRoles':['api','worker'], 'lyricsModel':'gpt-6.1-sol', 'paymentPaused':True}
        singer.check_transition_observations('verify-post-migration-guards','B', roles, guard, None)
        for bad in ({**roles, 'verifiedRoles':['api']}, {**roles, 'lyricsModel':'gpt-6.2-sol'},
                    {**roles, 'paymentPaused':False}):
            with self.assertRaises(RuntimeError):
                singer.check_transition_observations('verify-post-migration-guards','B', bad, guard, None)

    def test_wrong_packet_and_unhealthy_peer_stop(self):
        packet = self.root / 'pause' / 'baseline-A.sh'
        packet.parent.mkdir()
        packet.write_text('read-only')
        with self.assertRaises(ValueError):
            list(singer.packets(self.root, 'pause', 'baseline', {'packets': {'pause/baseline-A.sh': '0' * 64}}))
        with patch.object(subprocess, 'check_output', return_value="members {'A': (0, 'Available'), 'B': (100, 'Available')} unhealthy ['B'] unused-at-zero []"):
            with self.assertRaises(RuntimeError):
                singer.require_drained(Path('unused'), 'A')

    def test_rollback_restores_owned_configuration_and_keeps_other_files(self):
        app = self.root / 'apps'
        jar = app / 'old' / 'app.jar'
        jar.parent.mkdir(parents=True)
        jar.write_bytes(b'previous verified application')
        units = self.root / 'systemd'
        drop = units / 'qf-singer-api-prod.service.d'
        drop.mkdir(parents=True)
        config = drop / 'release.conf'
        config.write_bytes(b'candidate')
        unrelated = drop / 'monitoring.conf'
        unrelated.write_bytes(b'keep')
        marker = self.root / 'post-release-records'
        marker.write_bytes(b'order/ledger/work')
        staging = self.root / 'stage'
        previous = staging / self.sha / 'rollback' / 'api' / config.name
        previous.parent.mkdir(parents=True)
        previous.write_bytes(b'previous')
        proc = self.root / 'proc'
        fds = proc / '13' / 'fd'
        fds.mkdir(parents=True)
        (fds / '8').symlink_to(jar)
        plan = {'previousJar': str(jar), 'previousJarSha256': rollback.sha(jar),
                'files': [{'path': str(config), 'candidateSha256': rollback.sha(config), 'beforeSha256': rollback.sha(previous)}]}
        commands = []
        def run(cmd, **kwargs):
            commands.append(cmd)
            return types.SimpleNamespace(stdout=b'13\n')
        with patch.multiple(rollback, APP_ROOT=app, UNITS=units, PROC=proc, STAGING=staging):
            rollback.restore(plan, 'A', 'api', self.sha, run)
            rollback.restore(plan, 'A', 'api', self.sha, run)
            self.assertEqual(config.read_bytes(), b'previous')
            self.assertTrue(all(c[0] == 'systemctl' for c in commands))
            self.assertEqual(unrelated.read_bytes(), b'keep')
            self.assertEqual(marker.read_bytes(), b'order/ledger/work')
            compatible = previous.parent / 'compatible' / config.name
            compatible.parent.mkdir()
            compatible.write_bytes(b'previous application with tested forward-schema support')
            plan['files'][0]['rollbackSha256'] = rollback.sha(compatible)
            config.write_bytes(b'candidate')
            rollback.restore(plan, 'A', 'api', self.sha, run)
            retried = rollback.restore(plan, 'A', 'api', self.sha, run)
            self.assertEqual(retried['restoredConfigCount'], 0)
            self.assertEqual(config.read_bytes(), compatible.read_bytes())
            self.assertEqual(previous.read_bytes(), b'previous')
            config.write_bytes(b'candidate')
            compatible.write_bytes(b'unreviewed override')
            with self.assertRaisesRegex(ValueError, 'compatible application'):
                rollback.restore(plan, 'A', 'api', self.sha, run)
            self.assertEqual(config.read_bytes(), b'candidate')
            del plan['files'][0]['rollbackSha256']
            candidate_jar = app / 'candidate' / 'app.jar'
            candidate_jar.parent.mkdir()
            candidate_jar.write_bytes(b'verified release candidate')
            plan.update(candidateJar=str(candidate_jar), candidateJarSha256=rollback.sha(candidate_jar))
            staged = staging / self.sha / 'activate' / 'api' / config.name
            staged.parent.mkdir(parents=True)
            staged.write_bytes(b'unreviewed candidate')
            config.write_bytes(previous.read_bytes())
            with self.assertRaisesRegex(ValueError, 'Staged candidate configuration'):
                rollback.apply_version(plan, 'A', 'api', self.sha, forward=True, run=run)
            self.assertEqual(config.read_bytes(), previous.read_bytes())
            staged.write_bytes(b'candidate')
            (fds / '8').unlink()
            (fds / '8').symlink_to(candidate_jar)
            applied = rollback.apply_version(plan, 'A', 'api', self.sha, forward=True, run=run)
            self.assertEqual(applied['openJarSha256'], rollback.sha(candidate_jar))
            self.assertEqual(config.read_bytes(), staged.read_bytes())
            self.assertEqual(unrelated.read_bytes(), b'keep')
            config.write_bytes(b'changed by someone else')
            with self.assertRaises(ValueError):
                rollback.restore(plan, 'A', 'api', self.sha, run)
            self.assertEqual(config.read_bytes(), b'changed by someone else')
            plan['files'][0]['path'] = str(marker)
            with self.assertRaises(ValueError):
                rollback.restore(plan, 'A', 'api', self.sha, run)
            self.assertEqual(marker.read_bytes(), b'order/ledger/work')
