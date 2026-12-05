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


def reject(action, code):
    try:
        action()
    except RedisError as error:
        assert str(error).startswith(code), f"expected {code}"
    else:
        raise AssertionError(f"expected {code}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("port", type=int)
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
    scripts = dict(re.findall(r'(\w+)=new DefaultRedisScript<>\("""(.*?)"""', java.read_text(), re.S))
    key_base = "qingfeng:{native-login:gray-lab}"
    lock, pending = f"{key_base}:lock", f"{key_base}:pending"

    a, b = Client(context("a"), args.port), Client(context("b"), args.port)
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
    finally:
        a.close()
        b.close()
    print("PASS TLS client/server verification, named ACLs, write fencing, A→B continuation, replay, and stale-lease rejection")


if __name__ == "__main__":
    main()
