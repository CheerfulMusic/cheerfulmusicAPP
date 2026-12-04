"""Prepare monthly or annual PayPal plans; no network or merchant writes without explicit --apply."""
import argparse
import atexit
import base64
import datetime as dt
from decimal import Decimal
import json
import os
from pathlib import Path
import urllib.error
import urllib.request
import uuid

TIERS = [('basic', 'Basic', '9.90'), ('standard', 'Standard', '25.90'), ('premium', 'Premium', '49.90')]
ANNUAL_TIERS = [(code + '-annual', label, format(Decimal(amount) * 12 * Decimal('0.8'), '.2f'))
                for code, label, amount in TIERS]


def plan_body(product, label, amount, annual=False):
    interval = 'YEAR' if annual else 'MONTH'
    label_interval = 'Annual' if annual else 'Monthly'
    body = dict(product_id=product, name=f'Cheerful Music {label} {label_interval}', status='ACTIVE',
                billing_cycles=[dict(frequency=dict(interval_unit=interval, interval_count=1),
                                     tenure_type='REGULAR', sequence=1, total_cycles=0,
                                     pricing_scheme=dict(fixed_price=dict(currency_code='USD', value=amount)))],
                payment_preferences=dict(auto_bill_outstanding=False, payment_failure_threshold=1,
                                         setup_fee=dict(currency_code='USD', value='0.00'), setup_fee_failure_action='CANCEL'),
                quantity_supported=False)
    if annual:
        # The displayed annual total is final; never add exclusive tax at checkout.
        body['taxes'] = dict(percentage='0', inclusive=True)
    return body


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--props', type=Path)
    parser.add_argument('--state-dir', type=Path)
    parser.add_argument('--environment', choices=('live', 'sandbox'))
    parser.add_argument('--interval', choices=('month', 'year'), default='month')
    args = parser.parse_args()
    annual = args.interval == 'year'
    tiers = ANNUAL_TIERS if annual else TIERS
    if not args.apply:
        print(json.dumps(dict(mode='PREVIEW', product=dict(name='Cheerful Music Membership', type='SERVICE'),
                              plans=[plan_body('PRODUCT_ID_AFTER_CREATION', label, amount, annual) for _, label, amount in tiers]), indent=2))
        return
    if not args.props or not args.state_dir or not args.environment:
        parser.error('--apply requires --props, --state-dir and --environment')
    directory = args.state_dir.resolve()
    if directory.drive.upper() != 'D:':
        parser.error('State and private output must be on the physical D drive')
    props = {}
    for line in args.props.read_text(encoding='utf-8-sig').splitlines():
        if '=' in line and not line.lstrip().startswith('#'):
            key, value = line.split('=', 1)
            props[key.strip()] = value.strip()
    if props.get('qingfeng.paypal.environment') != args.environment:
        parser.error('Explicit environment does not match the private configuration')
    client, secret = props.get('qingfeng.paypal.client-id'), props.get('qingfeng.paypal.client-secret')
    merchant = props.get('qingfeng.paypal.merchant-id')
    if not all((client, secret, merchant)):
        parser.error('Private PayPal credentials and merchant ID are required')
    base = 'https://api-m.paypal.com' if args.environment == 'live' else 'https://api-m.sandbox.paypal.com'

    def request(method, path, headers=None, body=None):
        data = None if body is None else json.dumps(body).encode()
        req = urllib.request.Request(base + path, data=data, headers=headers or {}, method=method)
        try:
            with urllib.request.urlopen(req, timeout=30) as response:
                raw = response.read()
                return json.loads(raw) if raw else {}
        except urllib.error.HTTPError as error:
            # Never print provider bodies, credentials or buyer information.
            raise RuntimeError(f'PayPal {method} {path.split("?")[0]} returned HTTP {error.code}') from None

    auth = 'Basic ' + base64.b64encode(f'{client}:{secret}'.encode()).decode()
    req = urllib.request.Request(base + '/v1/oauth2/token', data=b'grant_type=client_credentials',
                                 headers={'Authorization': auth, 'Content-Type': 'application/x-www-form-urlencoded'})
    with urllib.request.urlopen(req, timeout=30) as response:
        token = json.load(response)['access_token']
    headers = {'Authorization': 'Bearer ' + token, 'Content-Type': 'application/json', 'Prefer': 'return=representation'}
    directory.mkdir(parents=True, exist_ok=True)
    lock_file = directory / 'catalog.lock'
    lock_token = str(uuid.uuid4())
    try:
        with lock_file.open('x', encoding='utf-8') as marker:
            marker.write(lock_token)
    except FileExistsError:
        raise RuntimeError('Catalog initialization is already running or needs reconciliation after interruption') from None

    def unlock():
        if lock_file.exists() and lock_file.read_text(encoding='utf-8') == lock_token:
            lock_file.unlink()

    atexit.register(unlock)
    state_file = directory / 'catalog-state.json'
    state = json.loads(state_file.read_text()) if state_file.exists() else dict(merchant=merchant, environment=args.environment, resources={})
    if state['merchant'] != merchant or state['environment'] != args.environment:
        raise RuntimeError('Catalog state belongs to another merchant or environment')

    def save():
        temporary = directory / 'catalog-state.tmp'
        temporary.write_text(json.dumps(state, indent=2), encoding='utf-8')
        os.replace(temporary, state_file)

    def create(key, path, body):
        saved = state['resources'].get(key)
        if saved and saved.get('id'):
            return saved['id']
        if saved and dt.datetime.now(dt.timezone.utc).timestamp() - saved['attempted_at'] > 48 * 3600:
            raise RuntimeError('Unconfirmed older catalog request: reconcile it before retrying to avoid duplicate products or plans')
        if not saved:
            saved = dict(request_id=str(uuid.uuid4()), attempted_at=dt.datetime.now(dt.timezone.utc).timestamp(), body=body)
            state['resources'][key] = saved
            save()
        if saved['body'] != body:
            raise RuntimeError('Saved catalog payload differs; use the original immutable request')
        value = request('POST', path, {**headers, 'PayPal-Request-Id': saved['request_id']}, body)
        if not value.get('id'):
            raise RuntimeError('Provider did not return a catalog identifier')
        saved['id'] = value['id']
        save()
        return value['id']

    if not state['resources']:
        current = request('GET', '/v1/billing/plans?page_size=20&total_required=true', headers)
        if current.get('plans'):
            raise RuntimeError('Plans already exist: reconcile the existing catalog before creating another set')
        products = request('GET', '/v1/catalogs/products?page_size=20&total_required=true', headers)
        if any(p.get('name') == 'Cheerful Music Membership' for p in products.get('products', [])):
            raise RuntimeError('Membership product already exists: restore its saved state before retrying')
    # Reusing this state directory resumes exact idempotent requests.
    product = create('product', '/v1/catalogs/products', dict(name='Cheerful Music Membership', type='SERVICE'))
    config = []
    for code, label, amount in tiers:
        ident = create(code, '/v1/billing/plans', plan_body(product, label, amount, annual))
        verified = request('GET', '/v1/billing/plans/' + ident, headers)
        expected = plan_body(product, label, amount, annual)
        if verified.get('status') != 'ACTIVE' or verified.get('product_id') != product or verified.get('billing_cycles') is None:
            raise RuntimeError('Created plan did not verify')
        cycles = verified['billing_cycles']
        if len(cycles) != 1 or cycles[0]['frequency'] != expected['billing_cycles'][0]['frequency'] or cycles[0]['total_cycles'] != 0:
            raise RuntimeError('Created plan price or billing interval did not verify')
        price = cycles[0]['pricing_scheme']['fixed_price']
        if price.get('currency_code') != 'USD' or Decimal(price.get('value', '-1')) != Decimal(amount):
            raise RuntimeError('Created plan price did not verify')
        config.append(f'qingfeng.paypal.memberships.{code}-plan-id={ident}')
    filename = 'paypal-annual-membership-plans.properties' if annual else 'paypal-membership-plans.properties'
    (directory / filename).write_text('\n'.join(config) + '\n', encoding='utf-8')
    print(f'Three active {"annual" if annual else "monthly"} plans verified. Private plan configuration saved; subscriptions and customer payments were not created.')


if __name__ == '__main__':
    main()
