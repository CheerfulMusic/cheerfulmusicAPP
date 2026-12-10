"""Prepare fresh loopback-only financial fixtures; never reads daily database configuration.

Requires PyMySQL[rsa]. Pass a MySQL 8.0.46 binary and a physical D: cache directory.
Each invocation creates new data directories. Existing instances and data are never removed.
The resulting manifest is consumed by release_gate.load_isolated_backend_cohort.
"""
import argparse
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import time
import pymysql


def prepare(cache, binary):
    cache, binary = cache.resolve(), binary.resolve()
    if cache.drive.upper() != 'D:' or cache == Path(cache.anchor):
        raise ValueError('A dedicated physical D: cache directory is required')
    if '8.0.46' not in subprocess.check_output([str(binary), '--version']).decode():
        raise ValueError('MySQL 8.0.46 is required')
    for port in (23316, 57346):
        with socket.socket() as probe:
            probe.bind(('127.0.0.1', port))
    revision = 'r' + str(time.time_ns())
    base = cache / 'release-gate-cohorts' / 'instances' / revision
    base.mkdir(parents=True, exist_ok=False)
    instances = {}
    processes = []
    try:
        for role, port in [('financial', 23316), ('compatibility', 57346)]:
            data = base / role
            data.mkdir()
            temporary = base / (role+'-tmp')
            temporary.mkdir()
            environment = dict(os.environ, TEMP=str(temporary), TMP=str(temporary))
            args = [str(binary), '--no-defaults', '--basedir='+str(binary.parent.parent),
                    '--datadir='+str(data), '--port='+str(port), '--bind-address=127.0.0.1',
                    '--tmpdir='+str(temporary),
                    '--mysqlx=OFF', '--event-scheduler=OFF', '--local-infile=OFF', '--skip-log-bin',
                    '--innodb-buffer-pool-size=128M', '--default-time-zone=+00:00',
                    '--character-set-server=utf8mb4', '--collation-server=utf8mb4_bin',
                    '--log-error='+str(base/(role+'.log'))]
            subprocess.run(args+['--initialize-insecure'], stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, check=True, timeout=120, env=environment)
            child = subprocess.Popen(args, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                     creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0), env=environment)
            processes.append({'pid':child.pid,'port':port,'datadir':str(data)})
            for attempt in range(150):
                if child.poll() is not None:
                    raise RuntimeError('Fresh isolated MySQL exited')
                try:
                    connection = pymysql.connect(host='127.0.0.1', port=port, user='root', password='',
                                                 connect_timeout=1, autocommit=True)
                    break
                except pymysql.Error:
                    time.sleep(.2)
            else:
                raise RuntimeError('Fresh isolated MySQL startup timed out')
            with connection, connection.cursor() as cursor:
                cursor.execute('SELECT @@server_uuid,@@datadir,@@port,@@bind_address,VERSION()')
                identity = cursor.fetchone()
                assert Path(identity[1]).resolve() == data.resolve()
                assert identity[2:] == (port,'127.0.0.1','8.0.46')
                instances[role] = {'uuid':identity[0], 'datadir':str(data)}
                if role == 'compatibility':
                    for name in ['qf_execution_concurrency_test','qf_quick_creation_test']:
                        cursor.execute('CREATE DATABASE `'+name+'` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin')
                    continue
                definitions = [
                    ('migration','payment-main-integration-20261112','p0_integration_migration_20261112'),
                    ('credits','payment-main-integration-20261112','p0_integrated_credits_20261112'),
                    ('songs','payment-main-integration-20261112','p0_song_management_20261112'),
                    ('application','payment-main-integration-20261112','p0_integration_application_20261112'),
                    ('legacy40','payment-main-integration-20261112','p0_integration_legacy40_20261112'),
                    ('core40','payment-main-integration-20261112','p0_core40_application_20261112'),
                    ('overlap','payment-go-live-execution-20261113','p0_dispute_overlap_20261113'),
                    ('history','payment-go-live-execution-20261113','p0_historical_cutover_20261113')]
                for label, directory, prefix in definitions + [('history','payment-go-live-execution-20261113','p0_historical_cutover_20261113')]:
                    selected = revision+'1' if label=='history' and (cache/directory/(label+'-db-private-'+revision+'.json')).exists() else revision
                    name = prefix+selected
                    user = 'fixture_'+secrets.token_hex(10)
                    password = secrets.token_hex(32)
                    cursor.execute('CREATE DATABASE `'+name+'` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin')
                    cursor.execute("CREATE USER %s@'127.0.0.1' IDENTIFIED BY %s",(user,password))
                    cursor.execute('GRANT ALL PRIVILEGES ON `'+name+"`.* TO '"+user+"'@'127.0.0.1'")
                    cfg = dict(host='127.0.0.1',port=port,database=name,user=user,password=password,uuid=identity[0])
                    if label=='application':
                        monitor='monitor_'+secrets.token_hex(8); secret=secrets.token_hex(32)
                        cursor.execute("CREATE USER %s@'127.0.0.1' IDENTIFIED BY %s",(monitor,secret))
                        cursor.execute("GRANT PROCESS ON *.* TO '"+monitor+"'@'127.0.0.1'")
                        cursor.execute('GRANT SELECT ON `'+name+"`.* TO '"+monitor+"'@'127.0.0.1'")
                        cfg['monitor']=dict(user=monitor,password=secret)
                    destination=cache/directory/(label+'-db-private-'+selected+'.json')
                    destination.parent.mkdir(parents=True,exist_ok=True)
                    with destination.open('x',encoding='utf-8') as stream:json.dump(cfg,stream)
        manifest=cache/'release-gate-cohorts'/(revision+'.json')
        manifest.write_text(json.dumps(dict(version=2,revision=revision,carryForwardRevision=revision+'1',
                            compatibilityPort=57346,instances=instances),indent=2),encoding='utf-8')
        return manifest
    finally:
        (base/'processes.json').write_text(json.dumps(processes,indent=2),encoding='utf-8')


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--cache',required=True,type=Path)
    parser.add_argument('--mysqld',required=True,type=Path)
    args=parser.parse_args()
    print(prepare(args.cache,args.mysqld))
