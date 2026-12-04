#!/usr/bin/env python3
"""US writer only: explicit table policy, additive grants, snapshots and rollback.

Run on the writer as its database administrator. Default mode only checks.
No schema/data changes, application restart, credentials or fixture writes.
"""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess


def account(user, host):
    assert re.fullmatch(r"[a-zA-Z0-9_.%-]+", user)
    assert re.fullmatch(r"[a-zA-Z0-9_.%-]+", host)
    return "'" + user + "'@'" + host + "'"


def grants_by_table(lines):
    result = {}
    for line in lines:
        match = re.match(r"GRANT (.*?) ON `qingfeng_music`\.`([^`]+)` TO ", line)
        if match:
            # A column grant must not be mistaken for a table-wide grant.
            plain = re.sub(r"(?:SELECT|INSERT|UPDATE|REFERENCES)\s*\([^)]*\)", "", match[1])
            result[match[2]] = set(re.findall(r"\b(?:SELECT|INSERT|UPDATE|DELETE)\b", plain))
    return result


def validate(policy):
    assert policy['schema'] == 'qingfeng_music'
    assert policy['role'] == 'qf_us_business_rw_v1'
    ordinary, protected = map(set, (policy['ordinary_tables'], policy['protected_tables']))
    assert ordinary and not ordinary & protected
    assert len(ordinary) == len(policy['ordinary_tables'])
    assert len(protected) == len(policy['protected_tables'])
    for name in ordinary | protected | {policy['role']}:
        assert re.fullmatch(r'[a-z][a-z0-9_]+', name)
    sensitive = ('credit_', 'p0_', 'payment_', 'membership_', 'stripe_membership_', 'stripe_checkout_', 'paypal_membership_', 'paypal_checkout_', 'wechat_payment_',
                 'ops_access_', 'ops_staff', 'ops_user_entitlement_', 'summit_reward',
                 'distribution_payment', 'distribution_refund', 'distribution_channel_refund',
                 'distribution_review_audit')
    assert not any(name.startswith(sensitive) for name in ordinary)
    assert {'credit_ledger', 'payment_order', 'membership_period', 'ops_access_audit',
            'image_moderation', 'text_moderation', 'creator_session',
            'creation_quote_use', 'distribution_order'} <= protected
    expected = {('qf_api_a_20261202', '172.30.192.184'),
                ('qf_api_b_20261202', '172.23.40.163'),
                ('qf_worker_b_20261202', '172.23.40.163')}
    assert {(a['user'], a['host']) for a in policy['accounts']} == expected


