"""Exercise actual Xray local traffic without contacting external hosts.

Use synthetic DNS records and a local HTTP endpoint, with the Android TUN
replaced by a SOCKS inbound. The VPN outbound is replaced by a blackhole;
this tests routing selection, not VLESS transport or Android socket binding.
"""
import http.server
import json
import pathlib
import socket
import subprocess
import sys
import threading
import time

binary, config_dir = sys.argv[1:]
config_dir = pathlib.Path(config_dir)
class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = b"lizercool-route-ok"
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def log_message(self, *args):
        pass

def read_exact(sock, n):
    result = b""
    while len(result) < n:
        part = sock.recv(n - len(result))
        if not part:
            raise OSError("SOCKS closed")
        result += part
    return result

def request(port, target, host, dest_port, literal=False):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=3) as client:
            client.settimeout(4)
            client.sendall(b"\x05\x01\x00")
            if read_exact(client, 2) != b"\x05\x00":
                return False
            address = b"\x01" + socket.inet_aton(target) if literal else b"\x03" + bytes([len(target)]) + target.encode("ascii")
            client.sendall(b"\x05\x01\x00" + address + dest_port.to_bytes(2, "big"))
            head = read_exact(client, 4)
            if head[1] != 0:
                return False
            size = {1: 4, 4: 16}.get(head[3])
            if head[3] == 3:
                size = read_exact(client, 1)[0]
            if size is None:
                return False
            read_exact(client, size + 2)
            client.sendall(f"GET / HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n\r\n".encode("ascii"))
            response = b""
            while len(response) < 8192:
                data = client.recv(8192)
                if not data:
                    break
                response += data
                if b"lizercool-route-ok" in response:
                    return True
            return False
    except OSError:
        return False

def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]

server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
threading.Thread(target=server.serve_forever, daemon=True).start()
try:
    for profile in ("online", "guard", "strict"):
        config = json.loads((config_dir / f"provider-{profile}.json").read_text())
        port = free_port()
        config["inbounds"] = [x for x in config["inbounds"] if x["tag"] == "tun"]
        config["inbounds"][0]["port"] = port
        config["outbounds"] = [
            {"tag": "vpn", "protocol": "blackhole"} if x["tag"] == "vpn" else x
            for x in config["outbounds"]
        ]
        # The fixture uses a local HTTP server. An unclassified destination
        # must not reach it merely because its synthetic DNS answer is local.
        config["dns"]["hosts"].update({
            "full:ya.ru": "127.0.0.1",
            "full:blocked.ru": "127.0.0.1",
            "full:unmatched.example.net": "127.0.0.1",
            "full:generic-test.ru": "127.0.0.1",
            "full:generic-test.su": "127.0.0.1",
            "full:generic-test.xn--p1ai": "127.0.0.1",
            "full:generic-test.ru.example.net": "127.0.0.1",
        })
        # Remove the independent LAN bypass for this synthetic loopback fixture.
        config["routing"]["rules"] = [
            rule for rule in config["routing"]["rules"]
            if not (rule.get("outboundTag") == "direct" and
                    any(ip.startswith(("127.", "10.", "192.168.", "172.16.", "fc00:", "fe80:")) for ip in rule.get("ip", [])))
        ]
        path = config_dir / f"runtime-{profile}.json"
        path.write_text(json.dumps(config))
        with subprocess.Popen([binary, "run", "-config", str(path)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as proc:
            try:
                for _ in range(100):
                    if proc.poll() is not None:
                        raise AssertionError(f"{profile}: Xray exited")
                    try:
                        with socket.create_connection(("127.0.0.1", port), timeout=.1):
                            break
                    except OSError:
                        time.sleep(.05)
                else:
                    raise AssertionError(f"{profile}: no SOCKS listener")
                for name, literal, expected in (
                    ("ya.ru", False, profile != "strict"),
                    ("ya.ru", True, profile != "strict"),
                    ("blocked.ru", False, False),
                    ("blocked.ru", True, False),
                    ("unmatched.example.net", False, False),
                    ("generic-test.ru", True, profile != "strict"),
                    ("generic-test.su", True, profile != "strict"),
                    ("generic-test.xn--p1ai", True, profile != "strict"),
                    ("generic-test.ru.example.net", False, False),
                ):
                    actual = request(port, "127.0.0.1" if literal else name, name, server.server_port, literal)
                    if actual != expected:
                        raise AssertionError(f"{profile}: {name}, literal={literal}, expected={expected}, actual={actual}")
                    print(f"Native traffic {profile}: {name} literal={literal} expected={expected} OK", flush=True)
                # Browser's cached IP deliberately differs from the correct DNS answer.
                # Host sniffing must replace it rather than dial the stale address.
                expected = profile != "strict"
                if request(port, "127.0.0.2", "ya.ru", server.server_port, True) != expected:
                    raise AssertionError(f"{profile}: stale IP must be replaced only for allowed domain")
                print(f"Native stale IP {profile}: expected={expected} OK", flush=True)
            finally:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
finally:
    server.shutdown()
    server.server_close()
