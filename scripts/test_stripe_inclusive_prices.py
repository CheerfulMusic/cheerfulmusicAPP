"""No-network tests for the replacement Price preparation tool."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location('stripe_inclusive', Path(__file__).with_name('stripe-inclusive-prices.py'))
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class InclusivePricesTest(unittest.TestCase):
    def test_preview_contains_exact_final_totals_and_never_contacts_the_provider(self):
        output = io.StringIO()
        with patch('sys.argv', ['prices']), patch('urllib.request.urlopen', side_effect=AssertionError('network forbidden')), contextlib.redirect_stdout(output):
            MODULE.main()
        preview = json.loads(output.getvalue())
        self.assertEqual(preview['mode'], 'PREVIEW')
        self.assertEqual([p['unit_amount'] for p in preview['prices']], ['990', '2590', '4990'])
        for price in preview['prices']:
            self.assertEqual(price['tax_behavior'], 'inclusive')
            self.assertEqual(price['metadata[qf_tax_policy]'], 'inclusive_v1')
            self.assertEqual(price['currency'], 'usd')
        self.assertFalse(preview['subscriptionsChanged'])
        self.assertFalse(preview['customersCharged'])

    def test_apply_without_private_inputs_cannot_open_the_network(self):
        with patch('sys.argv', ['prices', '--apply']), patch('urllib.request.urlopen', side_effect=AssertionError('network forbidden')), contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as error:
                MODULE.main()
        self.assertEqual(error.exception.code, 2)

    def test_cannot_accept_a_wrong_price_environment_or_tax_behavior(self):
        price = dict(active=True, livemode=False, currency='usd', unit_amount=990, product='prod_test',
                     recurring=dict(interval='month', interval_count=1, usage_type='licensed'),
                     tax_behavior='inclusive', metadata=dict(qf_tax_policy='inclusive_v1'))
        MODULE.verify_price(price, 990, False, inclusive=True)
        for changes in [dict(unit_amount=1188), dict(livemode=True), dict(tax_behavior='exclusive')]:
            with self.subTest(changes=changes), self.assertRaises(RuntimeError):
                MODULE.verify_price({**price, **changes}, 990, False, inclusive=True)


if __name__ == '__main__':
    unittest.main()
