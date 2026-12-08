import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import tempfile
import threading
import time
import unittest
import uuid

import singer_public_canary as probe


BINDING = {'owner':'a'*40, 'sourceCommit':'b'*40, 'jarSha256':'c'*64}
METHODS = [{'id': name, 'enabled': False} for name in ('card','apple_pay','paypal','wechat_pay')]


class CanaryTests(unittest.TestCase):
    def test_route_requires_matching_window_artifact_and_marker(self):
        with tempfile.TemporaryDirectory() as root:
            file = Path(root)/'route.json'
            r = probe.receipt(BINDING, str(uuid.uuid4()))
            good = {**BINDING, 'requestId':r['requestId'], 'phase':'begin', 'node':'A', 'status':'PASS'}
            for field in good:
                probe.write(file, {**good, field:'wrong'})
                self.assertFalse(probe.route_matches(file, r), field)
            probe.write(file, good)
            self.assertTrue(probe.route_matches(file, r))

    def test_two_users_must_share_the_candidate(self):
        with tempfile.TemporaryDirectory() as root:
            file = Path(root)/'isolation.json'
            survey = dict(distinctCreators=True,firstLibraryOwnOnly=True,secondLibraryOwnOnly=True)
            good = {**BINDING,'result':'PASS','jarRehashedAfterBrowser':True,
                    'browserResult':{'twoAuthenticatedAccounts':survey}}
            probe.write(file, good)
            self.assertEqual(probe.local_isolation(file,BINDING)['evidenceSha256'],probe.sha(file))
            for changed in ({'jarSha256':'old'}, {'browserResult':{}}, {'result':'FAIL'}):
                probe.write(file, {**good, **changed})
                with self.assertRaises(probe.Stop):
                    probe.local_isolation(file,BINDING)

    def test_only_read_sales_flags_without_opening_or_cancelling_orders(self):
        def catalog(path):
            if path.endswith('/membership'):
                return {'available':False,'annualAvailable':False,'paymentMethods':METHODS,'annualPaymentMethods':METHODS[:3]}
            # A disabled catalog may legitimately still show reference prices and historical packages.
            return {'enabled':False, 'packages':[{'amount':100}], 'paymentMethods':METHODS}
        self.assertEqual(probe.purchase_controls(catalog)['orderWrites'],0)
        for bad in ({'enabled':True}, {'enabled':False,'paymentMethods':[{'enabled':True}]}, {}):
            with self.assertRaises(probe.Stop):
                probe.purchase_controls(lambda path: bad if path.endswith('/stripe/catalog') else catalog(path))

    def test_open_sales_checks_each_membership_channel_without_creating_an_order(self):
        opened = {'available': True, 'annualAvailable': True,
                  'paymentMethods': [dict(m, enabled=True) for m in METHODS],
                  'annualPaymentMethods': [dict(m, enabled=True) for m in METHODS[:3]]}
        seen = []
        def fetch(path):
            seen.append(path)
            return opened
        self.assertEqual(probe.purchase_controls(fetch, True), {'monthly': True, 'annual': True, 'orderWrites': 0})
        self.assertEqual(seen, ['/api/app/stripe/membership'])
        for bad in ({**opened, 'available': False}, {**opened, 'annualAvailable': False},
                    {**opened, 'paymentMethods': METHODS}, {**opened, 'annualPaymentMethods': []}):
            with self.assertRaises(probe.Stop):
                probe.purchase_controls(lambda _: bad, True)
        record = probe.receipt(dict(BINDING, paymentNewOrders=True))
        self.assertIn('ordersOpen', record['steps'])
        self.assertNotIn('ordersClosed', record['steps'])

    def test_open_sales_refreshes_cold_pricing_instead_of_rejecting_stripe_channels(self):
        path = '/api/app/stripe/membership'
        opened = [dict(method, enabled=True) for method in METHODS]
        monthly = [dict(method, enabled=method['id'] in ('paypal', 'wechat_pay')) for method in METHODS]
        annual = [dict(method, enabled=method['id'] == 'paypal') for method in METHODS[:3]]
        initial = dict(available=True, annualAvailable=True, paymentMethods=monthly, annualPaymentMethods=annual,
                       pricing={'needsCheck': True}, annualPricing={'needsCheck': True})
        after_monthly = dict(initial, pricing={'needsCheck': False}, paymentMethods=opened)
        ready = dict(after_monthly, annualPricing={'needsCheck': False}, annualPaymentMethods=opened[:3])
        requests = []

        def fetch(url, method='GET', body=None):
            requests.append((url, method, body))
            return {path: initial, path + '/pricing/check': after_monthly, path + '/pricing/check?annual=true': ready}[url]

        self.assertEqual(probe.purchase_controls(fetch, True)['orderWrites'], 0)
        self.assertEqual(requests, [(path, 'GET', None), (path + '/pricing/check', 'POST', {}),
                                    (path + '/pricing/check?annual=true', 'POST', {})])
        ready['annualPaymentMethods'] = annual
        with self.assertRaisesRegex(probe.Stop, 'annualPaymentMethods:apple_pay,card$'):
            probe.purchase_controls(fetch, True)

    def test_confirmation_cannot_change_amount_or_add_actions(self):
        ident=str(uuid.uuid4())
        def quote(items, total):
            return {'code':'CREATION_QUOTE_REQUIRED','quote':{'id':ident,'items':items,'total':total}}
        self.assertEqual(probe.validate_quote(quote({'MUSIC':5},5),5),ident)
        for response in (quote({'MUSIC':6},6),quote({'MUSIC':5,'VIDEO':0},5),quote({'MUSIC':5},False)):
            with self.assertRaises(probe.Stop):
                probe.validate_quote(response,5)

    def test_ambiguous_generation_does_not_submit_again(self):
        class Fake(probe.Journey):
            attempted = 0
            def marker(self, path, stage):return []
            def pause(self, seconds):raise probe.Stop('window_expired')
            def api(self, path, method='GET', data=None):
                return {'enabled':True,'musicCost':5,'downloadCost':15,'balance':49,'downloadBalance':30}
            def request(self, path, method, data):
                self.attempted+=1
                raise OSError('unconfirmed transport')
        record = probe.receipt(BINDING)
        copies=[]
        run = Fake(None,record,lambda:copies.append(dict(record)),None,20,time.monotonic()+2)
        with self.assertRaises(OSError):
            run.generate('/api/app/works/local','revision')
        self.assertTrue(copies[-1]['generationAttempted'])
        with self.assertRaisesRegex(probe.Stop,'window_expired'):
            run.generate('/api/app/works/local','revision')
        self.assertEqual(run.attempted,1)

    def test_routing_files_cannot_import_an_authentication_session(self):
        with tempfile.TemporaryDirectory() as root:
            file=Path(root)/'anonymous.txt'
            file.write_text('SERVERID=one.two|three')
            file.chmod(0o600)
            self.assertEqual(probe.private_token(file,True),'one.two|three')
            for value in ('JSESSIONID=some-account','SERVERID=x; cookie=secret','SERVERID=x\nX-Secret: 1'):
                file.write_text(value)
                with self.assertRaises(probe.Stop):probe.private_token(file,True)
            file.write_text('a'*32)
            self.assertEqual(probe.private_token(file),'a'*32)
            file.chmod(0o644)
            with self.assertRaises(probe.Stop):probe.private_token(file)


