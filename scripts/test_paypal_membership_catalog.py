"""No-network checks of the approved billing amounts and the catalog tool's write gate."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location('paypal_catalog', Path(__file__).with_name('paypal-membership-catalog.py'))
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class CatalogSafetyTest(unittest.TestCase):
    def test_preview_has_three_monthly_prices_and_never_opens_the_network(self):
        output = io.StringIO()
        with patch('sys.argv', ['catalog']), patch('urllib.request.urlopen', side_effect=AssertionError('network forbidden')), contextlib.redirect_stdout(output):
            MODULE.main()
        data = json.loads(output.getvalue())
        self.assertEqual(data['mode'], 'PREVIEW')
        self.assertEqual([p['billing_cycles'][0]['pricing_scheme']['fixed_price'] for p in data['plans']],
                         [dict(currency_code='USD', value=value) for value in ('9.90', '25.90', '49.90')])
        for plan in data['plans']:
            self.assertEqual(len(plan['billing_cycles']), 1)
            cycle = plan['billing_cycles'][0]
            self.assertEqual(cycle['frequency'], dict(interval_unit='MONTH', interval_count=1))
            self.assertEqual(cycle['tenure_type'], 'REGULAR')
            self.assertEqual(cycle['total_cycles'], 0)
            self.assertFalse(plan['payment_preferences']['auto_bill_outstanding'])
            self.assertEqual(plan['payment_preferences']['payment_failure_threshold'], 1)
            self.assertEqual(plan['payment_preferences']['setup_fee']['value'], '0.00')

    def test_apply_without_explicit_private_inputs_cannot_make_provider_requests(self):
        with patch('sys.argv', ['catalog', '--apply']), patch('urllib.request.urlopen', side_effect=AssertionError('network forbidden')), contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as error:
                MODULE.main()
        self.assertEqual(error.exception.code, 2)

    def test_annual_preview_uses_eighty_percent_of_twelve_months_without_network(self):
        output = io.StringIO()
        with patch('sys.argv', ['catalog', '--interval', 'year']), patch('urllib.request.urlopen', side_effect=AssertionError('network forbidden')), contextlib.redirect_stdout(output):
            MODULE.main()
        data = json.loads(output.getvalue())
        self.assertEqual([p['billing_cycles'][0]['pricing_scheme']['fixed_price']['value'] for p in data['plans']],
                         ['95.04', '248.64', '479.04'])
        self.assertEqual([tier[0] for tier in MODULE.ANNUAL_TIERS], ['basic-annual', 'standard-annual', 'premium-annual'])
        for plan in data['plans']:
            self.assertTrue(plan['name'].endswith('Annual'))
            self.assertEqual(plan['billing_cycles'][0]['frequency'], dict(interval_unit='YEAR', interval_count=1))
            self.assertEqual(plan['billing_cycles'][0]['total_cycles'], 0)
            self.assertFalse(plan['payment_preferences']['auto_bill_outstanding'])
            self.assertEqual(plan['payment_preferences']['payment_failure_threshold'], 1)
            self.assertEqual(plan['taxes'], dict(percentage='0', inclusive=True))

    def test_annual_apply_requires_explicit_private_inputs_too(self):
        with patch('sys.argv', ['catalog', '--interval', 'year', '--apply']), patch('urllib.request.urlopen', side_effect=AssertionError('network forbidden')), contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as error:
                MODULE.main()
        self.assertEqual(error.exception.code, 2)


if __name__ == '__main__':
    unittest.main()
