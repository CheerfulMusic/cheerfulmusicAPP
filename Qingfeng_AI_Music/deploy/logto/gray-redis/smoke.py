"""Validate the packaged Redis config with two identities on an isolated loopback fixture."""
import argparse
import hashlib
import re
import socket
import ssl
from pathlib import Path


class RedisError(Exception):
    pass


class Client:
    def __init__(self, context, port):
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        raw = socket.create_connection(("127.0.0.1", port), timeout=2)
        self.sock = context.wrap_socket(raw, server_hostname="127.0.0.1")
        self.reader = self.sock.makefile("rb")

    def command(self, *args):
        fields = [str(arg).encode() for arg in args]
        message = b"*%d\r\n" % len(fields)
        for field in fields:
            message += b"$%d\r\n" % len(field) + field + b"\r\n"
        self.sock.sendall(message)
        line = self.reader.readline()
        kind, value = line[:1], line[1:-2]
        if kind == b"-":
            raise RedisError(value.decode())
        if kind == b"$":
            size = int(value)
            return None if size == -1 else self.reader.read(size + 2)[:-2].decode()
        return value.decode()

    def close(self):
        self.reader.close()
        self.sock.close()


def reject(action, code, reason=None):
    try:
        action()
    except RedisError as error:
        assert str(error).startswith(code), f"expected {code}"
        if reason:
            assert reason in str(error).lower(), f"expected a denial mentioning {reason}"
    else:
        raise AssertionError(f"expected {code}")


