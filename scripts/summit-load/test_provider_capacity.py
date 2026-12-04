from copy import deepcopy
from datetime import datetime, timedelta
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
import unittest
from unittest.mock import patch

import provider_capacity as cap


def template(name='bounded'):
    return json.loads(Path(__file__).with_name(f'provider-capacity.{name}.example.json').read_text())


class CapacityTest(unittest.TestCase):
    def test_examples_are_dry_and_full_accounts_require_separate_authorization(self):
        for name, calls, estimate in (('bounded', 287, 1_273_600), ('full', 8625, 22_568_000)):
            with self.subTest(name=name):
                _, plan=cap.read_plan(template(name),False)
                self.assertEqual((plan['planned_calls'],plan['planned_max_microusd']),(calls,estimate))
                with self.assertRaises(cap.Stop):
                    cap.read_plan(template(name),True)
        cfg=template('full')
        cfg['mode']='bounded'
        with self.assertRaises(cap.Stop):
            cap.read_plan(cfg, False)

    def test_poll_budget_is_reserved_and_stops_new_calls_at_cap(self):
        cfg=template()
        cap.read_plan(cfg,False)
        row=cfg['scopes'][0]
        with TemporaryDirectory() as folder:
            p=Path(folder)/'state.sqlite3'
            ledger=cap.Ledger(p,cfg,datetime.now(cap.UTC)+timedelta(minutes=1))
            row['budget_microusd']=row['reserve_submit']
            ledger.reserve(row,'submit',row['reserve_submit'])
            self.assertTrue(ledger.halt.is_set())
            with self.assertRaises(cap.Stop):
                ledger.reserve(cfg['scopes'][1],'submit',1)
            ledger.reserve(row,'poll',0)
            self.assertEqual(ledger.report()[row['label']]['calls'],2)
            with self.assertRaises(FileExistsError):
                cap.Ledger(p,cfg,ledger.end)
        underfunded=template()
        underfunded['scopes'][0]['calls']=22
        with self.assertRaises(cap.Stop):
            cap.read_plan(underfunded,False)

    def test_unconfirmed_create_is_consumed_once_and_not_replayed(self):
        cfg=template()
        cap.read_plan(cfg,False)
        row=cfg['scopes'][0]
        with TemporaryDirectory() as folder:
            ledger=cap.Ledger(Path(folder)/'state.sqlite3',cfg,datetime.now(cap.UTC)+timedelta(minutes=1))
            gate=Event()
            gate.set()
            with patch.object(cap.http.client,'HTTPSConnection') as connect:
                connect.return_value.getresponse.side_effect=TimeoutError
                cap.exercise(ledger,row,'fixture-key','0001',gate,cap.Limiter(10,18),cap.Limiter(1,8))
                self.assertEqual(connect.call_count,1)
                connect.return_value.request.assert_called_once()
            row_result=ledger.report()[row['label']]
            self.assertEqual((row_result['calls'],row_result['outcomes']), (1,{'unconfirmed':1}))
            self.assertTrue(ledger.halt.is_set())

    def test_terminal_ace_charge_is_associated_with_its_own_submit(self):
        cfg=template()
        cap.read_plan(cfg,False)
        row=deepcopy(cfg['scopes'][3])
        receipt='t_'+'a'*32
        with TemporaryDirectory() as folder:
            ledger=cap.Ledger(Path(folder)/'state.sqlite3',cfg,datetime.now(cap.UTC)+timedelta(minutes=1))
            gate=Event()
            gate.set()
            def vendor_call(dst,scope,key,kind,path,data=None,extra=None):
                ident=dst.reserve(scope,kind,scope['reserve_submit'] if kind=='submit' else 0)
                reply={'task_id':receipt,'status':'succeeded' if kind=='poll' else 'queued'}
                if kind=='submit':
                    dst.reserve(scope,'submit',scope['reserve_submit'])
                return reply, 120000, ident
            with patch.object(cap,'request',side_effect=vendor_call),patch.object(cap.time,'sleep'):
                cap.exercise(ledger,row,'fixture-key','0001',gate,cap.Limiter(1,5),cap.Limiter(1,5))
            self.assertEqual(ledger.report()[row['label']]['outcomes'],{'succeeded':1})
            self.assertEqual(ledger.db.execute("SELECT observed FROM attempts WHERE kind='submit' ORDER BY id").fetchall(),[(120000,),(None,)])


if __name__=='__main__':
    unittest.main()
