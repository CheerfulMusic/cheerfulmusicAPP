"""Preview replacement inclusive Prices. Merchant writes require explicit --apply and private inputs.

Does not change subscriptions, issue invoices, charge customers or modify application configuration.
"""
import argparse
import atexit
import datetime as dt
import json
import os
from pathlib import Path
import urllib.error
import urllib.parse
import urllib.request
import uuid

TIERS = [('basic', 990), ('standard', 2590), ('premium', 4990)]
POLICY = 'inclusive_v1'
API_VERSION = '2025-03-31.basil'


def price_fields(code, amount, product):
    return {'product': product, 'currency': 'usd', 'unit_amount': str(amount),
            'recurring[interval]': 'month', 'recurring[interval_count]': '1',
            'recurring[usage_type]': 'licensed', 'tax_behavior': 'inclusive',
            'metadata[qf_tax_policy]': POLICY, 'metadata[qf_plan]': code}


def verify_price(price, amount, live, product=None, inclusive=False):
    recurring = price.get('recurring', {})
    if not (price.get('active') is True and price.get('livemode') is live
            and price.get('currency') == 'usd' and price.get('unit_amount') == amount
            and recurring.get('interval') == 'month' and recurring.get('interval_count') == 1
            and recurring.get('usage_type') == 'licensed'
            and isinstance(price.get('product'), str) and price['product'].startswith('prod_')
            and (product is None or price['product'] == product)):
        raise RuntimeError('Price amount, environment, product or monthly interval does not match')
    if inclusive and not (price.get('tax_behavior') == 'inclusive'
                           and price.get('metadata', {}).get('qf_tax_policy') == POLICY):
        raise RuntimeError('Price is not an approved tax-inclusive replacement')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--props', type=Path)
    parser.add_argument('--state-dir', type=Path)
    parser.add_argument('--environment', choices=['live', 'sandbox'])
    args = parser.parse_args()
    if not args.apply:
        print(json.dumps({'mode': 'PREVIEW', 'taxPolicy': POLICY, 'prices': [
            price_fields(code, amount, 'EXISTING_PRODUCT_ID') for code, amount in TIERS],
            'subscriptionsChanged': False, 'customersCharged': False}, indent=2))
        return
    if not args.props or not args.state_dir or not args.environment:
        parser.error('--apply requires --props, --state-dir and --environment')
    directory = args.state_dir.resolve()
    if directory.drive.upper() != 'D:':
        parser.error('Private state and output must be on the physical D drive')
    props = {}
    for line in args.props.read_text(encoding='utf-8-sig').splitlines():
        if '=' in line and not line.lstrip().startswith(('#', '!')):
            key, value = line.split('=', 1)
            props[key.strip()] = value.strip()
    live = args.environment == 'live'
    account, key = props.get('qingfeng.stripe.account-id', ''), props.get('qingfeng.stripe.api-key', '')
    if props.get('qingfeng.stripe.environment') != args.environment or not account.startswith('acct_') \
            or not key.startswith('sk_live_' if live else 'sk_test_'):
        parser.error('Explicit environment and private Stripe account credentials must match')
    headers = {'Authorization': 'Bearer ' + key, 'Stripe-Version': API_VERSION}

    def request(method, path, body=None, idempotency=None):
        data = None if body is None else urllib.parse.urlencode(body).encode()
        current_headers = {**headers}
        if body is not None:
            current_headers['Content-Type'] = 'application/x-www-form-urlencoded'
        if idempotency:
            current_headers['Idempotency-Key'] = idempotency
        req = urllib.request.Request('https://api.stripe.com/v1' + path, method=method, data=data, headers=current_headers)
        try:
            with urllib.request.urlopen(req, timeout=30) as response:
                return json.load(response)
        except urllib.error.HTTPError as error:
            raise RuntimeError(f'Stripe {method} {path} returned HTTP {error.code}; reconcile the saved request before retrying') from None

    if request('GET', '/account').get('id') != account:
        raise RuntimeError('Authenticated merchant does not match the private configuration')
    directory.mkdir(parents=True, exist_ok=True)
    marker = directory / 'inclusive-prices.lock'
    try:
        with marker.open('x', encoding='utf-8') as lock:
            lock.write(str(uuid.uuid4()))
    except FileExistsError:
        raise RuntimeError('Catalog initialization is running or needs review after interruption') from None
    atexit.register(lambda: marker.unlink(missing_ok=True))
    state_file = directory / 'inclusive-prices-state.json'
    state = json.loads(state_file.read_text(encoding='utf-8')) if state_file.exists() else {
        'merchant': account, 'environment': args.environment, 'prices': {}}
    if state['merchant'] != account or state['environment'] != args.environment:
        raise RuntimeError('Saved state belongs to another merchant or environment')

    def save():
        temporary = directory / 'inclusive-prices-state.tmp'
        temporary.write_text(json.dumps(state, indent=2), encoding='utf-8')
        os.replace(temporary, state_file)

    output = []
    for code, amount in TIERS:
        config_key = f'qingfeng.stripe.memberships.{code}-price-id'
        original_id = props.get(config_key, '')
        if not original_id.startswith('price_') or not original_id[6:].isalnum():
            raise RuntimeError('All three original Price IDs must be configured')
        original = request('GET', '/prices/' + original_id)
        verify_price(original, amount, live)
        saved = state['prices'].get(code)
        body = price_fields(code, amount, original['product'])
        if saved and (saved['original'] != original_id or saved['body'] != body):
            raise RuntimeError('Saved immutable Price request differs from this configuration')
        if not saved:
            saved = {'original': original_id, 'request_id': str(uuid.uuid4()), 'body': body,
                     'attempted_at': dt.datetime.now(dt.timezone.utc).timestamp()}
            state['prices'][code] = saved
            save()
        if not saved.get('id'):
            if dt.datetime.now(dt.timezone.utc).timestamp() - saved['attempted_at'] >= 23 * 3600:
                raise RuntimeError('Unconfirmed request is near the idempotency retention limit; reconcile it before retrying')
            created = request('POST', '/prices', body, saved['request_id'])
            saved['id'] = created['id']
            save()
        replacement = request('GET', '/prices/' + saved['id'])
        verify_price(replacement, amount, live, original['product'], inclusive=True)
        output.append(config_key + '=' + saved['id'])
        legacy_key = f'qingfeng.stripe.memberships.{code}-legacy-price-ids'
        legacy = list(dict.fromkeys([*filter(None, props.get(legacy_key, '').split(',')), original_id]))
        output.append(legacy_key + '=' + ','.join(legacy))
    (directory / 'stripe-inclusive-prices.properties').write_text('\n'.join(output) + '\n', encoding='utf-8')
    print('Three inclusive monthly Prices verified. Private configuration saved. No subscriptions, invoices or customer payments were changed.')


if __name__ == '__main__':
    main()