@unittest.skipUnless(os.environ.get('SINGER_CANARY_CHROMIUM'), 'set SINGER_CANARY_CHROMIUM to run Chromium regression')
class BrowserRoutingTests(unittest.TestCase):
    def test_header_does_not_follow_cross_origin_redirect(self):
        from playwright.sync_api import sync_playwright
        seen=[]
        class Receiver(BaseHTTPRequestHandler):
            def do_GET(self):
                seen.append((self.server.server_port,self.path,self.headers.get('X-QF-Release-Canary'),self.headers.get('Cookie')))
                self.send_response(302 if self.path=='/redirect' else 200)
                self.send_header('Content-Type','text/html')
                if self.path=='/redirect':self.send_header('Location',external+'/landing')
                if self.path=='/':self.send_header('Set-Cookie','existing=preserved; Path=/')
                self.end_headers()
            def log_message(self,*args):pass
        primary=ThreadingHTTPServer(('127.0.0.1',0),Receiver)
        other=ThreadingHTTPServer(('127.0.0.1',0),Receiver)
        origin='http://127.0.0.1:'+str(primary.server_port)
        external='http://127.0.0.1:'+str(other.server_port)
        try:
            for server in (primary,other):
                threading.Thread(target=server.serve_forever,daemon=True).start()
            with sync_playwright() as playwright:
                browser=playwright.chromium.launch(executable_path=os.environ['SINGER_CANARY_CHROMIUM'])
                context=browser.new_context()
                page=context.new_page()
                probe.scoped_header(context,page,'test-'+str(uuid.uuid4()),origin)
                page.goto(origin+'/')
                page.goto(origin+'/redirect')
                browser.close()
            home=next(row for row in seen if row[:2]==(primary.server_port,'/'))
            outbound=next(row for row in seen if row[:2]==(primary.server_port,'/redirect'))
            redirected=next(row for row in seen if row[:2]==(other.server_port,'/landing'))
            self.assertIsNotNone(home[2])
            self.assertEqual(outbound[2],home[2])
            self.assertIn('existing=preserved',outbound[3])
            self.assertIsNone(redirected[2])
        finally:
            for server in (primary,other):
                server.shutdown()
                server.server_close()


if __name__=='__main__':
    unittest.main()
