"""One read-only HTTPS availability check from the release monitor's network."""
import argparse
import fcntl
import json
from pathlib import Path
import re
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

import media_health_check as mail


def probe(url):
    try:
        request = Request(url, headers={'User-Agent': 'CheerfulMusic-availability/1', 'Accept': 'application/json'})
        with urlopen(request, timeout=12) as response:
            if response.geturl() != url or response.status != 200:
                return False, 'unexpected response'
            status = json.loads(response.read(8192))
            if isinstance(status, dict):
                enabled, admitted = status.get('enabled'), status.get('admitted')
                if enabled is True and admitted is False:
                    return True, 'invite gate active'
                if enabled is False and admitted is True:
                    return True, 'public entry open'
            return False, 'unexpected invitation policy'
    except HTTPError as error:
        return False, 'HTTP ' + str(error.code)
    except (URLError, OSError, ValueError):
        return False, 'connection or response failed'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--state-dir', type=Path, required=True)
    parser.add_argument('--drill-port', type=int, choices=range(1024, 65536), metavar='PORT')
    parser.add_argument('--drill-id')
    args = parser.parse_args()
    if bool(args.drill_port) != bool(args.drill_id) or (args.drill_id and not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", args.drill_id)):
        parser.error("An isolated drill requires both a port and a unique incident ID")
    directory = args.state_dir.resolve(strict=True)
    scope = 'drill-' + args.drill_id if args.drill_port else 'official-site'
    mail.STATUS = str(directory / (scope + '.json'))
    mail.LOG = str(directory / (scope + '.log'))
    target = ('http://127.0.0.1:' + str(args.drill_port) if args.drill_port else 'https://cheerfulmusic.com')
    with (directory / (scope + '.lock')).open('a+b') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return 2
        healthy, reason = probe(target + '/api/public/invite/status')
        mail.write_status('OK' if healthy else 'FAIL', reason)
        event = '恢复' if healthy else '异常'
        subject = '【人人是歌手】' + ('隔离演练 ' + args.drill_id + ' ' if args.drill_port else '官网限量入口') + event
        mail.maybe_alert(subject, subject + '\n' + reason + '\n' + mail.now_ts(), recovery=healthy)
        print(json.dumps({'healthy': healthy, 'reason': reason, 'scope': scope}))
        return 0 if healthy else 1


if __name__ == '__main__':
    raise SystemExit(main())
