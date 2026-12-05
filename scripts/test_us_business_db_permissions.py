"""Safety regressions; no database or network access."""
import copy
import importlib.util
import json
from pathlib import Path
import unittest

ROOT = Path(__file__).parent
SPEC = importlib.util.spec_from_file_location('permissions', ROOT/'us-business-db-permissions.py')
MODULE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MODULE)


class PolicySafetyTest(unittest.TestCase):
    def setUp(self):
        self.policy = json.loads((ROOT/'us-business-db-policy.json').read_text())

    def test_current_manifest_is_valid(self):
        MODULE.validate(self.policy)

    def test_column_right_does_not_count_as_whole_table_right(self):
        rights = MODULE.grants_by_table([
            'GRANT SELECT (`body`), INSERT, UPDATE (`body`) ON `qingfeng_music`.`sample` TO `u`@`h`'])
        self.assertEqual(rights, {'sample': {'INSERT'}})

    def test_financial_tables_cannot_be_reclassified_as_ordinary(self):
        for table in ('credit_ledger', 'p0_credit_batch', 'membership_gift',
                      'distribution_payment', 'distribution_payment_financial_event',
                      'wechat_payment_quote', 'stripe_checkout_request', 'stripe_membership_payment', 'stripe_membership_payment_review', 'stripe_membership_upgrade', 'stripe_membership_invoice', 'paypal_membership_checkout', 'paypal_membership_payment', 'paypal_checkout_lifecycle', 'paypal_checkout_refund', 'ops_user_entitlement_operation'):
            with self.subTest(table=table):
                policy = copy.deepcopy(self.policy)
                policy['protected_tables'].remove(table)
                policy['ordinary_tables'].append(table)
                with self.assertRaises(AssertionError):
                    MODULE.validate(policy)

    def test_unexpected_account_or_role_is_rejected(self):
        for field in ('accounts', 'role'):
            policy = copy.deepcopy(self.policy)
            policy[field] = [{'user': 'root', 'host': '%'}] if field == 'accounts' else 'other_role'
            with self.assertRaises(AssertionError):
                MODULE.validate(policy)

    def test_duplicate_or_overlapping_tables_are_rejected(self):
        for field in ('ordinary_tables', 'protected_tables'):
            policy = copy.deepcopy(self.policy)
            policy[field].append(policy[field][0])
            with self.assertRaises(AssertionError):
                MODULE.validate(policy)


if __name__ == '__main__':
    unittest.main()
