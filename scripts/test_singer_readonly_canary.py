"""A read-only release needs exact isolated artifacts and current, independently witnessed A results."""
import copy
import datetime as dt
import hashlib
from email.message import Message
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
import uuid
from unittest.mock import patch

import singer_login_canary as probe
import singer_readonly_canary as check

spec = importlib.util.spec_from_file_location('singer_release', Path(__file__).with_name('singer-release.py'))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)


class ReadOnlyReleaseTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.window = self.root / 'window'
        self.window.mkdir()
        (self.root / 'evidence').mkdir()
        self.offers = {k: dict(amount='0.01' if k == 'paypal' else '0.50',
                         currency='GBP' if k == 'wechat_pay' else 'USD', credits=1, maximumPurchases=1)
                       for k in ('card', 'apple_pay', 'wechat_pay', 'paypal')}
        self.plan = dict(publicCanaryMode=check.MODE, paymentNewOrders=True, canaryMaxCredits=0,
                         privateOfferOwnerSha256='d' * 64, ordinaryCatalogBaselineSha256='e' * 64,
                         canaryRequestId=str(uuid.uuid4()), privateOfferQuotes=self.offers,
                         sourceCommit='a' * 40, jarSha256='b' * 64)
        self.base = {k: self.plan[k] for k in ('sourceCommit', 'jarSha256')}
        accounts = dict.fromkeys(('distinctCreators', 'firstLibraryOwnOnly', 'secondLibraryOwnOnly',
                                  'firstHistoryOwnOnly', 'secondHistoryEmpty'), True)
        self.database = str(uuid.uuid4())
        self.private = dict(targetDatabaseUuid=self.database, distinctLocalAccounts=True, actorsHaveNoPaidMembership=True,
                            jarRehashedAfter=True, createdOrders=0, ledgerDelta=0, paidMembershipDelta=0,
                            externalGatewayNetworkCalls=0, checkoutRequestsSent=0, before={'orders':0}, after={'orders':0},
                            modes={'active':dict(expiryActive=True, privateOffers=self.offers)})
        catalog_hash = self.proof('privateCatalogEvidence', self.private)
        run = dict(jarRehashedAfterBrowser=True, ownedProcessesStopped=True)
        self.phone = dict(**run, database={'uuid':self.database}, privateCatalogEvidenceSha256=catalog_hash,
                          browserResult=dict(engine='webkit', twoAuthenticatedAccounts=accounts,
                             lyrics={'restoredAfterReload':True}, playback={'playedSeconds':0.3},
                             download=dict(before=49, after=34, repeat=34, price=15)))
        self.song = dict(origin='GENERATED', states=['SUCCEEDED'], play={'played':0.5}, sha256='3'*64,
                        mediaBytes=421, supplier=dict(submitted=1, byteSize=421, sha256='3'*64),
                        balanceBefore=49, balanceAfter=29)
        self.generation = dict(**run, browserResult=dict(engine='webkit', generatedWork=self.song),
                               ledgerAudit=dict(musicDebits=1, downloadDebits=1, orderWrites=0, sourceSha256='4'*64))
        self.proof('coreEvidence', self.phone)
        self.proof('generationEvidence', self.generation)
        self.now = dt.datetime.now(dt.timezone.utc)
        self.steps = {
            'publicAccess':dict(status='PASS', httpsStatus=200),
            'authenticationBoundary':dict(status='PASS', anonymousAuthenticated=False, protectedStatus=401),
            'normalBusiness':dict(status='PASS', limited=False, monthly=True, annual=True),
            'privateCatalog':dict(status='PASS', source='candidate-services-read-only',
                                 ownerSha256=self.plan['privateOfferOwnerSha256'], offers=self.offers,
                                 expiresAt=(self.now + dt.timedelta(minutes=20)).isoformat()),
            'ordinaryCatalog':dict(status='PASS', source='candidate-services-read-only', ownerSha256='1'*64,
                                  memberPacks=True, privateOffers=0, catalogSha256=self.plan['ordinaryCatalogBaselineSha256'])}
        self.zeros = dict(productionGeneration=False, paymentOrderWrites=0, creditDebits=0)
        self.owner = 'c' * 40
        self.receipt = dict(**self.base, **self.zeros, mode=check.MODE, steps=self.steps, owner=self.owner,
                            paymentNewOrders=True, node='A', officialHost='cheerfulmusic.com', status='PASS',
                            requestId=self.plan['canaryRequestId'], startedAt=self.now.isoformat(), completedAt=self.now.isoformat())
        runner = self.window / 'public-canary.py'
        runner.write_text('# test input\n')
        self.plan['publicCanarySha256'] = release.digest(runner)

    def proof(self, name, fields):
        relative = 'evidence/' + name + '.json'
        raw = json.dumps({**self.base, 'result':'PASS', **fields}).encode()
        (self.root / relative).write_bytes(raw)
        digest = hashlib.sha256(raw).hexdigest()
        self.plan[name+'Path'], self.plan[name+'Sha256'] = relative, digest
        return digest

    def test_payment_only_and_default_full_are_distinct(self):
        with patch.object(release.subprocess, 'check_output', return_value=json.dumps(self.receipt)):
            result = release.public_canary(self.window, self.plan, self.owner)
            self.assertNotIn('creationId', result)
            full = self.plan.copy()
            del full['publicCanaryMode']
            with self.assertRaises(ValueError):
                release.public_canary(self.window, full, self.owner)
        for key, value in (('canaryMaxCredits', 20), ('canaryMaxCredits', False), ('paymentNewOrders', False),
                           ('publicCanaryMode', 'unknown'), ('privateOfferOwnerSha256', ''), ('canaryRequestId', 'bad')):
            with self.subTest(key=key), self.assertRaises(ValueError):
                check.verify_plan(self.window, {**self.plan, key:value})

    def test_missing_stale_or_substituted_artifacts_are_rejected(self):
        for name in ('coreEvidence', 'generationEvidence', 'privateCatalogEvidence'):
            with self.subTest(name=name), self.assertRaises(ValueError):
                check.verify_plan(self.window, {**self.plan, name+'Sha256':'0'*64})
        self.proof('generationEvidence', {**self.generation, 'jarSha256':'8'*64})
        with self.assertRaises(ValueError):
            check.verify_plan(self.window, self.plan)
        self.proof('generationEvidence', self.generation)
        self.phone['browserResult']['twoAuthenticatedAccounts']['distinctCreators'] = False
        self.proof('coreEvidence', self.phone)
        with self.assertRaises(ValueError):
            check.verify_plan(self.window, self.plan)

    def test_generation_and_financial_proofs_require_measured_results(self):
        self.generation['ledgerAudit']['musicDebits'] = 2
        self.proof('generationEvidence', self.generation)
        with self.assertRaises(ValueError):
            check.verify_plan(self.window, self.plan)
        self.generation['ledgerAudit']['musicDebits'] = 1
        self.proof('generationEvidence', self.generation)
        self.private['createdOrders'] = 1
        self.phone['privateCatalogEvidenceSha256'] = self.proof('privateCatalogEvidence', self.private)
        self.proof('coreEvidence', self.phone)
        with self.assertRaises(ValueError):
            check.verify_plan(self.window, self.plan)

    def test_no_writing_or_substituting_music_passes(self):
        for key, value in (('creationId', 'fake'), ('productionGeneration', True), ('paymentOrderWrites', 1),
                           ('creditDebits', False), ('mode', 'live'), ('requestId', str(uuid.uuid4()))):
            with self.subTest(key=key), self.assertRaises(ValueError):
                check.verify_receipt(self.plan, {**self.receipt, key:value}, self.now)
        for name, field, value in (('authenticationBoundary','protectedStatus',200), ('publicAccess','httpsStatus',302),
                ('normalBusiness','limited',True), ('privateCatalog','ownerSha256','2'*64), ('privateCatalog','offers',{}),
                ('privateCatalog','expiresAt',self.now.isoformat()), ('ordinaryCatalog','ownerSha256','d'*64),
                ('ordinaryCatalog','privateOffers',1), ('ordinaryCatalog','catalogSha256','8'*64)):
            receipt = copy.deepcopy(self.receipt)
            receipt['steps'][name][field] = value
            with self.subTest(name=name, field=field), self.assertRaises(ValueError):
                check.verify_receipt(self.plan, receipt, self.now)
        with self.assertRaises(ValueError):
            check.verify_receipt(self.plan, {**self.receipt, 'steps':{**self.steps, 'generation':{'status':'PASS'}}}, self.now)

    def test_independent_a_observation_is_required(self):
        raw = json.dumps({k:self.steps[k] for k in check.CATALOG_STEPS}, sort_keys=True, separators=(',', ':')).encode()
        node = dict(**self.zeros, canaryMode=check.MODE, witnessedPhases=['begin','end'],
                    catalogEvidenceSha256=hashlib.sha256(raw).hexdigest())
        check.verify_node(node, self.receipt)
        for key, value in (('witnessedPhases',['begin']), ('creditDebits',1), ('catalogEvidenceSha256','2'*64)):
            with self.subTest(key=key), self.assertRaises(ValueError):
                check.verify_node({**node, key:value}, self.receipt)


    def test_strict_login_plan_needs_exact_isolated_auth_evidence(self):
        plan = dict(self.plan, publicCanaryMode=check.LOGIN, releaseMode='strict',
                    operatorCommit='a' * 40, candidateRef='refs/tags/singer-production-' + self.plan['sourceCommit'],
                    localGoogleEnabled=False, loginCanaryAsset=dict(path='/assets/main.js', sha256='e'*64),
                    writerGuardMode='registered-v87', observedSchemaVersion='87', requiresExclusiveDdl=False,
                    generationNewRequests=True, selfHostedOwnerBaselineSha256='b'*64,
                    unchangedWorker=dict(mainPid=100, invocationId='d'*32, jarSha256='c'*64),
                    rollback={'B': {'worker': {'previousJarSha256': 'c'*64}}})
        log_path = 'evidence/login-tests.log'
        log = b'isolated auth test output\n'
        (self.root / log_path).write_bytes(log)
        fields = dict(environment='isolated', testLogPath=log_path, testLogSha256=hashlib.sha256(log).hexdigest(),
                      cases=dict.fromkeys(check.LOGIN_CASES, 'PASS'))
        self.proof('loginAcceptanceEvidence', fields)
        plan.update({k: self.plan[k] for k in ('loginAcceptanceEvidencePath', 'loginAcceptanceEvidenceSha256')})
        check.verify_plan(self.window, plan)
        for field, invalid in (('releaseMode', 'standard'), ('candidateRef', 'refs/heads/main'),
                               ('canaryMaxCredits', False), ('localGoogleEnabled', None)):
            with self.subTest(field=field), self.assertRaises(ValueError):
                check.verify_plan(self.window, {**plan, field: invalid})
        (self.root / log_path).write_bytes(b'changed')
        with self.assertRaises(ValueError):
            check.verify_plan(self.window, plan)
        (self.root / log_path).write_bytes(log)
        fields['cases']['cloudUnknownCannotRegister'] = 'SKIP'
        self.proof('loginAcceptanceEvidence', fields)
        plan['loginAcceptanceEvidenceSha256'] = self.plan['loginAcceptanceEvidenceSha256']
        with self.assertRaises(ValueError):
            check.verify_plan(self.window, plan)

    def test_login_scope_excludes_discovery_finance_and_migrations(self):
        auth = 'Qingfeng_AI_Music/qf-server/src/main/java/com/qingfeng/music/server/security/NewRegistrationRollout.java'
        classification = dict(changedPaths={auth: 'strict'}, databaseChanges=[])
        check.verify_login_artifact_scope(classification)
        for extra in ('Qingfeng_AI_Music_VUE/src/modules/artist/pages/DiscoverPage.vue',
                      'Qingfeng_AI_Music/qf-server/src/main/java/com/qingfeng/music/server/payments/Payments.java',
                      'Qingfeng_AI_Music/qf-server/src/main/resources/db/migration/V88__guard.sql'):
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                check.verify_login_artifact_scope(dict(classification, changedPaths={auth: 'strict', extra: 'strict'}))
        with self.assertRaises(ValueError):
            check.verify_login_artifact_scope(dict(classification, databaseChanges=[auth]))

    def test_strict_login_smoke_requires_witness_runtime_and_zero_writes(self):
        plan = dict(self.plan, publicCanaryMode=check.LOGIN, localGoogleEnabled=False)
        no_writes = dict(self.zeros, accountWrites=0, registrationRewardGrants=0, verificationMessagesSent=0)
        status = dict(status='PASS', authenticated=False, noStore=True)
        steps = {
            'publicAccess': dict(status='PASS', httpsStatus=200, candidateAssetsVerified=True),
            'nativeEmail': dict(status, emailCodeEnabled=True, emailCodePreferred=True),
            'google': dict(status, enabled=True), 'hostedCloud': dict(status, enabled=True),
            'authenticationBoundary': dict(status='PASS', protectedStatus=401),
        }
        receipt = dict(self.receipt, **no_writes, mode=check.LOGIN, steps=steps)
        check.verify_login_receipt(plan, receipt)
        for step, key, invalid in (('nativeEmail', 'emailCodePreferred', False),
                                   ('hostedCloud', 'enabled', False), ('google', 'noStore', False),
                                   ('authenticationBoundary', 'protectedStatus', 200)):
            with self.subTest(step=step), self.assertRaises(ValueError):
                check.verify_login_receipt(plan, {**receipt, 'steps': {**steps, step: {**steps[step], key: invalid}}})
        for field in ('accountWrites', 'registrationRewardGrants', 'verificationMessagesSent', 'creditDebits'):
            with self.subTest(field=field), self.assertRaises(ValueError):
                check.verify_login_receipt(plan, dict(receipt, **{field: 1}))
        node = dict(no_writes, canaryMode=check.LOGIN, witnessedPhases=list(check.LOGIN_WITNESSES),
                    sharedLoginState=True, cloudRouting=True, selfHostedEmailReady=True,
                    registrationPercentage=0, localGoogleEnabled=False)
        check.verify_login_node(plan, node)
        for field, invalid in (('registrationPercentage', 5), ('witnessedPhases', ['begin', 'end']),
                               ('sharedLoginState', False), ('localGoogleEnabled', True)):
            with self.subTest(field=field), self.assertRaises(ValueError):
                check.verify_login_node(plan, {**node, field: invalid})


    def test_continuous_login_window_requires_known_v87_guard_and_running_worker(self):
        worker = dict(mainPid=100, invocationId='a' * 32, jarSha256='b' * 64)
        plan = dict(self.plan, writerGuardMode='registered-v87', observedSchemaVersion='87',
                    requiresExclusiveDdl=False, generationNewRequests=True, unchangedWorker=worker,
                    selfHostedOwnerBaselineSha256='c' * 64, productionCommit='a' * 40,
                    rollback={'B': {'worker': {'previousJarSha256': 'b' * 64}}})
        check.verify_login_window(plan)
        for field, invalid in (('requiresExclusiveDdl', True), ('observedSchemaVersion', '86'),
                               ('writerGuardMode', 'transition-v86-v87'), ('workerBeforePublicA', True),
                               ('generationNewRequests', 'true'), ('unchangedWorker', {'mainPid': 1})):
            with self.subTest(field=field), self.assertRaises(ValueError):
                check.verify_login_window({**plan, field: invalid})
        node = dict(paymentPaused=False, newWorkIntakePaused=False, registrationPercentage=0,
                    selfHostedOwnerSha256=plan['selfHostedOwnerBaselineSha256'],
                    unchangedWorker=dict(worker, healthy=True, openedJar=True, accepting=True, sourceCommit='a'*40))
        check.verify_login_continuity(plan, node, 'A')
        check.verify_login_continuity(plan, node, 'B', rollback=True)
        for field, invalid in (('paymentPaused', True), ('newWorkIntakePaused', True),
                               ('registrationPercentage', 5), ('selfHostedOwnerSha256', 'd'*64),
                               ('unchangedWorker', dict(node['unchangedWorker'], invocationId='e'*32)),
                               ('unchangedWorker', dict(node['unchangedWorker'], accepting=False))):
            with self.subTest(field=field, invalid=invalid), self.assertRaises(ValueError):
                check.verify_login_continuity(plan, {**node, field: invalid}, 'B', rollback=True)

    def test_login_backup_requires_isolated_restore_without_production_socket(self):
        plan = dict(rollback={'A': {'api': {'previousJarSha256': 'b' * 64}}})
        seen = dict(appSha256='b'*64, runtimeBackup='/data/f9-snapshot',
                    databaseRestore=dict(stage='ISOLATED_RESTORE_PASS', allRowValuesExact=True,
                                         productionSocketAccess=False, manifestSha256='a'*64, cipherSha256='b'*64))
        check.verify_login_backup(plan, seen, 'A')
        for field, value in (('allRowValuesExact', False), ('productionSocketAccess', True), ('cipherSha256', None)):
            with self.subTest(field=field), self.assertRaises(ValueError):
                check.verify_login_backup(plan, dict(seen, databaseRestore={**seen['databaseRestore'], field:value}), 'A')

    def test_probe_keeps_public_request_scope_and_witness_order(self):
        asset_path = '/assets/main.js'
        asset_body = b'release-asset'
        html = Message()
        html['Content-Type'] = 'text/html'
        api = Message()
        api['Content-Type'] = 'application/json'
        api['Cache-Control'] = 'max-age=0, no-store'
        native = (200, api, json.dumps(dict(authenticated=False, emailCodeEnabled=True, emailCodePreferred=True)).encode())
        enabled = (200, api, b'{"authenticated":false,"enabled":true}')
        response = [(200, html, asset_path.encode()), (200, Message(), asset_body),
                    native, enabled, enabled, (401, api, b''), native]
        asset = dict(path=asset_path, sha256=hashlib.sha256(asset_body).hexdigest())
        plan = dict(self.plan, loginCanaryAsset=asset)
        with patch.object(probe, 'get', side_effect=response) as client:
            result = probe.observe(plan, 'anonymous-cookie', object())
        self.assertEqual(set(result), set(check.LOGIN_STEPS))
        self.assertTrue(result['nativeEmail']['noStore'])
        self.assertEqual([args.args[3]['rc_phase'] for args in client.call_args_list[2:]], list(check.LOGIN_WITNESSES))
        self.assertEqual([args.args[1] for args in client.call_args_list], ['/', asset_path, *probe.PROBES.values()])
        with patch.object(probe, 'get', side_effect=response), self.assertRaises(ValueError):
            probe.observe(dict(plan, loginCanaryAsset=dict(asset, sha256='f'*64)), 'anonymous-cookie', object())


if __name__ == '__main__':
    unittest.main()
