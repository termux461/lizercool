"""Native Xray route and TLS regression tests (loopback only).

The Android TUN becomes SOCKS. Native VPN is replaced by blackhole for
negative traffic tests, and by an isolated labeled fixture for route-oracle
tests. VLESS route IDs are tested separately over local TCP. Android socket protection
and QUIC are not exercised.
"""
import contextlib
import copy
import http.server
import json
import pathlib
import socket
import ssl
import subprocess
import sys
import threading
import time

binary, config_dir = sys.argv[1:]
config_dir = pathlib.Path(config_dir)

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = self.server.marker
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass

def make_server(marker, tls=None):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    server.marker = marker
    if tls is not None:
        server.socket = tls.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server

def read_exact(sock, n):
    result = b""
    while len(result) < n:
        part = sock.recv(n - len(result))
        if not part:
            raise OSError("SOCKS closed")
        result += part
    return result

def request(port, target, host, dest_port, literal=False, tls=None):
    # A failed SOCKS handshake is a harness failure, not a successful block.
    with socket.create_connection(("127.0.0.1", port), timeout=3) as client:
        client.settimeout(4)
        client.sendall(b"\x05\x01\x00")
        if read_exact(client, 2) != b"\x05\x00":
            raise AssertionError("Unexpected SOCKS greeting")
        address = (b"\x01" + socket.inet_aton(target) if literal else
                   b"\x03" + bytes([len(target)]) + target.encode("ascii"))
        client.sendall(b"\x05\x01\x00" + address + dest_port.to_bytes(2, "big"))
        head = read_exact(client, 4)
        if head[1] != 0:
            return None
        size = {1: 4, 4: 16}.get(head[3])
        if head[3] == 3:
            size = read_exact(client, 1)[0]
        if size is None:
            raise AssertionError("Malformed SOCKS reply")
        read_exact(client, size + 2)
        try:
            with contextlib.ExitStack() as stack:
                stream = client if tls is None else stack.enter_context(tls.wrap_socket(client, server_hostname=host))
                stream.sendall(f"GET / HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n".encode("ascii"))
                response = b""
                while len(response) < 8192:
                    data = stream.recv(8192)
                    if not data:
                        break
                    response += data
                    if b"\r\n\r\n" in response:
                        body = response.split(b"\r\n\r\n", 1)[1]
                        if body in (b"route-direct", b"route-vpn", b"route-blocked"):
                            return body
                return None
        except OSError:
            return None

def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]

@contextlib.contextmanager
def running(config, name):
    port = free_port()
    config["inbounds"][0]["port"] = port
    path = config_dir / f"runtime-{name}.json"
    path.write_text(json.dumps(config))
    with subprocess.Popen([binary, "run", "-config", str(path)],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as proc:
        try:
            for _ in range(100):
                if proc.poll() is not None:
                    raise AssertionError(f"{name}: Xray exited")
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=.1):
                        break
                except OSError:
                    time.sleep(.05)
            else:
                raise AssertionError(f"{name}: no inbound listener")
            yield port
            if proc.poll() is not None:
                raise AssertionError(f"{name}: Xray exited during test")
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()

cert = config_dir / "fixture-cert.pem"
key = config_dir / "fixture-key.pem"
subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", str(key), "-out", str(cert), "-days", "1",
                "-subj", "/CN=generic-test.ru",
                "-addext", "subjectAltName=DNS:generic-test.ru,DNS:blocked.ru"],
               check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
