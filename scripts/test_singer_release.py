import importlib.util
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import types
import unittest
import zipfile
from unittest.mock import patch

import singer_rollback_node as rollback
import release_gate

spec = importlib.util.spec_from_file_location('singer', Path(__file__).with_name('singer-release.py'))
singer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(singer)


class IndependentReleaseTest(unittest.TestCase):
    @staticmethod
    def git(repo, *args):
        return subprocess.check_output(['git', '-C', str(repo), *args], text=True).strip()

    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.repo = root / 'operator'
        self.repo.mkdir()
        self.git(root, 'init', '--bare', '--quiet', 'remote.git')
        self.git(self.repo, 'init', '--quiet', '--initial-branch=main')
        self.git(self.repo, 'config', 'user.name', 'Release reference fixture')
        self.git(self.repo, 'config', 'user.email', 'release-reference@example.test')
        self.git(self.repo, 'config', 'core.autocrlf', 'false')
        self.git(self.repo, 'remote', 'add', 'origin', str(root / 'remote.git'))
        scripts = self.repo / 'scripts'
        scripts.mkdir()
        for file in singer.OPERATOR_FILES:
            (scripts / file).write_bytes(Path(singer.__file__).with_name(file).read_bytes())
        # The tested artifact has an older coordinator. Publish the reviewed tool in a later commit.
        (scripts / 'singer-release.py').write_text('# previous release coordinator\n')
        self.git(self.repo, 'add', 'scripts')
        self.git(self.repo, 'commit', '--quiet', '-m', 'Integrated application')
        self.candidate = self.git(self.repo, 'rev-parse', 'HEAD')
        (scripts / 'singer-release.py').write_bytes(Path(singer.__file__).read_bytes())
        self.git(self.repo, 'add', 'scripts')
        self.git(self.repo, 'commit', '--quiet', '-m', 'Reviewed coordinator')
        self.operator = self.git(self.repo, 'rev-parse', 'HEAD')
        self.git(self.repo, 'push', '--quiet', 'origin', 'main')
        self.plan = dict(operatorCommit=self.operator,
                         productionCommit=self.candidate, releaseMode='strict')

    def test_normal_release_still_requires_current_main_and_its_own_tools(self):
        self.assertEqual(singer.verify_operator(self.repo, self.operator, {}, 'prestage'), self.operator)
        with self.assertRaisesRegex(RuntimeError, 'Remote main differs'):
            singer.verify_operator(self.repo, self.candidate, {}, 'prestage')

    def test_prior_integrated_commit_uses_reviewed_operator_without_a_tag(self):
        self.assertEqual(singer.verify_operator(self.repo, self.candidate, self.plan, 'prestage'), self.operator)
        with self.assertRaisesRegex(ValueError, 'Operator code differs'):
            singer.verify_operator(self.repo, self.candidate, {**self.plan, 'operatorCommit': self.candidate}, 'prestage')

    def test_independent_release_rejects_missing_or_invalid_identity_fields(self):
        for override in ({'operatorCommit': 'main'}, {'operatorCommit': None},
                         {'productionCommit': None}, {'releaseMode': None}):
            with self.subTest(override=override), self.assertRaises(ValueError):
                singer.approved_operator({**self.plan, **override}, self.candidate)

    def test_unpublished_commit_cannot_be_selected_as_candidate_or_operator(self):
        self.git(self.repo, 'commit', '--quiet', '--allow-empty', '-m', 'Not integrated')
        untrusted = self.git(self.repo, 'rev-parse', 'HEAD')
        with self.assertRaisesRegex(ValueError, 'integrated into origin/main'):
            singer.verify_operator(self.repo, self.candidate, {**self.plan, 'operatorCommit': untrusted}, 'deploy')
        with self.assertRaisesRegex(ValueError, 'integrated into origin/main'):
            singer.verify_operator(self.repo, untrusted, self.plan, 'deploy')

    def test_advancing_main_preserves_independent_pins_and_rejects_old_normal_tip(self):
        self.git(self.repo, 'commit', '--quiet', '--allow-empty', '-m', 'Concurrent work integrated')
        self.git(self.repo, 'push', '--quiet', 'origin', 'main')
        self.assertEqual(singer.verify_operator(self.repo, self.candidate, self.plan, 'deploy'), self.operator)
        with self.assertRaisesRegex(RuntimeError, 'Remote main differs'):
            singer.verify_operator(self.repo, self.operator, {}, 'deploy')

    def test_window_stops_before_next_phase_and_retains_lock_if_main_loses_approved_commit(self):
        package = self.repo / 'package'
        package.mkdir()
        (package / 'source-commit.txt').write_text(self.candidate)
        plan = {**self.plan, 'sourceCommit': self.candidate, 'contractSha256': 'd' * 64,
                'topology': 'us-api-a-b-worker-b', 'approvedActions': ['prestage'], 'blockers': [],
                'jarSha256': 'e' * 64, 'stageUploadSha256': '0' * 64, 'workbench': '/fixture/workbench',
                'workbenchSha256': '0' * 64, 'rollback': {'A': {'api': {'previousJarSha256': 'f' * 64}}}}
        path = self.repo / 'plan.json'
        path.write_text(json.dumps(plan))
        args = types.SimpleNamespace(action='prestage', package=package, repo=self.repo, plan=path,
                                     plan_sha256=singer.digest(path), contract_sha256='d' * 64)
        contract = {'jarSha256': plan['jarSha256'], 'migrationContract': {}}
        previous = {'sourceCommit': self.candidate, 'jarSha256': 'f' * 64}

        def move_ref(action, phase, *_):
            self.assertEqual((action, phase), ('prestage', 'baseline'))
            self.git(self.repo, 'push', '--quiet', '--force', 'origin', self.candidate + ':refs/heads/main')

        with (patch.object(singer, 'verify_contract', return_value=contract),
              patch.object(singer, 'inspect_artifact', return_value=previous),
              patch.object(singer, 'checked_file'), patch.object(singer, 'packets', return_value=[]),
              patch.object(singer, 'execute_phase', side_effect=move_ref) as execute,
              self.assertRaisesRegex(ValueError, 'integrated into origin/main')):
            singer.run(args)
        self.assertEqual(execute.call_count, 1)
        self.assertRegex(singer.owner(self.repo), '^[0-9a-f]{40}$')

    def test_remote_main_loss_stops_deploy_but_retains_reviewed_rollback_path(self):
        origin = Path(self.git(self.repo, 'config', '--get', 'remote.origin.url'))
        self.git(origin, 'symbolic-ref', 'HEAD', 'refs/heads/unused-fixture')
        self.git(self.repo, 'push', '--quiet', 'origin', ':refs/heads/main')
        with self.assertRaisesRegex(RuntimeError, 'Cannot verify remote main'):
            singer.verify_operator(self.repo, self.candidate, self.plan, 'deploy')
        self.assertEqual(singer.verify_operator(self.repo, self.candidate, self.plan, 'rollback'), self.operator)


class ReleaseStepsTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory())).resolve()
        self.sha = 'a' * 40

    def test_profile_distinguishes_ui_business_and_auth_schema(self):
        classify = singer.profile.__globals__['classify_path']
        self.assertEqual(classify('Qingfeng_AI_Music_VUE/src/views/Share.vue', '<template>Share</template>'), 'fast')
        self.assertEqual(classify('Qingfeng_AI_Music_VUE/src/views/Share.vue', '<script setup>'), 'standard')
        self.assertEqual(classify('Qingfeng_AI_Music/deploy/logto/login-routing-schema.mysql.sql', ''), 'strict')
        self.assertEqual(classify('Qingfeng_AI_Music/src/main/java/NativeAuthController.java', ''), 'strict')
        self.assertEqual(classify('Qingfeng_AI_Music/src/main/java/LogtoNativeClient.java', ''), 'strict')

    def test_profile_reads_unicode_git_source_with_legacy_process_encoding(self):
        def git(*args):
            return subprocess.check_output(['git','-C',str(self.root),*args],encoding='utf-8').strip()
        git('init','--quiet')
        git('config','user.name','Release encoding fixture')
        git('config','user.email','release-encoding@example.test')
        git('config','commit.gpgsign','false')
        name='Qingfeng_AI_Music_VUE/src/views/中文🌙.vue'
        page=self.root/name;page.parent.mkdir(parents=True)
        page.write_text('<template>冬夜🌙</template>\n',encoding='utf-8')
        git('add','.');git('commit','--quiet','-m','base')
        live=git('rev-parse','HEAD')
        page.write_text('<script setup>const label="冬夜🌙"</script>\n<template>{{ label }}</template>\n',encoding='utf-8')
        git('add','.');git('commit','--quiet','-m','candidate')
        candidate=git('rev-parse','HEAD')
        result=subprocess.run([sys.executable,'-X','utf8=0','-B',str(Path(singer.__file__).with_name('release_profile.py')),
                               '--repo',str(self.root),'--live',live,'--candidate',candidate],
                              env=dict(os.environ,PYTHONUTF8='0',PYTHONIOENCODING='ascii'),capture_output=True)
        self.assertEqual(result.returncode,0,result.stderr.decode('utf-8',errors='replace'))
        report=json.loads(result.stdout.decode('utf-8'))
        self.assertEqual(report['changedPaths'][name],'standard')
        self.assertEqual(report['databaseChanges'],[])

    def test_fast_phases_preserve_rollback_backup_and_schema_check(self):
        plan = {'releaseMode': 'fast', 'writerGuardMode': 'registered-v87', 'requiresExclusiveDdl': False}
        phases = singer.window_phases('deploy', plan)
        for required in ('backup-and-restore-drill', 'migration-and-replica', 'verify-public-a', 'accept'):
            self.assertIn(required, phases)
        self.assertNotIn('quiesce-writers', phases)
        with self.assertRaises(ValueError):
            singer.window_phases('deploy', {**plan, 'requiresExclusiveDdl': True})

    def packaged_migrations(self, last):
        source = Path(__file__).resolve().parents[1] / 'Qingfeng_AI_Music/qf-infrastructure/src/main/resources/db/migration'
        migrations = {}
        inner = io.BytesIO()
        with zipfile.ZipFile(inner, 'w') as nested:
            for path in source.glob('V*__*.sql'):
                if int(path.name.split('__')[0][1:]) <= last:
                    data = path.read_bytes()
                    migrations[path.name] = hashlib.sha256(data).hexdigest()
                    nested.writestr('db/migration/' + path.name, data)
        jar = self.root / 'candidate.jar'
        with zipfile.ZipFile(jar, 'w') as outer:
            outer.writestr('BOOT-INF/lib/qf-infrastructure-test.jar', inner.getvalue())
        versions = {'annualMembershipCreditVersion': '84'}
        if last >= 85:
            versions['stripeMembershipReceiptCheckVersion'] = '85'
        if last >= 86:
            versions['paypalCheckoutCancellationVersion'] = '86'
        if last >= 87:
            versions['wechatH5PaymentVersion'] = '87'
        for number,key in ((88,'discoverSongTitleLockVersion'),(89,'songShareVideoJobsVersion'),
                           (90,'imageReviewRecoveryVersion'),(91,'textReviewRecoveryVersion'),
                           (92,'usdMembershipPassVersion'),(93,'paypalRenewalScheduleVersion')):
            if last >= number:
                versions[key] = str(number)
        return jar, {'migrationContract': versions, 'migrations': migrations}

    def test_packaged_history_never_truncates_v86_to_the_historical_v84_tail(self):
        jar, artifact = self.packaged_migrations(84)
        self.assertEqual([r['version'] for r in release_gate.us_v84_history(jar, artifact)], list(map(str, range(78,85))))
        jar, artifact = self.packaged_migrations(86)
        all_rows = release_gate.us_release_history(jar, artifact, first_version=1)
        self.assertEqual(len(all_rows), 86)
        self.assertEqual(release_gate.us_history_digest(all_rows), '275567f27673981a86fed5cc5d891d3894371c22ed101a4370ff0fdada39f736')
        self.assertEqual(release_gate.us_release_history(jar, artifact), all_rows[77:])
        with self.assertRaisesRegex(ValueError, 'historical guard'):
            release_gate.us_v84_history(jar, artifact)
        for version in (85, 86):
            name = all_rows[version-1]['script']
            missing = dict(artifact['migrations']); del missing[name]
            with self.assertRaises(ValueError):
                release_gate.us_release_history(jar, {**artifact, 'migrations': missing})
            damaged = {**artifact['migrations'], name: '0' * 64}
            with self.assertRaises(ValueError):
                release_gate.us_release_history(jar, {**artifact, 'migrations': damaged})
        jar, artifact = self.packaged_migrations(87)
        extended = release_gate.us_release_history(jar, artifact, first_version=1)
        self.assertEqual(extended[:-1], all_rows)
        self.assertEqual((extended[-1]['version'], extended[-1]['checksum']), ('87', -214470926))
        self.assertEqual(release_gate.us_history_digest(extended), '20a368d98874e3d6a0f798c1522fe49acfce914cf349cf98bd48563818533738')

    def test_v91_history_preserves_v87_and_rejects_incomplete_or_damaged_extensions(self):
        jar, artifact = self.packaged_migrations(91)
        rows = release_gate.us_release_history(jar, artifact, first_version=1)
        self.assertEqual(list(map(str, range(1,92))), [r['version'] for r in rows])
        self.assertEqual(singer.US_V87_HISTORY_SHA256, release_gate.us_history_digest(rows[:87]))
        self.assertEqual('39e6d52714c4ebb68275e65975ff221e15423c1af40be2bd06b52822a4017e14',release_gate.us_history_digest(rows))
        for version in range(88,92):
            name = rows[version-1]['script']
            missing = {k:v for k,v in artifact['migrations'].items() if k != name}
            with self.assertRaises(ValueError):
                release_gate.us_release_history(jar,{**artifact,'migrations':missing})
            with self.assertRaises(ValueError):
                release_gate.us_release_history(jar,{**artifact,'migrations':{**artifact['migrations'],name:'0'*64}})
        with self.assertRaises(ValueError):
            release_gate.us_release_history(jar,{**artifact,'migrationContract':{'textReviewRecoveryVersion':'91'}})
        with self.assertRaises(ValueError):
            release_gate.us_v84_history(jar,artifact)

    def test_v91_transition_requires_exact_guard_baseline_and_both_isolated_receipts(self):
        self.check_transition('87','91',singer.V87_GUARD,singer.V91_GUARD)

    def test_v93_transition_rejects_partial_schema_and_unsafe_plans(self):
        jar,artifact=self.packaged_migrations(92)
        with self.assertRaises(release_gate.GateError):
            release_gate.us_release_history(jar, artifact)
        self.check_transition('91','93',singer.V91_GUARD,singer.V93_GUARD)

    def test_v93_failed_canary_checks_compatibility_before_any_restore(self):
        alb=self.root/'alb';alb.write_text('fixture')
        plan={'albController':str(alb),'albSha256':singer.digest(alb)}
        guard={'targetVersion':'93','installedBaseline':singer.V91_GUARD}
        with patch.object(singer,'owner',return_value='token'), patch.object(singer,'execute_phase',
                side_effect=[None,RuntimeError('blocked')]) as execute:
            with self.assertRaisesRegex(RuntimeError,'blocked'):
                singer.revert_failed_a(plan,self.root,self.root,'token',guard,True)
            self.assertEqual(['pause-new-requests','verify-rollback-compatibility'],
                             [call.args[1] for call in execute.call_args_list])

    def test_lyrics_follow_running_binary(self):
        plan={'previousLyricsModel':'gpt-6.2-sol','expectedLyricsModel':'gpt-6.1-sol'}
        for phase in ('verify-writer-guards','verify-post-migration-guards','verify-old-worker-b','verify-old-a','verify-old-b'):
            self.assertEqual('gpt-6.2-sol',singer.phase_lyrics_model(plan,phase))
        for phase in ('verify-a','verify-worker-b','verify-b','accept'):
            self.assertEqual('gpt-6.1-sol',singer.phase_lyrics_model(plan,phase))

    def check_transition(self,start,target,old_guard,new_guard):
        jar, artifact = self.packaged_migrations(int(target))
        history = release_gate.us_release_history(jar, artifact, first_version=1)
        registry = {'FinalWriterJdbcGate.class':old_guard['newGuardSha256'], 'support.class':'d'*64}
        baseline = dict(registeredFiles=registry,liveFlywaySha256=release_gate.us_history_digest(history[:int(start)]),
                        wrapperSha256=old_guard['wrapperSha256'],observedWithReleaseCommit='b'*40,observedWithJarSha256='c'*64)
        folder = self.root/'writer-guard'; folder.mkdir(); (folder/'baseline').mkdir()
        (folder/'baseline/build.json').write_text(json.dumps(baseline))
        plan=dict(releaseMode='strict',requiresExclusiveDdl=True,workerBeforePublicA=True,previousLyricsModel='gpt-6.2-sol',
                  sourceCommit=self.sha,jarSha256='a'*64,writerGuardMode=f'transition-v{start}-v{target}',observedSchemaVersion=start,
                  writerGuardBuildSha256='1'*64,installedWriterGuardBuildSha256='2'*64,writerGuardTransitionChecksSha256='3'*64)
        guard=dict(**new_guard,sourceCommit=self.sha,candidateJarSha256=plan['jarSha256'],baselineVersion=start,targetVersion=target,
                   history=history[77:],baselineSourceSha256='14022dd8f69295a07dad76520175c4befb6e16227ae0d76a53ed30529fd79708',
                   templateSourceSha256='91e677f4fa359b5fc388343fa509a07c2e73de19a0d541373101a6de79758397',
                   baselineHistorySha256=release_gate.us_history_digest(history[:int(start)]),targetHistorySha256=release_gate.us_history_digest(history),
                   reproducedProductionClasses=registry,patchSha256='4'*64)
        if target == '93':
            guard.update(baselineSourceSha256='0e22c40c18374613c2258698fe3b0ee42911875507230bcff06908af902fd3a7',
                         patchSha256='20dcd9f6a095451edac2a6c4f95158dfe6e4313090eb5df021873f050e96a7b6')
        (folder/'build.json').write_text(json.dumps(guard))
        (folder/'jdbc-artifacts.json').write_text(json.dumps({'FinalWriterJdbcGate.class':guard['newGuardSha256']}))
        tested=dict(sourceCommit=self.sha,candidateJarSha256=plan['jarSha256'],guardSha256=guard['newGuardSha256'],manifestSha256=guard['manifestSha256'],
                    historySha256={start:guard['baselineHistorySha256'],target:guard['targetHistorySha256']},verifiedSchemaVersions=[start,target],
                    rejectedIntermediateV92=True,rejectedMissingMigration=True,rejectedChecksumMismatch=True,creditChecksPassed=31)
        (folder/'transition-checks.json').write_text(json.dumps(tested))
        with patch.object(singer,'checked_file'),patch.object(singer,'verify_registered_guard') as registered:
            if target == '93':
                for change in ({'releaseMode':'fast'}, {'requiresExclusiveDdl':False}, {'workerBeforePublicA':False},
                               {'previousLyricsModel':None}, {'observedSchemaVersion':'92'}):
                    with self.assertRaises(ValueError):
                        singer.verify_writer_transition(self.root,{**plan,**change},artifact,jar)
                (folder/'transition-checks.json').write_text(json.dumps({**tested,'rejectedIntermediateV92':False}))
                with self.assertRaises(ValueError):
                    singer.verify_writer_transition(self.root,plan,artifact,jar)
                (folder/'transition-checks.json').write_text(json.dumps(tested))
            result = singer.verify_writer_transition(self.root,plan,artifact,jar)
            self.assertEqual(start,result['windowStartVersion']);self.assertEqual(baseline,result['installedBaseline'])
            self.assertEqual(history[:int(start)],registered.call_args.args[3])
            self.assertEqual('registered-v'+start,registered.call_args.args[1]['writerGuardMode'])
            for change in ({'newGuardSha256':'0'*64},{'baselineVersion':'86'},{'history':history[77:-1]},{'templateSourceSha256':'0'*64}):
                (folder/'build.json').write_text(json.dumps({**guard,**change}))
                with self.assertRaises(ValueError):singer.verify_writer_transition(self.root,plan,artifact,jar)
            (folder/'build.json').write_text(json.dumps(guard))
            for change in ({'verifiedSchemaVersions':[target]},{'creditChecksPassed':30},{'rejectedChecksumMismatch':False}):
                (folder/'transition-checks.json').write_text(json.dumps({**tested,**change}))
                with self.assertRaises(ValueError):singer.verify_writer_transition(self.root,plan,artifact,jar)

    def test_v91_migration_requires_all_roles_exact_baseline_and_exclusive_primary_ddl(self):
        self.check_migration(87,91,singer.V87_GUARD,singer.V91_GUARD)

    def test_v93_migration_checks_rollback_writes_and_rejects_v92(self):
        self.check_migration(91,93,singer.V91_GUARD,singer.V93_GUARD)

    def check_migration(self,start,target,old_guard,new_guard):
        jar,artifact=self.packaged_migrations(target);full=release_gate.us_release_history(jar,artifact,first_version=1)
        guard=dict(**new_guard,baselineVersion=str(start),targetVersion=str(target),windowStartVersion=str(start),history=full[77:],
                   installedBaseline=old_guard,baselineHistorySha256=release_gate.us_history_digest(full[:start]),liveFlywaySha256=release_gate.us_history_digest(full))
        for node in ('A','B'):
            roles=['api'] if node=='A' else ['api','worker'];readonly=node=='B'
            old=dict(**old_guard,node=node,database='qingfeng_music',serverUuid=singer.US_DATABASES[node],
                     readOnly=readonly,superReadOnly=readonly,flywayVersion=start,matchedFlywayRows=start,flywaySha256=release_gate.us_history_digest(full[:start]),
                     failedMigrations=0,registeredFilesVerified=6,bContainsAWatermark=True,history=full[77:start],
                     roles={role:{'runningPid':1,'lastExecStartPreExit':[0]} for role in roles},writerWrapperSha256=guard['wrapperSha256'],
                     writerClassSha256=old_guard['newGuardSha256'],writerManifestSha256=old_guard['manifestSha256'])
            singer.check_transition_observations('baseline',node,old,guard,None)
            dual={**old,'writerClassSha256':guard['newGuardSha256'],'writerManifestSha256':guard['manifestSha256'],
                  'guardSha256':guard['newGuardSha256'],'guardManifestSha256':guard['manifestSha256'],
                  'verifiedRoles':roles,'executedGuardRoles':roles,'executedGuardSha256':guard['newGuardSha256'],'paymentPaused':True,'lyricsModel':'gpt-6.1-sol'}
            singer.check_transition_observations('verify-writer-guards',node,dual,guard,None)
            applied={**dual,'history':full[77:],'flywayVersion':target,'matchedFlywayRows':target,'flywaySha256':guard['liveFlywaySha256'],
                     'primaryGtidSha256':'a'*64,'migratedVersions':[] if readonly else [str(i) for i in range(start+1,target+1)], 'gtidCaughtUp':True,
                     'ddlLockHeldDuringMigration':True,'ddlLockName':'qf_singer_schema_migration','ddlLockConnectionId':42}
            self.assertEqual('a'*64,singer.check_transition_observations('migration-and-replica',node,applied,guard,'a'*64))
            singer.check_transition_observations('verify-post-migration-guards',node,applied,guard,None)
            for change in ({'executedGuardRoles':[]},{'flywayVersion':target-1},{'serverUuid':'wrong'}):
                with self.assertRaises((ValueError,RuntimeError)):
                    singer.check_transition_observations('verify-post-migration-guards',node,{**applied,**change},guard,None)
            if target == 93:
                phase='verify-rollback-compatibility'
                safe={**applied,'membershipWritesPaused':True,'incompatibleMembershipWrites':0}
                singer.check_transition_observations(phase,node,safe,guard,None,action='rollback')
                for bad in (applied,{**safe,'membershipWritesPaused':False},{**safe,'incompatibleMembershipWrites':1}):
                    with self.assertRaises(RuntimeError):
                        singer.check_transition_observations(phase,node,bad,guard,None,action='rollback')
            if not readonly:
                with self.assertRaises(RuntimeError):singer.check_transition_observations('migration-and-replica',node,{**applied,'ddlLockHeldDuringMigration':False},guard,None)
        for invalid in range(start+1,target):
            with self.assertRaises(ValueError):singer.recovery_database('rollback','verify-rollback-compatibility',{**guard,'recoveryDatabase':{'version':invalid,'guardMode':'transition'}})

    def test_v91_rollback_keeps_moderation_and_video_queues_even_when_empty(self):
        previous='c'*64
        plan=dict(sourceCommit='a'*40,jarSha256='b'*64,contractSha256='d'*64,
                  rollback={'A':{'api':{'previousJarSha256':previous}},'B':{'api':{'previousJarSha256':previous},'worker':{'previousJarSha256':previous}}})
        guard=dict(**singer.V91_GUARD,targetVersion='91',observedWithReleaseCommit='e'*40,observedWithJarSha256=previous,
                   installedBaseline={**singer.V87_GUARD,'targetVersion':'87'})
        keys=('orders','credit_ledger','works','accounts','batches','periods','media_assets','media_selections',
              'stripe_membership_checkout','stripe_membership_receipt_check','paypal_membership_checkout',
              'paypal_checkout_lifecycle','paypal_checkout_refund','wechat_h5_payment')
        rows={k:{'rows':1,'sha256':'1'*64} for k in keys};rows['history']={'rows':91,'sha256':'2'*64}
        for key in ('image_moderation','text_moderation','song_share_video_job'):rows[key]={'rows':0,'sha256':'3'*64}
        proof=dict(candidateJarSha256=plan['jarSha256'],candidateCommit=plan['sourceCommit'],contractSha256=plan['contractSha256'],
                   rollbackJarSha256=previous,rollbackCommit='e'*40,schemaVersion='91',guardSha256=guard['newGuardSha256'],
                   liveWriterClassSha256=singer.V87_GUARD['newGuardSha256'],fullyMatchedLiveFlywayRows=87,activeGuardCreditChecksPassed=31,
                   paymentPaused=True,activeWindowCredits=100,candidateBalance=100,rollbackBalance=100,futureAndExpiredExcluded=True,
                   completedOrderCreditLink={'status':'PAID','batchState':'ACTIVE','orderCredits':100,'ledgerCredit':100,'grantedBatch':100},
                   savedAudio={'listStatus':200,'selectionStatus':200,'streamStatus':200,'bytes':10,'sha256':'4'*64})
        def verify(retained):
            digest=hashlib.sha256(release_gate.json_bytes(retained)).hexdigest()
            path=self.root/'rollback-proof.json';path.write_text(json.dumps({**proof,'retainedRows':retained,'beforeRecordsSha256':digest,'afterRecordsSha256':digest}))
            singer.verify_rollback_proof(self.root,{**plan,'rollbackProofSha256':singer.digest(path)},guard)
        verify(rows)
        for key in ('image_moderation','text_moderation','song_share_video_job'):
            with self.assertRaises(ValueError):verify({k:v for k,v in rows.items() if k!=key})

        guard.update(singer.V93_GUARD, targetVersion='93', installedBaseline={**singer.V91_GUARD,'targetVersion':'91'})
        proof.update(schemaVersion='93',guardSha256=guard['newGuardSha256'],
                     liveWriterClassSha256=singer.V91_GUARD['newGuardSha256'],fullyMatchedLiveFlywayRows=91)
        rows['history']['rows']=93
        for key in singer.PASS_TABLES:
            rows[key]={'rows':0,'sha256':'3'*64}
        verify(rows)
        for key in singer.PASS_TABLES:
            with self.assertRaises(ValueError):verify({k:v for k,v in rows.items() if k!=key})

    def test_registered_v87_accepts_only_the_known_application_and_exact_v86_prefix(self):
        jar, artifact = self.packaged_migrations(87)
        full = release_gate.us_release_history(jar, artifact, first_version=1)
        prefix = full[:-1]
        plan = {'writerGuardMode': 'registered-v87', 'observedSchemaVersion': '87'}
        old = dict(zip(('sourceCommit', 'jarSha256'), singer.US_V86_ROLLBACK))
        verify = singer.registered_rollback_requires_h5_proof
        self.assertFalse(verify(plan, old, full, full))
        self.assertTrue(verify(plan, old, prefix, full))
        altered_prefix = [dict(prefix[0], checksum=1), *prefix[1:]]
        for arguments in (
            ({**plan, 'writerGuardMode':'transition'}, old, prefix, full),
            ({**plan, 'observedSchemaVersion':'86'}, old, prefix, full),
            (plan, {**old, 'sourceCommit':self.sha}, prefix, full),
            (plan, {**old, 'jarSha256':'a'*64}, prefix, full),
            (plan, old, prefix[:-1], full),
            (plan, old, altered_prefix, full),
            (plan, old, altered_prefix, [*altered_prefix, full[-1]]),
            (plan, old, prefix, [*prefix, dict(full[-1], checksum=1)]),
            (plan, old, prefix, [*prefix, dict(full[-1], script='V87__unknown.sql')]),
            (plan, old, prefix, [*full, dict(full[-1], version='88')]),
        ):
            with self.subTest(plan=arguments[0], previous=arguments[1], history=arguments[3][-1]), self.assertRaises(ValueError):
                verify(*arguments)

    def test_registered_legacy_rollback_requires_h5_and_matching_replica_watermark(self):
        jar, artifact = self.packaged_migrations(87)
        full = release_gate.us_release_history(jar, artifact, first_version=1)
        old_commit, old_jar = singer.US_V86_ROLLBACK
        previous = {'sourceCommit':old_commit, 'jarSha256':old_jar}
        role = {'activeCommit':old_commit, 'activeJarSha256':old_jar, 'openJar':True,
                'runningPid':1, 'lastExecStartPreExit':[0,0]}
        prev = {'previousJarSha256':old_jar}
        plan = dict(sourceCommit=self.sha, jarSha256='c'*64, observedSchemaVersion='87', writerGuardMode='registered-v87',
                    rollback={'A':{'api':prev}, 'B':{'api':prev, 'worker':prev}})
        registry = {str(i):'e'*64 for i in range(6)}
        self.root.joinpath('jdbc-artifacts.json').write_text(json.dumps(registry))
        guard = dict(**singer.V87_GUARD, baselineVersion='87', targetVersion='87', sourceCommit=self.sha,
                     candidateJarSha256=plan['jarSha256'], history=full[77:], registeredFiles=registry,
                     installRequired=False, liveFlywayVersion='87', liveFlywayRows=87, liveFlywaySha256=singer.US_V87_HISTORY_SHA256,
                     creditChecksPassed=31, observedWithReleaseCommit=old_commit, observedWithJarSha256=old_jar, roleReceipts={},
                     isolatedGuardReceiptSha256='d'*64)
        self.root.joinpath('registered-guard-restore.json').write_text(json.dumps(dict(
            activeGuardClass=guard['newGuardSha256'], registeredManifest=guard['manifestSha256'], registeredFilesVerified=6,
            driverVerified=True, roleSchemaVerified=['shared','api','worker'], creditChecks=31, creditChecksPassed=31, creditReadiness='PASS')))
        receipts = {}
        for node in singer.BOTH:
            ro = node=='B'
            roles = {'api':role, 'worker':role} if ro else {'api':role}
            guard['roleReceipts'][node] = dict(receiptSha256='f'*64, utc='test', verifiedRoles=sorted(roles))
            receipts[node] = dict(node=node, database='qingfeng_music', serverUuid=singer.US_DATABASES[node], readOnly=ro, superReadOnly=ro,
                                  history=guard['history'], flywayVersion=87, matchedFlywayRows=87, flywaySha256=guard['liveFlywaySha256'],
                                  failedMigrations=0, registeredFilesVerified=6, writerWrapperSha256=guard['wrapperSha256'],
                                  writerClassSha256=guard['newGuardSha256'], writerManifestSha256=guard['manifestSha256'], roles=roles,
                                  status='PASS', observedUtc='test', sourceCommit=old_commit, activeCommit=old_commit, activeJarSha256=old_jar,
                                  bContainsAWatermark=ro, h5Present=True, h5ForeignKeyVerified=True, aGtidWatermark=singer.US_DATABASES['A']+':1-50')
        def verify(changed_node=None, **changes):
            for node, receipt in receipts.items():
                observed = {**receipt, **changes} if node==changed_node else receipt
                self.root.joinpath(f'window-db-{node}.json').write_text(json.dumps(observed))
            with (patch.object(singer, 'checked_file'), patch.object(singer, 'inspect_artifact', return_value=previous),
                  patch.object(singer, 'us_release_history', return_value=full[:-1])):
                singer.verify_registered_guard(self.root, plan, guard, full, jar)
        verify()
        for node, change in (('A',{'h5Present':False}), ('B',{'h5ForeignKeyVerified':False}), ('A',{'aGtidWatermark':None}),
                             ('B',{'aGtidWatermark':singer.US_DATABASES['A']+':1-49'}), ('B',{'bContainsAWatermark':False}),
                             ('B',{'roles':{'api':role}}), ('B',{'activeJarSha256':'0'*64})):
            with self.subTest(node=node,change=change), self.assertRaises(ValueError):
                verify(node, **change)

    def test_v87_transition_separates_old_baseline_tested_guard_migration_and_rollback(self):
        old_hash, new_hash = '8'*64, '7'*64
        guard = {**singer.V87_GUARD, 'targetVersion':'87','windowStartVersion':'86',
                 'history':[{'version':str(n)} for n in range(78,88)],
                 'liveFlywaySha256':new_hash,'baselineHistorySha256':old_hash,'installedBaseline':singer.V86_REGISTERED}
        roles = {'api':{'runningPid':1,'lastExecStartPreExit':[0,0]}}
        old = dict(node='A',database='qingfeng_music',serverUuid=singer.US_DATABASES['A'],readOnly=False,superReadOnly=False,
                   history=guard['history'][:-1],flywayVersion=86,matchedFlywayRows=86,flywaySha256=old_hash,failedMigrations=0,
                   registeredFilesVerified=6,writerWrapperSha256=guard['wrapperSha256'],roles=roles,
                   writerManifestSha256=singer.V86_REGISTERED['manifestSha256'],writerClassSha256=singer.V86_REGISTERED['newGuardSha256'])
        dual = {**old,'writerManifestSha256':guard['manifestSha256'],'writerClassSha256':guard['newGuardSha256'],
                'verifiedRoles':['api'],'guardManifestSha256':guard['manifestSha256'],'guardSha256':guard['newGuardSha256'],
                'executedGuardRoles':['api'],'executedGuardSha256':guard['newGuardSha256'],'paymentPaused':True,'lyricsModel':'gpt-6.1-sol'}
        applied = {**dual,'history':guard['history'],'flywayVersion':87,'matchedFlywayRows':87,'flywaySha256':new_hash,
                   'primaryGtidSha256':'a'*64,'migratedVersions':['87'],'ddlLockConnectionId':42,
                   'ddlLockHeldDuringMigration':True,'ddlLockName':'qf_singer_schema_migration'}
        drained = dict(paymentPaused=True,newWorkIntakePaused=True,drained=True,inFlightWrites=0,writeTransactionCounts=[2,0,0])
        def verify(phase,obs,window=guard):
            return singer.check_transition_observations(phase,'A',obs,window,None)
        verify('baseline',old)
        verify('verify-writer-guards',dual)
        verify('quiesce-writers',drained)
        self.assertEqual(verify('migration-and-replica',applied),applied['primaryGtidSha256'])
        verify('verify-post-migration-guards',applied)
        rollback_window={**guard,'windowStartVersion':'87'}
        verify('baseline',applied,rollback_window)
        verify('verify-rollback-compatibility',applied,rollback_window)
        for phase, bad in [('baseline',dual),('verify-writer-guards',old),('verify-writer-guards',{**dual,'executedGuardRoles':[]}),
                           ('quiesce-writers',{**drained,'writeTransactionCounts':[1,0]}),
                           ('migration-and-replica',{**applied,'ddlLockHeldDuringMigration':False}),
                           ('migration-and-replica',{**applied,'migratedVersions':[]}),('verify-post-migration-guards',dual)]:
            with self.subTest(phase=phase), self.assertRaises((ValueError, RuntimeError)):
                verify(phase,bad)
        with self.assertRaises(ValueError):
            verify('baseline',old,rollback_window)

        phase='verify-rollback-compatibility'
        old_executed = {**dual, **old, 'guardSha256':old['writerClassSha256'],
                        'guardManifestSha256':old['writerManifestSha256'],'executedGuardSha256':old['writerClassSha256']}
        for version,mode,obs in ((86,'baseline',old_executed),(86,'transition',dual),(87,'transition',applied)):
            window={**guard,'recoveryDatabase':{'version':version,'guardMode':mode}}
            singer.check_transition_observations(phase,'A',obs,window,None,action='rollback')
            with self.assertRaises((ValueError,RuntimeError)):
                singer.check_transition_observations(phase,'A',{**obs,'executedGuardSha256':'0'*64},window,None,action='rollback')
        wrong_pair={**guard,'recoveryDatabase':{'version':86,'guardMode':'baseline'}}
        for observation in (dual,applied,{**old_executed,'history':guard['history']}):
            with self.assertRaises((ValueError,RuntimeError)):
                singer.check_transition_observations(phase,'A',observation,wrong_pair,None,action='rollback')

    def test_only_recovery_verification_exports_the_observed_approved_pair(self):
        phase='verify-rollback-compatibility'
        guard={'targetVersion':'87','installedBaseline':singer.V86_REGISTERED,
               'recoveryDatabase':{'version':86,'guardMode':'transition'}}
        plan={'workbench':'/fake-workbench','workbenchSha256':'1'*64,'profile':'test',
              'timeoutSeconds':15,'sourceCommit':self.sha,'jarSha256':'2'*64}
        packet=self.root/'verify.sh';packet.write_text('true')
        token='3'*40
        def read(node):
            receipt=dict(node=node,phase=phase,sourceCommit=self.sha,jarSha256=plan['jarSha256'],
                         owner=token,status='PASS',observations={'fake':True})
            return types.SimpleNamespace(stdout=json.dumps({'exit_code':0,'stdout':json.dumps(receipt)}))
        with (patch.object(singer,'checked_file'),patch.object(singer,'packets',return_value=[('A',packet),('B',packet)]),
              patch.object(singer,'check_transition_observations'),patch.object(subprocess,'run',side_effect=[read('A'),read('B')]) as remote,
              patch('builtins.print')):
            singer.execute_phase('rollback',phase,plan,self.root,token,guard)
            for call in remote.call_args_list:
                self.assertIn('export QF_DB_EXPECT_VERSION=86 QF_DB_GUARD_MODE=transition\n',call.args[0][-1])
        for invalid in ({'version':87,'guardMode':'baseline'},{'version':'86','guardMode':'baseline'},
                        {'version':86,'guardMode':'transition\nother'},{'version':86},None):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError), patch.object(subprocess,'run') as remote:
                singer.execute_phase('rollback',phase,plan,self.root,token,{**guard,'recoveryDatabase':invalid})
            remote.assert_not_called()
        for action,step in (('deploy',phase),('rollback','migration-and-replica'),('prestage','baseline')):
            self.assertIsNone(singer.recovery_database(action,step,guard))
        registered={**guard,'installedBaseline':None}
        with self.assertRaises(ValueError):
            singer.recovery_database('rollback',phase,registered)
        self.assertEqual(singer.recovery_database('rollback',phase,{**registered,'recoveryDatabase':{'version':87,'guardMode':'transition'}}),(87,'transition'))

    def test_v86_requires_actual_guard_complete_flyway_and_business_receipts(self):
        guard = {**singer.V86_REGISTERED, 'targetVersion':'86', 'windowStartVersion':'86',
                 'history':[{'version':str(i)} for i in range(78,87)], 'liveFlywaySha256':'c'*64,
                 'observedWithReleaseCommit':'d'*40, 'observedWithJarSha256':'e'*64}
        roles = {'api': {'lastExecStartPreExit':[0,0],'runningPid':7}, 'worker':{'lastExecStartPreExit':[0,0],'runningPid':8}}
        obs = dict(database='qingfeng_music', node='B', serverUuid=singer.US_DATABASES['B'], readOnly=True, superReadOnly=True,
                   matchedFlywayRows=86, flywayVersion=86, flywaySha256=guard['liveFlywaySha256'], failedMigrations=0,
                   bContainsAWatermark=True, registeredFilesVerified=6, roles=roles, history=guard['history'],
                   writerClassSha256=guard['newGuardSha256'], writerManifestSha256=guard['manifestSha256'], writerWrapperSha256=guard['wrapperSha256'])
        singer.check_transition_observations('baseline','B',obs,guard,None)
        for change in ({'history':guard['history'][:-2]}, {'matchedFlywayRows':84}, {'flywaySha256':'0'*64},
                       {'writerClassSha256':'0'*64}, {'roles':{'api':roles['api']}}, {'bContainsAWatermark':False}):
            with self.subTest(change=change), self.assertRaises((ValueError, RuntimeError)):
                singer.check_transition_observations('baseline','B',{**obs,**change},guard,None)
        counts = {k:3 for k in ('payment_order','credit_ledger','music_work')}
        live = dict(preserved=True,schemaUnchanged=True,observedNode='B',stableFieldsSha256='a'*64,countsBefore=counts,countsAfter=counts)
        singer.check_transition_observations('verify-post-release-records','B',live,guard,None)
        with self.assertRaises(RuntimeError):
            singer.check_transition_observations('verify-post-release-records','B',{**live,'countsAfter':{**counts,'music_work':2}},guard,None)
        role={'previousJarSha256':guard['observedWithJarSha256']}
        plan=dict(sourceCommit=self.sha,jarSha256='f'*64,contractSha256='a'*64,rollback={'A':{'api':role},'B':{'api':role,'worker':role}})
        rows={k:{'rows':1,'sha256':'1'*64} for k in ('orders','credit_ledger','works','accounts','batches','periods','media_assets','media_selections')}
        rows['history']={'rows':86,'sha256':'2'*64}
        signed=hashlib.sha256(release_gate.json_bytes(rows)).hexdigest()
        proof=dict(candidateJarSha256=plan['jarSha256'],candidateCommit=self.sha,contractSha256=plan['contractSha256'],
                   rollbackJarSha256=role['previousJarSha256'],rollbackCommit=guard['observedWithReleaseCommit'],
                   schemaVersion='86',guardSha256=guard['newGuardSha256'],liveWriterClassSha256=guard['newGuardSha256'],
                   paymentPaused=True,beforeRecordsSha256=signed,afterRecordsSha256=signed,activeWindowCredits=100,
                   candidateBalance=116,rollbackBalance=116,futureAndExpiredExcluded=True,fullyMatchedLiveFlywayRows=86,
                   activeGuardCreditChecksPassed=31,retainedRows=rows,
                   completedOrderCreditLink=dict(status='PAID',batchState='ACTIVE',orderCredits='5',ledgerCredit='5',grantedBatch='5'),
                   savedAudio=dict(listStatus=200,selectionStatus=200,streamStatus=200,bytes=1644,sha256='8'*64))
        path=self.root/'rollback-proof.json'
        def check(**changes):
            path.write_text(json.dumps({**proof,**changes}))
            singer.verify_rollback_proof(self.root,{**plan,'rollbackProofSha256':singer.digest(path)},guard)
        check()
        for change in ({'rollbackCommit':'0'*40}, {'schemaVersion':'84'}, {'retainedRows':{**rows,'orders':{'rows':0}}},
                       {'rollbackBalance':16}, {'completedOrderCreditLink':{}}, {'savedAudio':{}}, {'contractSha256':'9'*64}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                check(**change)

        # Repeat on the registered V87 schema with the known V86 rollback application.
        old_commit, old_jar = singer.US_V86_ROLLBACK
        guard.update(**singer.V87_GUARD, targetVersion='87', observedWithReleaseCommit=old_commit,
                     observedWithJarSha256=old_jar)
        plan.update(writerGuardMode='registered-v87', observedSchemaVersion='87')
        role['previousJarSha256'] = old_jar
        rows['history']['rows'] = 87
        for table in ('stripe_membership_checkout', 'stripe_membership_receipt_check', 'paypal_membership_checkout',
                      'paypal_checkout_lifecycle', 'paypal_checkout_refund', 'wechat_h5_payment'):
            rows[table] = {'rows':1, 'sha256':'2'*64}
        signed = hashlib.sha256(release_gate.json_bytes(rows)).hexdigest()
        fields = dict.fromkeys(('order_id', 'merchant', 'environment', 'return_url', 'confirmation_at',
                                'checkout_url', 'cancel_requested', 'next_check'), '8'*64)
        stages = {'candidate-v87':200, 'rollback-v87':404, 'resumed-v87':200}
        proof.update(schemaVersion='87', guardSha256=guard['newGuardSha256'], liveWriterClassSha256=guard['newGuardSha256'],
                     rollbackCommit=old_commit, rollbackJarSha256=old_jar, beforeRecordsSha256=signed, afterRecordsSha256=signed,
                     fullyMatchedLiveFlywayRows=87, protectedH5FieldSha256=fields, h5OrderApiByStage=stages, resumedBalance=116)
        check()
        for change in ({'protectedH5FieldSha256':None}, {'protectedH5FieldSha256':{}},
                       {'protectedH5FieldSha256':{**fields, 'merchant':1}}, {'protectedH5FieldSha256':{**fields, 'order_id':'x'}},
                       {'h5OrderApiByStage':{**stages, 'rollback-v87':200}}, {'resumedBalance':16},
                       {'fullyMatchedLiveFlywayRows':86}, {'rollbackJarSha256':'b'*64}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                check(**change)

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

    def test_login_only_phases_preserve_paid_intake_and_leave_worker_untouched(self):
        plan = {'publicCanaryMode': 'read-only-login', 'releaseMode': 'strict'}
        phases = singer.window_phases('deploy', plan)
        self.assertEqual(phases, tuple(phase for phase in singer.PHASES['deploy'] if phase not in
                         ('hold-new-requests', 'quiesce-writers', 'drain-worker', 'switch-worker-b', 'verify-worker-b')))
        rollback = singer.window_phases('rollback', plan)
        self.assertEqual(rollback, tuple(phase for phase in singer.PHASES['rollback'] if phase not in
                         ('pause-new-requests', 'drain-worker', 'restore-worker-b', 'verify-old-worker-b')))
        for phase in ('backup-and-restore-drill', 'verify-writer-guards', 'migration-and-replica',
                      'verify-post-migration-guards', 'verify-public-a', 'verify-b', 'accept'):
            self.assertIn(phase, phases)
        with self.assertRaisesRegex(ValueError, 'cannot pause'):
            singer.window_phases('pause', plan)
        with self.assertRaisesRegex(ValueError, 'outside'):
            singer.execute_phase('deploy', 'hold-new-requests', plan, self.root, 'token')

    def test_login_only_failed_a_verifies_peer_before_restoring_only_a(self):
        alb = self.root / 'alb'
        alb.write_text('# tested controller')
        plan = {'publicCanaryMode':'read-only-login', 'albController':str(alb), 'albSha256':singer.digest(alb)}
        with patch.object(singer, 'owner', return_value='token'), patch.object(singer, 'execute_phase') as execute, \
                patch.object(singer, 'require_drained', side_effect=[RuntimeError('still warm'), None]), \
                patch.object(singer.subprocess, 'run') as run:
            singer.revert_failed_a(plan, self.root, self.root, 'token', None, False)
            self.assertEqual([c.args[1] for c in execute.call_args_list], [
                'drain-a', 'verify-rollback-compatibility', 'restore-api-and-web-a', 'verify-old-a'])
            self.assertTrue(execute.call_args_list[1].kwargs['recovery_peer_only'])
            self.assertEqual([c.args[0][-2:] for c in run.call_args_list], [['dry-restore', 'A'], ['restore', 'A']])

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
            with self.assertRaisesRegex(RuntimeError, 'purchase policy'):
                singer.public_canary(self.root, {**plan, 'paymentNewOrders': True}, result['owner'])
        result['paymentNewOrders'] = True
        result['steps']['ordersOpen'] = result['steps'].pop('ordersClosed')
        with patch.object(subprocess, 'check_output', return_value=json.dumps(result)):
            singer.public_canary(self.root, {**plan, 'paymentNewOrders': True}, result['owner'])
            with self.assertRaisesRegex(RuntimeError, 'purchase policy'):
                singer.public_canary(self.root, plan, result['owner'])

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

    def test_approved_purchases_reopen_only_after_migration_and_a_canary(self):
        guard = {'history': [], 'windowStartVersion': '86', 'targetVersion': '87'}
        opened = {'paymentPaused': False, 'lyricsModel': 'gpt-6.1-sol'}
        closed = {**opened, 'paymentPaused': True}
        for phase in ('verify-b', 'accept'):
            singer.check_transition_observations(phase, 'B', opened, guard, None,
                                                action='deploy', payment_new_orders=True)
            for bad, authorized in ((opened, False), (closed, True)):
                with self.subTest(phase=phase, authorized=authorized), self.assertRaises(RuntimeError):
                    singer.check_transition_observations(phase, 'B', bad, guard, None,
                                                        action='deploy', payment_new_orders=authorized)
        for action, phase in (('deploy', 'verify-a'), ('deploy', 'verify-worker-b'),
                              ('rollback', 'verify-old-a'), ('rollback', 'verify-old-b'),
                              ('rollback', 'verify-old-worker-b')):
            singer.check_transition_observations(phase, 'B', closed, guard, None,
                                                action=action, payment_new_orders=True)
            with self.subTest(phase=phase), self.assertRaises(RuntimeError):
                singer.check_transition_observations(phase, 'B', opened, guard, None,
                                                    action=action, payment_new_orders=True)
        drained = dict(opened, newWorkIntakePaused=True, drained=True,
                       inFlightWrites=0, writeTransactionCounts=[0, 0])
        with self.assertRaisesRegex(RuntimeError, 'have not drained'):
            singer.check_transition_observations('quiesce-writers', 'A', drained, guard, None,
                                                action='deploy', payment_new_orders=True)
        for invalid in ('true', 1, None):
            with self.assertRaises(ValueError):
                singer.check_transition_observations('accept', 'A', opened, guard, None,
                                                    action='deploy', payment_new_orders=invalid)

    def test_explicit_lyrics_model_pin_preserves_real_model_checks(self):
        plan = {'expectedLyricsModel': 'gpt-6.2-sol'}
        model = singer.approved_lyrics_model(plan)
        self.assertEqual(model, 'gpt-6.2-sol')
        self.assertEqual(singer.approved_lyrics_model({}), 'gpt-6.1-sol')
        guard = {'history': [], 'windowStartVersion': '84',
                 'newGuardSha256': 'a' * 64, 'manifestSha256': 'b' * 64}
        roles = {'history': [], 'verifiedRoles': ['api'], 'guardSha256': 'a' * 64,
                 'guardManifestSha256': 'b' * 64, 'paymentPaused': True, 'lyricsModel': model}
        phases = ('verify-writer-guards', 'verify-post-migration-guards', 'verify-rollback-compatibility',
                  'verify-a', 'verify-b', 'verify-worker-b', 'verify-old-a', 'verify-old-b',
                  'verify-old-worker-b', 'accept')
        for phase in phases:
            with self.subTest(phase=phase):
                singer.check_transition_observations(phase, 'A', roles, guard, None,
                                                     expected_lyrics_model=model)
                with self.assertRaises(RuntimeError):
                    singer.check_transition_observations(phase, 'A', {**roles, 'lyricsModel': 'gpt-6.1-sol'},
                                                         guard, None, expected_lyrics_model=model)
                with self.assertRaises(RuntimeError):
                    singer.check_transition_observations(phase, 'A', roles, guard, None)
        for invalid in (None, '', 'gpt-6.3-sol', 1, True, []):
            with self.subTest(invalid=invalid), self.assertRaisesRegex(ValueError, 'expectedLyricsModel'):
                singer.approved_lyrics_model({'expectedLyricsModel': invalid})
            with self.assertRaisesRegex(ValueError, 'expectedLyricsModel'):
                singer.check_transition_observations('accept', 'A', roles, guard, None,
                                                     expected_lyrics_model=invalid)
            with self.assertRaisesRegex(ValueError, 'expectedLyricsModel'):
                singer.execute_phase('deploy', 'stage-both', {'expectedLyricsModel': invalid},
                                     self.root, 'c' * 40)

    def test_wrong_packet_and_unhealthy_peer_stop(self):
        packet = self.root / 'pause' / 'baseline-A.sh'
        packet.parent.mkdir()
        packet.write_text('read-only')
        with self.assertRaises(ValueError):
            list(singer.packets(self.root, 'pause', 'baseline', {'packets': {'pause/baseline-A.sh': '0' * 64}}))
        with patch.object(subprocess, 'check_output', return_value="members {'A': (0, 'Available'), 'B': (100, 'Available')} unhealthy ['B'] unused-at-zero []"):
            with self.assertRaises(RuntimeError):
                singer.require_drained(Path('unused'), 'A')

    @unittest.skipIf(os.name == 'nt', 'Requires Linux /proc file-descriptor symlinks')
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
            (fds / '8').unlink()
            with patch.object(rollback.time, 'sleep', side_effect=lambda _: (fds / '8').symlink_to(candidate_jar)) as sleep:
                rollback.apply_version(plan, 'A', 'api', self.sha, forward=True, run=run)
                sleep.assert_called_once_with(1)
            (fds / '8').unlink()
            (fds / '8').symlink_to(jar)
            with patch.object(rollback.time, 'sleep'), self.assertRaisesRegex(RuntimeError, 'approved JAR'):
                rollback.apply_version(plan, 'A', 'api', self.sha, forward=True, run=run)
            config.write_bytes(b'changed by someone else')
            with self.assertRaises(ValueError):
                rollback.restore(plan, 'A', 'api', self.sha, run)
            self.assertEqual(config.read_bytes(), b'changed by someone else')
            plan['files'][0]['path'] = str(marker)
            with self.assertRaises(ValueError):
                rollback.restore(plan, 'A', 'api', self.sha, run)
            self.assertEqual(marker.read_bytes(), b'order/ledger/work')