def scripts_from(java):
    return dict(re.findall(r'(\w+)\s*=\s*new DefaultRedisScript<>\(\s*"""(.*?)"""', java.read_text(), re.S))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("port", type=int)
    parser.add_argument("--cloud-source", required=True, type=Path)
    parser.add_argument("--lease-source", required=True, type=Path)
    args = parser.parse_args()
    directory = args.directory
    if not 57000 <= args.port < 58000:
        parser.error("test requires a dedicated 57xxx loopback port")

    def context(identity=None):
        result = ssl.create_default_context(cafile=directory / "ca.crt")
        if identity:
            result.load_cert_chain(directory / f"{identity}.crt", directory / f"{identity}.key")
        return result

    try:
        no_cert = Client(context(), args.port)
        try:
            no_cert.command("PING")
        finally:
            no_cert.close()
    except (OSError, ssl.SSLError):
        pass
    else:
        raise AssertionError("client TLS certificate was not required")

    tls = context("a")
    with socket.create_connection(("127.0.0.1", args.port), timeout=2) as raw:
        try:
            tls.wrap_socket(raw, server_hostname="wrong-host.invalid")
        except ssl.SSLCertVerificationError:
            pass
        else:
            raise AssertionError("server address verification was not enforced")

    fixture_app = Path(__file__).resolve().parents[3]
    java = fixture_app / "qf-server/src/main/java/com/qingfeng/music/server/security/SharedLoginState.java"
    scripts = scripts_from(java)
    budget = scripts_from(args.cloud_source)
    lease = scripts_from(args.lease_source)["OPEN"]
    key_base = "qingfeng:{native-login:gray-lab}"
    lock, pending = f"{key_base}:lock", f"{key_base}:pending"
    lease_key = "qingfeng:login:canary:lease:" + (directory / "lease.id").read_text().strip()
    tenant = (directory / "tenant.hash").read_text().strip()
    credential = (directory / "credential.hash").read_text().strip()
    cloud = f"qingfeng:{{logto-directory:{tenant}}}:"
    bucket, pause = f"{cloud}bucket", f"{cloud}pause"
    refresh, token = f"{cloud}{credential}:refresh", f"{cloud}{credential}:token"

    a, b = Client(context("a"), args.port), Client(context("b"), args.port)
    reader_a, reader_b = Client(context("a"), args.port), Client(context("b"), args.port)
    operator = Client(context("operator"), args.port)
    try:
        reject(lambda: a.command("PING"), "NOAUTH")
        reject(lambda: a.command("AUTH", "login-gray-a", "invalid-password"), "WRONGPASS")
        for client, identity in ((a, "a"), (b, "b")):
            secret = (directory / f"{identity}.password").read_text().strip()
            assert client.command("AUTH", f"login-gray-{identity}", secret) == "OK"
            assert client.command("PING") == "PONG"
            assert client.command("SELECT", "0") == "OK"
            assert client.command("CLIENT", "SETNAME", f"login-gray-{identity}") == "OK"
            reject(lambda: client.command("SET", "outside-allowed-prefix", "test"), "NOPERM")
            reject(lambda: client.command("CONFIG", "GET", "port"), "NOPERM")
            reject(lambda: client.command("FLUSHALL"), "NOPERM")
            reject(lambda: client.command("GET", lease_key), "NOPERM")
            reject(lambda: client.command("SET", lease_key, "open", "EX", 30), "NOPERM")
            reject(lambda: client.command("DEL", lease_key), "NOPERM")
            reject(lambda: client.command("EVAL", lease, 1, lease_key), "NOPERM")
            reject(lambda: client.command("GET", f"{cloud}another-fingerprint:token"), "NOPERM")
            reject(lambda: client.command("GET", "qingfeng:{logto-directory:other}:bucket"), "NOPERM")

        assert a.command("EVAL", scripts["TAKE"], 2, lock, pending, "lease-a", 30000) == "ok:"
        assert b.command("EVAL", scripts["TAKE"], 2, lock, pending, "lease-b", 30000) == "busy"
        assert a.command("EVAL", scripts["RENEW"], 1, lock, "lease-a", 30000) == "1"
        assert a.command("EVAL", scripts["FINISH"], 2, lock, pending, "lease-a", "ciphertext-fixture", 30000) == "1"
        assert b.command("EVAL", scripts["TAKE"], 2, lock, pending, "lease-b", 30000) == "ok:ciphertext-fixture"
        assert b.command("EVALSHA", hashlib.sha1(scripts["FINISH"].encode()).hexdigest(),
                         2, lock, pending, "lease-b", "", 0) == "1"
        assert a.command("EVAL", scripts["TAKE"], 2, lock, pending, "lease-c", 30000) == "ok:"
        assert a.command("EVAL", scripts["FINISH"], 2, lock, pending, "lease-a", "stale", 30000) == "0"
        assert a.command("EVAL", scripts["FINISH"], 2, lock, pending, "lease-c", "", 0) == "1"

        assert a.command("EVAL", budget["RESERVE"], 2, bucket, pause, 1, 1) == "0"
        assert int(b.command("EVAL", budget["RESERVE"], 2, bucket, pause, 1, 1)) > 0
        assert b.command("EVAL", budget["PAUSE"], 1, pause, 3000) == "1"
        assert a.command("EVAL", budget["RESERVE"], 2, bucket, pause, 1, 1) == "-1"
        assert a.command("SET", refresh, "owner-a", "PX", 6000, "NX") == "OK"
        assert b.command("EVAL", budget["FINISH_REFRESH"], 2, refresh, token, "owner-b", 3000, "stale") == "0"
        assert a.command("EVAL", budget["FINISH_REFRESH"], 2, refresh, token, "owner-a", 3000, "sealed") == "1"
        assert b.command("GET", token) == "sealed"
        assert b.command("EVAL", budget["INVALIDATE"], 1, token, "sealed") == "1"

        def authenticate(client, role):
            secret = (directory / f"{role}.password").read_text().strip()
            assert client.command("AUTH", f"login-gray-{role}", secret) == "OK"

        authenticate(operator, "lease-operator")
        for reader, identity in ((reader_a, "lease-a"), (reader_b, "lease-b")):
            authenticate(reader, identity)
            assert reader.command("EVAL", lease, 1, lease_key) == "0"
            reject(lambda: reader.command("SET", lease_key, "open", "EX", 30), "NOPERM")
            reject(lambda: reader.command("DEL", lease_key), "NOPERM")
            reject(lambda: reader.command("GET", lease_key + "-different"), "NOPERM")
            reject(lambda: reader.command("GET", token), "NOPERM")
            for write in ("'SET',KEYS[1],ARGV[1]", "'DEL',KEYS[1]", "'PEXPIRE',KEYS[1],ARGV[1]"):
                reject(lambda: reader.command("EVAL", f"return redis.call({write})", 1, lease_key, "3"),
                       "ERR", "can't run this command")

        reject(lambda: operator.command("SET", lease_key + "-different", "open"), "NOPERM")
        reject(lambda: operator.command("SET", pending, "fixture"), "NOPERM")
        reject(lambda: operator.command("EVAL", lease, 1, lease_key), "NOPERM")
        reject(lambda: operator.command("GET", lease_key), "NOPERM")
        assert operator.command("SET", lease_key, "open") == "OK"
        assert reader_a.command("EVAL", lease, 1, lease_key) == "0"
        assert operator.command("DEL", lease_key) == "1"
        assert operator.command("SET", lease_key, "open", "NX", "EX", 30) == "OK"
        assert operator.command("SET", lease_key, "open", "NX", "EX", 60) is None
        for reader in (reader_a, reader_b):
            assert reader.command("EVALSHA", hashlib.sha1(lease.encode()).hexdigest(), 1, lease_key) == "1"
        assert operator.command("DEL", lease_key) == "1"
        for reader in (reader_a, reader_b):
            assert reader.command("EVAL", lease, 1, lease_key) == "0"
    finally:
        a.close()
        b.close()
        reader_a.close()
        reader_b.close()
        operator.close()
    print("PASS Redis TLS and state/lease/operator isolation, Lua write denial, Cloud budget and token scripts, A→B continuation and replay")


if __name__ == "__main__":
    main()