def main():
    import fcntl  # Execution requires Linux; policy validation also runs on Windows.
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--policy', type=Path, required=True)
    parser.add_argument('--apply', action='store_true')
    parser.add_argument('--verify', action='store_true', help='Fail on missing table rights or inactive default role')
    args = parser.parse_args()
    assert not (args.apply and args.verify)
    policy = json.loads(args.policy.read_text())
    validate(policy)
    os.umask(0o077)
    lock = open('/run/lock/qingfeng-release.lock', 'a')
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    base = Path('/data/qf-singer-final-20261202-a')

    def q(sql):
        return subprocess.check_output([
            str(base/'pkg/usr/bin/mysql'), '--defaults-file='+str(base/'admin/my.cnf'),
            '--protocol=SOCKET', '--socket='+str(base/'run/mysql.sock'),
            '-BN', 'qingfeng_music', '-e', sql], universal_newlines=True, timeout=15).strip()

    assert q('SELECT CONCAT_WS("/",@@server_uuid,@@read_only,@@super_read_only)') == policy['writer_uuid']+'/0/0'
    assert q('SELECT VERSION()').startswith('8.0.')
    tables = set(q("SELECT table_name FROM information_schema.tables WHERE table_schema='qingfeng_music' AND table_type='BASE TABLE'").splitlines())
    classified = set(policy['ordinary_tables']) | set(policy['protected_tables'])
    assert tables == classified, 'Unclassified/missing tables: '+str(sorted(tables ^ classified))
    identities = [account(a['user'], a['host']) for a in policy['accounts']]
    role = account(policy['role'], '%')
    role_exists = q("SELECT COUNT(*) FROM mysql.user WHERE User='"+policy['role']+"' AND Host='%'") == '1'
    if role_exists:
        assert q("SELECT account_locked FROM mysql.user WHERE User='"+policy['role']+"' AND Host='%'") == 'Y'
        # A role with unexpected inherited/global/protected rights is never reused.
        for grant in q('SHOW GRANTS FOR '+role).splitlines():
            if grant.startswith('GRANT USAGE ON *.* TO '):
                continue
            match = re.match(r'GRANT SELECT, INSERT, UPDATE, DELETE ON `qingfeng_music`\.`([^`]+)` TO ', grant)
            assert match and match[1] in policy['ordinary_tables'], 'Unexpected role privilege'

    before = {}
    defaults = {}
    for identity, a in zip(identities, policy['accounts']):
        assert q("SELECT account_locked FROM mysql.user WHERE User='"+a['user']+"' AND Host='"+a['host']+"'") == 'N'
        before[identity] = q('SHOW GRANTS FOR '+identity).splitlines()
        defaults[identity] = q("SELECT DEFAULT_ROLE_USER,DEFAULT_ROLE_HOST FROM mysql.default_roles WHERE USER='"+a['user']+"' AND HOST='"+a['host']+"'").splitlines()
    expected = {'SELECT', 'INSERT', 'UPDATE', 'DELETE'}
    missing = {identity: {t: sorted(expected-grants_by_table(gs).get(t, set()))
                          for t in policy['ordinary_tables']
                          if expected-grants_by_table(gs).get(t, set())}
               for identity, gs in before.items()}

    def protected(grants):
        return sorted(g for g in grants if any('.`'+t+'` TO ' in g for t in policy['protected_tables']))

    if not args.apply:
        print(json.dumps({'mode': 'check', 'ordinaryTables': len(policy['ordinary_tables']),
                          'protectedTables': len(policy['protected_tables']),
                          'missingDirectTableRights': missing,
                          'rolePresent': role_exists}, sort_keys=True))
        if args.verify:
            assert role_exists and not any(missing.values()), 'Business table rights incomplete'
            for identity, a in zip(identities, policy['accounts']):
                assert policy['role']+'\t%' in defaults[identity], 'Default role missing'
                assert q("SELECT COUNT(*) FROM mysql.role_edges WHERE FROM_USER='"+policy['role']+"' AND FROM_HOST='%' AND TO_USER='"+a['user']+"' AND TO_HOST='"+a['host']+"'") == '1'
        return

    # Fail closed rather than overwrite an earlier migration's rollback state.
    assert not role_exists, 'Role already exists; use check mode and inspect prior evidence'
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    audit = Path('/data/qf-us-business-acl-'+stamp)
    audit.mkdir(mode=0o700)
    (audit/'policy.json').write_text(json.dumps(policy, indent=2))
    triggers = q("SHOW TRIGGERS FROM qingfeng_music")
    outside = q("SELECT User,Host,Select_priv,Insert_priv,Update_priv,Delete_priv,Grant_priv FROM mysql.user ORDER BY User,Host")
    (audit/'before.json').write_text(json.dumps({'grants': before, 'defaultRoles': defaults,
                                               'triggersSha256': hashlib.sha256(triggers.encode()).hexdigest(),
                                               'globalRightsSha256': hashlib.sha256(outside.encode()).hexdigest()}, indent=2))
    (audit/'schema.json').write_text(json.dumps({t: q('SHOW CREATE TABLE `qingfeng_music`.`'+t+'`') for t in sorted(tables)}, indent=2))
    rollback = []
    for identity, ds in defaults.items():
        names = ', '.join(account(*d.split('\t')) for d in ds) if ds else 'NONE'
        rollback += ['SET DEFAULT ROLE '+names+' TO '+identity+';', 'REVOKE '+role+' FROM '+identity+';']
    rollback += ['DROP ROLE '+role+';']
    for identity, items in missing.items():
        for table, rights in items.items():
            rollback.append('REVOKE '+', '.join(rights)+' ON `qingfeng_music`.`'+table+'` FROM '+identity+';')
        rollback += [g+';' for g in before[identity] if ' ON `qingfeng_music`.' in g]
    (audit/'rollback.sql').write_text('\n'.join(rollback)+'\n')
    statements = ['CREATE ROLE '+role]
    for table in policy['ordinary_tables']:
        statements += ['GRANT SELECT, INSERT, UPDATE, DELETE ON `qingfeng_music`.`'+table+'` TO '+role]
    for identity, ds in defaults.items():
        statements.append('GRANT '+role+' TO '+identity)
        names = [account(*d.split('\t')) for d in ds] + [role]
        statements.append('SET DEFAULT ROLE '+', '.join(names)+' TO '+identity)
    # Existing pool sessions do not activate a newly granted role automatically.
    # Mirror the same manifest's missing table rights so the next request works
    # without killing sessions or restarting services. Both are managed together.
    for identity, items in missing.items():
        for table, rights in items.items():
            statements.append('GRANT '+', '.join(rights)+' ON `qingfeng_music`.`'+table+'` TO '+identity)
    (audit/'apply.sql').write_text(';\n'.join(statements)+';\n')
    print('BACKUP_READY', str(audit), flush=True)
    for statement in statements:
        q(statement)
    after = {identity: q('SHOW GRANTS FOR '+identity).splitlines() for identity in identities}
    for identity in identities:
        assert protected(before[identity]) == protected(after[identity]), 'Protected privilege changed'
        assert all(expected <= grants_by_table(after[identity]).get(t, set()) for t in policy['ordinary_tables'])
    assert q('SHOW TRIGGERS FROM qingfeng_music') == triggers
    assert q("SELECT User,Host,Select_priv,Insert_priv,Update_priv,Delete_priv,Grant_priv FROM mysql.user WHERE User<>'"+policy['role']+"' ORDER BY User,Host") == outside
    result = {'backup': str(audit), 'ordinaryTables': len(policy['ordinary_tables']),
              'protectedTables': len(policy['protected_tables']), 'accounts': identities,
              'statements': len(statements), 'protectedGrantsUnchanged': True,
              'gtid': q('SELECT @@GLOBAL.gtid_executed')}
    (audit/'after.json').write_text(json.dumps({'result': result, 'grants': after}, indent=2))
    print(json.dumps(result, sort_keys=True))


if __name__ == '__main__':
    main()