tls_server_context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
tls_server_context.load_cert_chain(cert, key)
tls_client = ssl.create_default_context(cafile=str(cert))
direct = make_server(b"route-direct")
vpn = make_server(b"route-vpn")
blocked = make_server(b"route-blocked")
secure = make_server(b"route-direct", tls_server_context)
try:
    # Only replace the transport and endpoint. Exercise the app-generated VLESS
    # identities against a single account with two server-side routes.
    def loopback_target(tag, server):
        return {"protocol": "freedom", "tag": tag, "settings": {
            "redirect": f"127.0.0.1:{server.server_port}",
            "finalRules": [{"action": "allow", "ip": ["127.0.0.1/32"], "port": server.server_port}],
        }}

    listener = {
        "inbounds": [{"listen": "127.0.0.1", "protocol": "vless", "settings": {
            "decryption": "none", "clients": [{"id": "00000000-0000-4000-8000-000000000001"}]}}],
        "outbounds": [{"protocol": "blackhole", "tag": "fallback"},
                      loopback_target("first", direct), loopback_target("second", vpn)],
        "routing": {"rules": [{"vlessRoute": 42001, "outboundTag": "first"},
                              {"vlessRoute": 42002, "outboundTag": "second"}]},
    }
    probes = json.loads((config_dir / "routes.json").read_text())["outbounds"]
    with running(listener, "vless-listener") as peer:
        for outbound, expected in zip(probes[1:], (b"route-direct", b"route-vpn"), strict=True):
            outbound.pop("streamSettings")
            outbound["settings"]["vnext"][0].update(address="127.0.0.1", port=peer)
            client = {"inbounds": [{"listen": "127.0.0.1", "protocol": "socks"}], "outbounds": [outbound]}
            with running(client, outbound["tag"]) as port:
                if request(port, "127.0.0.1", "test.example", 80, True) != expected:
                    raise AssertionError(f"Wrong VLESS route for {outbound['tag']}")
    print("Native VLESS route IDs reached distinct endpoints", flush=True)

    for profile in ("online", "guard", "strict", "strict-online"):
        strict = profile.startswith("strict")
        config = json.loads((config_dir / f"provider-{profile}.json").read_text())
        config["inbounds"] = [x for x in config["inbounds"] if x["tag"] == "tun"]
        config["outbounds"] = [
            {"tag": "vpn", "protocol": "blackhole"} if x["tag"] == "vpn" else x
            for x in config["outbounds"]
        ]
        cases = [
            ("ya.ru", False, "direct"),
            ("ya.ru", True, "direct"),
            ("blocked.ru", False, "blocked"),
            ("blocked.ru", True, "blocked"),
            ("unmatched.example.net", False, "vpn" if profile == "online" else "blocked"),
            ("generic-test.ru", True, "direct"),
            ("generic-test.su", True, "direct"),
            ("generic-test.xn--p1ai", True, "direct"),
            ("generic-test.ru.example.net", False, "vpn" if profile == "online" else "blocked"),
        ]
        if strict:
            cases = [(name, literal, "blocked") for name, literal, _ in cases]
        for name, _, _ in cases:
            config["dns"]["hosts"]["full:" + name] = "127.0.0.1"
        config["routing"]["rules"] = [
            rule for rule in config["routing"]["rules"]
            if not (rule.get("outboundTag") == "direct" and
                    any(ip.startswith(("127.", "10.", "192.168.", "172.16.", "fc00:", "fe80:"))
                        for ip in rule.get("ip", [])))
        ]
        with running(config, profile) as port:
            for name, literal, tag in cases:
                expected = b"route-direct" if tag == "direct" else None
                actual = request(port, "127.0.0.1" if literal else name, name, direct.server_port, literal)
                if actual != expected:
                    raise AssertionError(f"{profile}: {name} literal={literal} expected={expected} got={actual}")
                print(f"Native traffic {profile}: {name} literal={literal} expected={tag} OK", flush=True)
            expected = None if strict else b"route-direct"
            if request(port, "127.0.0.2", "ya.ru", direct.server_port, True) != expected:
                raise AssertionError(f"{profile}: stale IP")
            print(f"Native stale IP {profile}: OK", flush=True)
            # Actual TLS handshake with certificate verification and sniffed
            # SNI; the incorrect IP must not be used as the destination.
            if request(port, "127.0.0.2", "generic-test.ru", secure.server_port, True, tls_client) != expected:
                raise AssertionError(f"{profile}: TLS SNI stale IP")
            if request(port, "127.0.0.1", "blocked.ru", secure.server_port, True, tls_client) is not None:
                raise AssertionError(f"{profile}: blocked TLS reached endpoint")
            print(f"Native TLS {profile}: verified SNI and deny OK", flush=True)

        # A negative TCP result alone can be a broken resolver/socket. Replace
        # each denied outbound with a distinct local endpoint and prove the
        # exact routing choice. These synthetic configs are never shipped.
        oracle = copy.deepcopy(config)
        targets = {"vpn": vpn.server_port, "blocked": blocked.server_port}
        oracle["outbounds"] = [
            {"tag": x["tag"], "protocol": "freedom",
             "settings": {"redirect": f"127.0.0.1:{targets[x['tag']]}"}} if x["tag"] in targets else x
            for x in oracle["outbounds"]
        ]
        with running(oracle, profile + "-oracle") as port:
            for name, literal, tag in cases:
                expected = ("route-" + tag).encode()
                actual = request(port, "127.0.0.1" if literal else name, name, direct.server_port, literal)
                if actual != expected:
                    raise AssertionError(f"{profile}: route oracle {name} expected={expected} got={actual}")
                print(f"Native route oracle {profile}: {name} -> {tag} OK", flush=True)
finally:
    for server in (direct, vpn, blocked, secure):
        server.shutdown()
        server.server_close()
