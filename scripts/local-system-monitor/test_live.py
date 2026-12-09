import io
import json
import sqlite3
import unittest
from unittest.mock import MagicMock, patch
import live


class MonitorTests(unittest.TestCase):
    def test_probe_validates_payload_with_one_request(self):
        for body, discovery, expected in [
            (b'{"status":"UP"}',False,True),(b'{"status":"DOWN"}',False,False),
            (b'<html/>',True,False),(b'{}',True,False),
            (json.dumps({key:'https://id.example/path' for key in
                         ('issuer','authorization_endpoint','token_endpoint','jwks_uri')}).encode(),True,True)]:
            reply = MagicMock()
            reply.status = 200
            reply.read.return_value = body
            with patch.object(live.urllib.request,'build_opener') as build:
                build.return_value.open.return_value.__enter__.return_value = reply
                self.assertEqual(live.local_http('http://127.0.0.1',discovery),(200,expected))
                build.return_value.open.assert_called_once()
                reply.read.assert_called_once()

    def test_channel_scope_and_units(self):
        stamp = live.datetime.datetime.now(live.datetime.timezone.utc).isoformat()
        entry = dict(channel='gpt',metric='cost_today_utc',unit='usd',observedAt=stamp,value=2.5)
        config = dict(metrics=[entry],onlineChannels={'gpt':{'state':'enabled'}})
        row = dict(entry,maxAgeSeconds=604800,onlineState='enabled',
                   source='manual',collectionFailed=False,secret='hidden')
        for sample, good in [(row,True),(dict(row,source='vendor'),False),(dict(row,unit='eur'),False),
                             (dict(row,onlineState='disabled'),False),(dict(row,channel='private'),False)]:
            files = [io.BytesIO(json.dumps(item).encode()) for item in (config,{'metrics':[sample]})]
            with patch.object(live.Path,'open',side_effect=files):
                result = live.channel_metrics()
            self.assertEqual(len(result),int(good))
            if good:
                self.assertEqual(result[0]['unit'],'usd')
                self.assertNotIn('secret',result[0])

    def test_vendor_binding_and_stale_observations(self):
        spec = {'adapter':'kie','keyEnv':'ACCOUNT_A'}
        entry = dict(channel='kie-primary',metric='credit_balance',unit='credits',collector='primary')
        config = dict(metrics=[entry],collectors={'primary':spec},onlineChannels={'kie-primary':{'state':'enabled'}})
        stamp = live.datetime.datetime.now(live.datetime.timezone.utc).isoformat()
        digest = live.hashlib.sha256(json.dumps(spec,sort_keys=True).encode()).hexdigest()
        row = dict(entry,source='vendor',onlineState='enabled',value=15,collectionFailed=False,
                   field='credit_balance',binding=digest,maxAgeSeconds=1800,observedAt=stamp)
        for change,expected in [({},15),({'binding':'mismatch'},[]),({'field':'old'},[]),
                                ({'collector':'old'},[]),({'observedAt':'2000-01-01T00:00:00Z'},None)]:
            files = [io.BytesIO(json.dumps(x).encode()) for x in (config,{'metrics':[dict(row,**change)]})]
            with patch.object(live.Path,'open',side_effect=files):
                result = live.channel_metrics()
            self.assertEqual(result[0]['value'] if result else result,expected)

    def test_primary_does_not_query_business_tables(self):
        with patch.object(live,'command',return_value=[]) as run:
            live.db_report('A')
        sql = run.call_args[0][1]
        self.assertNotIn('generation_task',sql)
        self.assertNotIn('ai_capacity_job',sql)
        self.assertIn('Threads_running',sql)

    def test_partial_attempts_have_separate_semantics(self):
        self.assertIn("phase='KIE_REJECTED'",live.QUERIES['musicRejectedRoutes'][1])
        self.assertIn("state='SENDING'",live.QUERIES['modelPending'][1])
        self.assertIn("p0_credit_refund_return",live.QUERIES['refunds'][1])

    def test_limits_numeric_allowlist(self):
        args = b'java\x00--qingfeng.generation.ace-max-in-flight=5\x00--secret=private'
        env = b'QINGFENG_GENERATION_MAXINFLIGHT=305\x00SECRET=x'
        with patch.object(live.Path,'read_bytes',side_effect=[args,env]):
            self.assertEqual(live.worker_limits('123'),{'qingfeng.generation.ace-max-in-flight':5,
                                                        'qingfeng.generation.max-in-flight':305})

    def test_occupancy_covers_leases_and_unknown_outcomes(self):
        db = sqlite3.connect(':memory:')
        db.execute('CREATE TABLE generation_task(provider,status,lease_token,lease_until,last_error_code,provider_task_id,updated_at)')
        db.executemany('INSERT INTO generation_task VALUES(?,?,?,?,?,?,?)',[
            ('kie-suno:b','FAILED',None,None,'CHECKING_CLOSED',None,0),
            ('kie-suno:b','SAVING',None,None,None,'remote',1000),
            ('kie-suno-vocal-adjustment:b','QUEUED','lease',1100,None,None,900),
            ('kie-suno','QUEUED',None,1100,None,None,900),
            ('ace-music','SUBMISSION_UNKNOWN',None,None,None,None,700),
            ('ace-music','SUBMISSION_UNKNOWN',None,None,None,None,900),
            ('ace-music','FAILED',None,None,'CHECKING_CLOSED',None,0)])
        sql = live.QUERIES['occupancy'][1].replace('UTC_TIMESTAMP(6)-INTERVAL 180 SECOND','820').replace('UTC_TIMESTAMP(6)','1000')
        self.assertEqual(dict(db.execute(sql)),{'kie-suno:b':1,'kie-suno-vocal-adjustment:b':1,'ace-music':1})
        strict_sql = live.occupancy_query(True).replace('UTC_TIMESTAMP(6)','1000')
        self.assertEqual(dict(db.execute(strict_sql))['ace-music'],3)
        db.close()

    def test_manual_backlog_groups_events_without_time_filter(self):
        sql = live.QUERIES['paymentManual'][1]
        self.assertIn("status='MANUAL'",sql)
        self.assertNotIn('INTERVAL',sql)
        self.assertIn('COUNT(*)',sql)

    def test_unknown_query_never_becomes_zero(self):
        with patch.object(live,'command',return_value=None):
            _,old,business = live.db_report('B')
        self.assertIsNone(old)
        self.assertIsNone(business['paymentManual'])
        self.assertIsNone(business['ledgerChecks'])
        self.assertIsNone(business['occupancy'])
