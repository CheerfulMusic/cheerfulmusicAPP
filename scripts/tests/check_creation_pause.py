"""Exercise the opt-in NGINX creation maintenance includes on loopback."""

import argparse
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from pathlib import Path
import socket
import subprocess
import tempfile
from threading import Thread
import time


SNIPPETS = Path(__file__).resolve().parents[2] / 'Qingfeng_AI_Music/deploy/nginx'
# 204 marks only a handoff to this fixture. A real application still verifies authorization and signatures.
PASS = [
    ('GET', '/zh/'), ('GET', '/api/public/invite/status'), ('POST', '/api/public/invite/enter'),
    ('POST', '/api/public/session'), ('POST', '/api/public/auth/native/phone/sign-in'),
    ('GET', '/api/app/agent/conversations/c/events'), ('GET', '/api/app/agent/conversations/c/state'),
    ('GET', '/api/app/agent/conversations/c/messages/r/result'), ('GET', '/api/app/works/w/generations'),
    ('GET', '/api/app/works/w/quick-creations/latest'), ('GET', '/api/app/works/w/lyrics/requests/r'),
    ('GET', '/api/app/works/w/audio/a/download'), ('GET', '/api/app/works/w/audio/a?download=true'),
    ('HEAD', '/api/public/gifts/g/audio'), ('GET', '/api/public/discover/songs/s/1/audio'),
    ('GET', '/api/app/credits'), ('POST', '/api/public/paypal/webhook'), ('POST', '/api/public/stripe/webhook'),
    ('POST', '/api/public/payments/airwallex/webhook'), ('POST', '/api/app/paypal/orders/o/capture'),
    ('POST', '/api/app/distribution/orders/o/checkout/capture'), ('POST', '/api/public/ai/cover/notice/job?signature=fixture'),
]
HOLD = [
    ('POST', '/api/app/agent/conversations/c/messages'), ('POST', '/api/app/works/w/lyrics/generate/submit'),
    ('POST', '/api/app/works/w/lyrics/generate-photo'), ('POST', '/api/app/works/w/generations/submit'),
    ('POST', '/api/app/works/w/quick-creations/r/retry/submit'), ('POST', '/api/app/works/w/section-edits'),
    ('POST', '/api/app/works/w/covers/edits'), ('POST', '/api/app/avatar/generation'),
    ('POST', '/api/app/inspiration/rewrite'), ('POST', '/api/app/music-videos/create'),
    ('POST', '/api/app/works/w/audio/a/lyrics/sync'), ('PATCH', '/api/app/works/w'),
    ('GET', '/api/app/works/w/audio/a/section-context'), ('GET', '/api/new-model-operation'),
]


class Origin(BaseHTTPRequestHandler):
    def respond(self):
        self.server.calls += 1
        self.send_response(204)
        self.send_header('X-Pause-Test-Origin', 'received')
        self.end_headers()

    do_GET = do_HEAD = do_POST = do_PATCH = respond

    def log_message(self, *args):
        pass


def request(port, host, method, path):
    connection = http.client.HTTPConnection('127.0.0.1', port, timeout=3)
    try:
        connection.request(method, path, headers={'Host': host})
        response = connection.getresponse()
        response.read()
        return response.status, response.getheader('X-Pause-Test-Origin')
    finally:
        connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--nginx', required=True, type=Path)
    parser.add_argument('--scratch', required=True, type=Path)
    args = parser.parse_args()
    binary = args.nginx.resolve(strict=True)
    version = subprocess.check_output([binary, '-v'], stderr=subprocess.STDOUT, text=True).strip()
    checked = []
    with tempfile.TemporaryDirectory(prefix='pause-', dir=args.scratch) as directory, HTTPServer(('127.0.0.1', 0), Origin) as origin:
        root = Path(directory).resolve()
        (root / 'logs').mkdir()
        origin.calls = 0
        thread = Thread(target=origin.serve_forever, daemon=True)
        thread.start()
        try:
            with socket.socket() as spare:
                spare.bind(('127.0.0.1', 0))
                port = spare.getsockname()[1]
            conf = root / 'nginx.conf'
            http_map = SNIPPETS / 'creation-pause-http.conf'
            server_rule = SNIPPETS / 'creation-pause-server.conf'
            # Include the maintenance rule on its own vhost. The other vhost proves opt-in behavior.
            host = {'paused.test': f'include "{server_rule}";', 'normal.test': ''}
            servers = ''.join(f'server {{ listen 127.0.0.1:{port}; server_name {name}; {rule} '
                              f'location / {{ proxy_pass http://127.0.0.1:{origin.server_port}; }} }}' for name, rule in host.items())
            conf.write_text(f'events {{}} http {{ include "{http_map}"; {servers} }}\n')
            cmd = [str(binary), '-p', str(root)+'/', '-c', str(conf)]
            syntax = subprocess.run([*cmd, '-t'], capture_output=True, text=True)
            if syntax.returncode:
                raise RuntimeError(syntax.stderr)
            with (root/'process.log').open('w') as log:
                process = subprocess.Popen([*cmd, '-g', 'daemon off;'], stdout=log, stderr=subprocess.STDOUT)
                try:
                    for _ in range(100):
                        if process.poll() is not None:
                            raise RuntimeError('NGINX fixture did not start')
                        try:
                            with socket.create_connection(('127.0.0.1',port), timeout=.3):
                                break
                        except ConnectionRefusedError:
                            time.sleep(.05)
                    for name in host:
                        for method, path in PASS + HOLD:
                            status, reached = request(port, name, method, path)
                            expect = 503 if name=='paused.test' and (method,path) in HOLD else 204
                            if status != expect or (reached=='received') != (expect==204):
                                raise AssertionError(f'{name} {method} {path} returned {status}, origin={reached}')
                            checked.append(dict(vhost=name, method=method, path=path, status=status,
                                                forwarded=reached=='received'))
                    assert origin.calls == sum(row['forwarded'] for row in checked)
                finally:
                    process.terminate()
                    process.wait(timeout=10)
        finally:
            origin.shutdown()
            thread.join(timeout=5)
    source = subprocess.check_output(['git','-C',str(SNIPPETS),'rev-parse','HEAD'],text=True).strip()
    hashes = {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in (http_map,server_rule)}
    print(json.dumps(dict(source=source, nginx=version, snippetSHA256=hashes, checks=checked),indent=2))


if __name__ == '__main__':
    main()
