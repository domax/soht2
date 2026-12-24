#!/usr/bin/env python3
# SOHT2 © Licensed under MIT 2026.
"""
SOHT2 tunnel benchmark: compares the `duplex` and `stream` transports (and plain TCP as a
baseline) on the two most common use cases of the tunnel:

1. an HTTP forward proxy (squid-like: plain HTTP and HTTPS via CONNECT) behind the server;
2. an SSH server behind the server: interactive sessions, remote commands, scp, and `ssh -D`
   SOCKS5 proxying.

It runs the real server and client JARs (soht2-*/build/libs), a mock proxy/origin process, a
user-level `sshd`, and an optional latency/bandwidth-shaping relay between the client and the
server that emulates a WAN link. Only the Python 3.9+ standard library plus the system `java`,
`ssh`, `scp`, `sshd`, `ssh-keygen`, and `openssl` binaries are required.

Usage:
    ./gradlew :soht2-server:bootJar :soht2-client:bootJar
    python3 doc/bench/tunnel-bench.py [--profiles lan,wan,slow] [--modes direct,duplex,stream]
                                      [--quick] [--out-dir build/tunnel-bench]

Results are written as `results.json` and `report.md` (Markdown tables) into the output folder.
"""

import argparse
import asyncio
import base64
import concurrent.futures
import datetime
import http.client
import json
import os
import platform
import shutil
import socket
import ssl
import statistics
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MB = 1_000_000
KB = 1_000

PORTS = {
    "server": 18080,  # soht2-server
    "server_relay": 18081,  # WAN emulation in front of the server
    "local_proxy": 18101,  # client local port -> mock squid (or direct relay)
    "local_ssh": 18102,  # client local port -> sshd (or direct relay)
    "socks": 18103,  # ssh -D
    "mock_proxy": 18201,  # squid-like forward proxy
    "https_origin": 18202,  # TLS origin behind CONNECT
    "http_origin": 18203,  # plain origin reached through SOCKS
    "sshd": 18204,
}

# Max queueing delay of the shaped bottleneck link: further data is held back by TCP
# backpressure instead of queueing, like a router with a bounded buffer.
MAX_QUEUE_DELAY = 0.05

BENCH_USER = "bench"
BENCH_PASSWORD = "Bench#2026x" # NOSONAR python:S2068
ADMIN_PASSWORD = "Admin#2026x"

# Network profiles of the client <-> server link. rtt in ms, rate in Mbit/s per direction (0 means
# unlimited). Workload sizes are scaled so that each profile finishes in a reasonable time.
PROFILES = {
    "lan": dict(  # NOSONAR python:S7498
        title="LAN (loopback, no shaping)", rtt=0, rate=0,
        small_n=200, conn_n=50, bulk_mb=100, reps=3, par_n=32, par_kb=256, par_conc=8,
        exec_n=10, echo_n=300, socks_small_n=100, socks_streams=8),
    "wan": dict(  # NOSONAR python:S7498
        title="WAN (30 ms RTT, 200 Mbit/s)", rtt=30, rate=200,
        small_n=100, conn_n=30, bulk_mb=40, reps=3, par_n=32, par_kb=256, par_conc=8,
        exec_n=8, echo_n=100, socks_small_n=50, socks_streams=8),
    "slow": dict(  # NOSONAR python:S7498
        title="Slow WAN (100 ms RTT, 20 Mbit/s)", rtt=100, rate=20,
        small_n=40, conn_n=15, bulk_mb=8, reps=2, par_n=16, par_kb=128, par_conc=8,
        exec_n=5, echo_n=50, socks_small_n=20, socks_streams=4),
}

# Scenario id -> (group, title, kind). kind: latency (lower is better), throughput (higher is
# better), duration (lower is better).
SCENARIOS = {
    "http_keepalive": ("Proxy", "HTTP GET 1 KB, keep-alive connection", "latency"),
    "https_new_conn": ("Proxy", "HTTPS new connection: CONNECT + TLS + GET 1 KB", "latency"),
    "https_download": ("Proxy", "HTTPS download (bulk)", "throughput"),
    "https_upload": ("Proxy", "HTTPS upload (bulk)", "throughput"),
    "https_parallel": ("Proxy", "Page load: parallel HTTPS connections", "duration"),
    "ssh_exec": ("SSH", "ssh connect + run command", "latency"),
    "ssh_echo": ("SSH", "Interactive keystroke echo", "latency"),
    "ssh_echo_load": ("SSH", "Keystroke echo while another session runs scp", "latency"),
    "scp_upload": ("SSH", "scp upload (bulk, existing connection)", "throughput"),
    "scp_download": ("SSH", "scp download (bulk, existing connection)", "throughput"),
    "socks_small": ("SOCKS5", "New SOCKS connection + HTTP GET 1 KB", "latency"),
    "socks_download": ("SOCKS5", "SOCKS download, 1 stream (bulk)", "throughput"),
    "socks_parallel": ("SOCKS5", "SOCKS download, parallel streams (bulk)", "throughput"),
}


# --------------------------------------------------------------------------------------------
# WAN emulation relay (runs as a separate process: `tunnel-bench.py relay ...`)
# --------------------------------------------------------------------------------------------


class Link:
    """One direction of the emulated link, shared by all relayed connections (rate is bytes/s)."""

    def __init__(self, rate):
        self.rate = rate
        self.free = 0.0

    def due(self, now, size, delay):
        if not self.rate:
            return now + delay
        start = max(now, self.free)
        self.free = start + size / self.rate
        return self.free + delay


async def relay_main(  # NOSONAR python:S3776
        listen, target_port, rtt_ms, rate_mbit):
    delay = rtt_ms / 2000.0
    up, down = Link(rate_mbit * 125_000), Link(rate_mbit * 125_000)

    async def pump(reader, writer, link):
        loop = asyncio.get_running_loop()
        queue = asyncio.Queue(128)

        async def read():
            last = 0.0
            try:
                while True:
                    while link.rate and link.free - loop.time() > MAX_QUEUE_DELAY:  # NOSONAR python:S7484
                        await asyncio.sleep(link.free - loop.time() - MAX_QUEUE_DELAY)
                    data = await reader.read(65536)
                    now = loop.time()
                    due = link.due(now, len(data), delay) if data else now + delay
                    last = max(last, due)
                    await queue.put((last, data))
                    if not data:
                        return
            except Exception:
                await queue.put((loop.time(), None))

        async def write():
            while True:
                due, data = await queue.get()
                wait = due - loop.time()
                if wait > 0:
                    await asyncio.sleep(wait)
                if data is None:
                    writer.transport.abort()
                    return
                if not data:
                    try:
                        writer.write_eof()
                    except Exception:
                        pass
                    return
                writer.write(data)
                await writer.drain()

        reader_task = asyncio.ensure_future(read())
        try:
            await write()
        finally:
            reader_task.cancel()

    async def handle(client_reader, client_writer):
        try:
            server_reader, server_writer = await asyncio.open_connection("127.0.0.1", target_port)
        except Exception:
            client_writer.transport.abort()
            return
        results = await asyncio.gather(
            pump(client_reader, server_writer, up),
            pump(server_reader, client_writer, down),
            return_exceptions=True)
        failed = any(isinstance(r, Exception) for r in results)
        for writer in (client_writer, server_writer):
            if failed:
                writer.transport.abort()
            else:
                writer.close()

    server = await asyncio.start_server(handle, "127.0.0.1", listen, backlog=512)
    async with server:
        await server.serve_forever()


# --------------------------------------------------------------------------------------------
# Mock remote resources (runs as a separate process: `tunnel-bench.py mocks ...`)
# --------------------------------------------------------------------------------------------

PAYLOAD = os.urandom(1 << 20)  # incompressible, like TLS/SSH traffic


class OriginMixin:
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def log_message(self, *args):  # NOSONAR python:S1186
        pass

    def serve_get(self):
        parts = urllib.parse.urlsplit(self.path).path.split("/")
        if len(parts) != 3 or parts[1] != "bytes":
            self.send_error(404)
            return
        size = int(parts[2])
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(size))
        self.end_headers()
        view, left = memoryview(PAYLOAD), size
        while left > 0:
            chunk = min(left, len(PAYLOAD))
            self.wfile.write(view[:chunk])
            left -= chunk

    def serve_post(self):
        size = left = int(self.headers.get("Content-Length", 0))
        while left > 0:
            chunk = self.rfile.read(min(left, 1 << 20))
            if not chunk:
                break
            left -= len(chunk)
        body = str(size - left).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class OriginHandler(OriginMixin, BaseHTTPRequestHandler):
    def do_GET(self):
        self.serve_get()

    def do_POST(self):
        self.serve_post()


class TlsOriginHandler(OriginHandler):
    def setup(self):
        self.request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.request.do_handshake()
        super().setup()


def copy_stream(src, dst):
    try:
        while True:
            data = src.recv(262144)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    try:
        dst.shutdown(socket.SHUT_WR)
    except OSError:
        pass


class ProxyHandler(OriginMixin, BaseHTTPRequestHandler):
    """Squid-like forward proxy: serves absolute-URI GET/POST itself (like cache hits) and
    tunnels CONNECT to the TLS origin regardless of the requested host."""

    https_port = 0

    def do_GET(self):
        self.serve_get()

    def do_POST(self):
        self.serve_post()

    def do_CONNECT(self):
        upstream = socket.create_connection(("127.0.0.1", self.https_port))
        upstream.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.send_response(200, "Connection established")
        self.end_headers()
        self.close_connection = True
        back = threading.Thread(target=copy_stream, args=(upstream, self.connection), daemon=True)
        back.start()
        copy_stream(self.connection, upstream)
        back.join()
        upstream.close()


class MockServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 512


# noinspection argument-list
def mocks_main(args):
    ProxyHandler.https_port = args.https_port
    servers = [
        MockServer(("127.0.0.1", args.proxy_port), ProxyHandler),
        MockServer(("127.0.0.1", args.http_port), OriginHandler),
    ]
    tls = MockServer(("127.0.0.1", args.https_port), TlsOriginHandler)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(args.cert, args.key)
    tls.socket = context.wrap_socket(tls.socket, server_side=True, do_handshake_on_connect=False)
    servers.append(tls)
    for server in servers:
        threading.Thread(target=server.serve_forever, daemon=True).start()
    threading.Event().wait()


# --------------------------------------------------------------------------------------------
# Orchestration helpers
# --------------------------------------------------------------------------------------------


def log(message):
    print(f"[{datetime.datetime.now():%H:%M:%S}] {message}", flush=True)


def port_open(port):
    with socket.socket() as s:
        s.settimeout(0.5)
        return s.connect_ex(("127.0.0.1", port)) == 0


def wait_port(port, timeout=60, proc=None):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if port_open(port):
            return
        if proc is not None and proc.poll() is not None:
            raise RuntimeError(f"process exited ({proc.returncode}) before port {port} opened")
        time.sleep(0.2)
    raise TimeoutError(f"port {port} did not open within {timeout}s")


class Procs:
    def __init__(self, logs):
        self.logs = logs
        self.items = []

    def start(self, name, args, cwd=None):
        log_file = open(self.logs / f"{name}.log", "ab")
        proc = subprocess.Popen(args, cwd=cwd, stdout=log_file, stderr=subprocess.STDOUT,
                                stdin=subprocess.DEVNULL)
        self.items.append((proc, log_file))
        return proc

    def stop(self, proc, timeout=30):
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()
        for item in list(self.items):  # NOSONAR python:S7504
            if item[0] is proc:
                item[1].close()
                self.items.remove(item)

    def stop_all(self):
        for proc, _ in list(reversed(self.items)):  # NOSONAR python:S7504
            self.stop(proc)


def relay(procs, name, listen, target, profile):
    proc = procs.start(name, [sys.executable, __file__, "relay", "--listen", str(listen),
                              "--target", str(target), "--rtt", str(profile["rtt"]),
                              "--rate", str(profile["rate"])])
    wait_port(listen, 15, proc)
    return proc


def cpu_seconds(pids):
    total = 0.0
    for pid in pids:
        out = subprocess.run(["ps", "-o", "time=", "-p", str(pid)], capture_output=True,
                             text=True).stdout.strip()
        if not out:
            continue
        days, _, clock = out.rpartition("-")
        seconds = 0.0
        for part in clock.split(":"):
            seconds = seconds * 60 + float(part)
        total += seconds + (int(days) * 86400 if days else 0)
    return total


def percentile(values, q):
    ordered = sorted(values)
    if not ordered:
        return float("nan")
    k = (len(ordered) - 1) * q
    lo, hi = int(k), min(int(k) + 1, len(ordered) - 1)
    return ordered[lo] + (ordered[hi] - ordered[lo]) * (k - lo)


def recv_exact(sock, size):
    data = bytearray()
    while len(data) < size:
        chunk = sock.recv(size - len(data))
        if not chunk:
            raise EOFError("connection closed")
        data += chunk
    return bytes(data)


def payload_chunks(size, chunk=1 << 20):
    view, left = memoryview(PAYLOAD), size
    while left > 0:
        n = min(left, chunk)
        yield view[:n]
        left -= n


def unverified_tls():
    context = ssl.create_default_context()  # NOSONAR python:S5527
    context.check_hostname = False
    context.verify_mode = ssl.CERT_NONE  # NOSONAR python:S4830
    return context


# --------------------------------------------------------------------------------------------
# Scenarios. Each returns a list of samples: seconds (latency/duration) or MB/s (throughput).
# --------------------------------------------------------------------------------------------


class Bench:
    def __init__(self, work, proxy_port, ssh_port, profile, procs):
        self.work = work
        self.proxy_port = proxy_port
        self.ssh_port = ssh_port
        self.p = profile
        self.procs = procs
        self.tls = unverified_tls()
        self.control = None

    # ---- proxy ----

    def https(self):
        conn = http.client.HTTPSConnection("127.0.0.1", self.proxy_port, context=self.tls,
                                           timeout=300, blocksize=1 << 20)
        conn.set_tunnel("origin.test", 443)
        return conn

    @staticmethod
    def drain(response):
        total = 0
        while chunk := response.read(1 << 20):
            total += len(chunk)
        return total

    def http_keepalive(self, n=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.proxy_port, timeout=60)
        samples = []
        for _ in range(n or self.p["small_n"]):
            start = time.perf_counter()
            conn.request("GET", "http://origin.test/bytes/1024")
            response = conn.getresponse()
            assert len(response.read()) == 1024
            samples.append(time.perf_counter() - start)
        conn.close()
        return samples

    def https_get(self, size):
        conn = self.https()
        try:
            start = time.perf_counter()
            conn.request("GET", f"/bytes/{size}")
            got = self.drain(conn.getresponse())
            assert got == size, f"got {got} of {size} bytes"
            return time.perf_counter() - start
        finally:
            conn.close()

    def https_new_conn(self, n=None):
        return [self.https_get(KB) for _ in range(n or self.p["conn_n"])]

    def https_download(self, size=None, reps=None):
        size = size or self.p["bulk_mb"] * MB
        return [size / MB / self.https_get(size) for _ in range(reps or self.p["reps"])]

    def https_upload(self, size=None, reps=None):
        size = size or self.p["bulk_mb"] * MB
        samples = []
        for _ in range(reps or self.p["reps"]):
            conn = self.https()
            try:
                start = time.perf_counter()
                conn.request("POST", "/upload", body=payload_chunks(size),
                             headers={"Content-Length": str(size)})
                assert int(conn.getresponse().read()) == size
                samples.append(size / MB / (time.perf_counter() - start))
            finally:
                conn.close()
        return samples

    def https_parallel(self):
        size = self.p["par_kb"] * KB
        start = time.perf_counter()
        with concurrent.futures.ThreadPoolExecutor(self.p["par_conc"]) as pool:
            list(pool.map(lambda _: self.https_get(size), range(self.p["par_n"])))
        return [time.perf_counter() - start]

    # ---- ssh ----

    def ssh_args(self, *extra):
        return ["-F", "/dev/null", "-i", str(self.work / "userkey"),
                "-o", "StrictHostKeyChecking=no", "-o", "UserKnownHostsFile=/dev/null",
                "-o", "BatchMode=yes", "-o", "LogLevel=ERROR", "-o", "Compression=no",
                "-o", "ConnectTimeout=60", *extra]

    def ssh(self, *command, opts=()):
        return ["ssh", *self.ssh_args("-p", str(self.ssh_port), *opts), "127.0.0.1", *command]

    def scp(self, src, dst):
        mux = ("-o", f"ControlPath={self.control}", "-o", "ControlMaster=no") \
            if self.control else ()
        return ["scp", "-q", *self.ssh_args("-P", str(self.ssh_port), *mux), src, dst]

    def start_master(self):
        """Starts an SSH ControlMaster that scp reuses, so bulk results exclude SSH handshakes."""
        self.control = os.path.join(tempfile.mkdtemp(prefix="sb-", dir="/tmp"), "cm")
        proc = self.procs.start("ssh-master", self.ssh(opts=("-M", "-S", self.control, "-N")))
        deadline = time.monotonic() + 60
        while subprocess.run(["ssh", "-S", self.control, "-O", "check", "127.0.0.1"],
                             capture_output=True).returncode:
            if proc.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError("SSH ControlMaster failed to start")
            time.sleep(0.2)
        return proc

    def stop_master(self, proc):
        self.procs.stop(proc)
        shutil.rmtree(os.path.dirname(self.control), ignore_errors=True)
        self.control = None

    def ssh_exec(self, n=None):
        samples = []
        for _ in range(n or self.p["exec_n"]):
            start = time.perf_counter()
            subprocess.run(self.ssh("true"), check=True, timeout=120, stdin=subprocess.DEVNULL)
            samples.append(time.perf_counter() - start)
        return samples

    def echo_session(self):
        proc = subprocess.Popen(self.ssh("cat", opts=("-T",)), stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, bufsize=0)
        self.echo(proc)  # wait until the session is ready
        return proc

    @staticmethod
    def echo(proc):
        start = time.perf_counter()
        proc.stdin.write(b"x\n")
        got = b""
        while len(got) < 2:
            chunk = os.read(proc.stdout.fileno(), 2 - len(got))
            if not chunk:
                raise EOFError("ssh session closed")
            got += chunk
        return time.perf_counter() - start

    @staticmethod
    def close_echo(proc):
        proc.stdin.close()
        try:
            proc.wait(30)
        except subprocess.TimeoutExpired:
            proc.kill()

    def ssh_echo(self, n=None):
        proc = self.echo_session()
        try:
            return [self.echo(proc) for _ in range(n or self.p["echo_n"])]
        finally:
            self.close_echo(proc)

    def payload_file(self, size):
        path = self.work / f"payload-{size}.bin"
        if not path.exists():
            with open(path, "wb") as f:
                for chunk in payload_chunks(size):
                    f.write(chunk)
        return path

    def scp_transfer(self, upload, size=None, reps=None):
        size = size or self.p["bulk_mb"] * MB
        src = self.payload_file(size)
        dst = self.work / "scp-target.bin"
        samples = []
        for _ in range(reps or self.p["reps"]):
            args = self.scp(str(src), f"127.0.0.1:{dst}") if upload \
                else self.scp(f"127.0.0.1:{src}", str(dst))
            start = time.perf_counter()
            subprocess.run(args, check=True, timeout=1800, stdin=subprocess.DEVNULL)
            samples.append(size / MB / (time.perf_counter() - start))
            assert dst.stat().st_size == size
            dst.unlink()
        return samples

    def scp_upload(self):
        return self.scp_transfer(True)

    def scp_download(self):
        return self.scp_transfer(False)

    def ssh_echo_load(self):
        """Keystroke echo latency in one SSH session while another session runs scp downloads."""
        proc = self.echo_session()
        stop, errors = threading.Event(), []

        def load():
            try:
                while not stop.is_set():
                    self.scp_transfer(False, reps=1)
            except Exception as e:  # noqa
                errors.append(e)

        loader = threading.Thread(target=load)
        try:
            loader.start()
            time.sleep(0.5 + self.p["rtt"] * 0.02)  # let the transfer ramp up
            samples = []
            for _ in range(max(20, self.p["echo_n"] // 3)):
                if errors:
                    raise errors[0]
                samples.append(self.echo(proc))
                time.sleep(0.02)
            return samples
        finally:
            stop.set()
            loader.join()
            self.close_echo(proc)

    # ---- socks ----

    def start_socks(self):
        proc = self.procs.start("ssh-socks", self.ssh(opts=(
            "-N", "-D", f"127.0.0.1:{PORTS['socks']}", "-o", "ExitOnForwardFailure=yes")))
        wait_port(PORTS["socks"], 60, proc)
        return proc

    @staticmethod
    def socks_get(size):
        start = time.perf_counter()
        with socket.create_connection(("127.0.0.1", PORTS["socks"]), timeout=300) as s:
            s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            s.sendall(b"\x05\x01\x00")
            assert recv_exact(s, 2) == b"\x05\x00"
            s.sendall(b"\x05\x01\x00\x01" + socket.inet_aton("127.0.0.1")
                      + PORTS["http_origin"].to_bytes(2, "big"))
            reply = recv_exact(s, 10)
            assert reply[1] == 0, f"SOCKS error {reply[1]}"
            s.sendall(f"GET /bytes/{size} HTTP/1.1\r\nHost: origin.test\r\n"
                      f"Connection: close\r\n\r\n".encode())
            total = 0
            while chunk := s.recv(1 << 20):
                total += len(chunk)
            assert total > size, f"got {total} bytes for {size}"
        return time.perf_counter() - start

    def socks_small(self, n=None):
        return [self.socks_get(KB) for _ in range(n or self.p["socks_small_n"])]

    def socks_download(self):
        size = self.p["bulk_mb"] * MB
        return [size / MB / self.socks_get(size) for _ in range(self.p["reps"])]

    def socks_parallel(self):
        streams = self.p["socks_streams"]
        size = self.p["bulk_mb"] * MB // streams
        samples = []
        for _ in range(self.p["reps"]):
            start = time.perf_counter()
            with concurrent.futures.ThreadPoolExecutor(streams) as pool:
                list(pool.map(lambda _: self.socks_get(size), range(streams)))
            samples.append(size * streams / MB / (time.perf_counter() - start))
        return samples

    def warmup(self):
        self.http_keepalive(30)
        self.https_new_conn(5)
        self.https_download(5 * MB, 1)
        self.https_upload(5 * MB, 1)
        self.ssh_exec(2)
        self.ssh_echo(30)
        self.scp_transfer(True, 5 * MB, 1)


# --------------------------------------------------------------------------------------------
# Main run
# --------------------------------------------------------------------------------------------


def prepare_work(work):
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
                    "-subj", "/CN=origin.test", "-keyout", str(work / "tls.key"),
                    "-out", str(work / "tls.crt")], check=True, capture_output=True)
    for key in ("hostkey", "userkey"):
        subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", str(work / key)],
                       check=True)
    shutil.copy(work / "userkey.pub", work / "authorized_keys")
    (work / "sshd_config").write_text(f"""\
Port {PORTS['sshd']}
ListenAddress 127.0.0.1
HostKey {work / 'hostkey'}
AuthorizedKeysFile {work / 'authorized_keys'}
PasswordAuthentication no
KbdInteractiveAuthentication no
UsePAM no
StrictModes no
PidFile {work / 'sshd.pid'}
Subsystem sftp {sftp_server()}
""")


def sftp_server():
    for candidate in ("/usr/libexec/sftp-server", "/usr/lib/openssh/sftp-server",
                      "/usr/lib/ssh/sftp-server", "/usr/libexec/openssh/sftp-server"):
        if os.path.exists(candidate):
            return candidate
    return "internal-sftp"


def find_jar(module):
    return next(iter(sorted((ROOT / f"soht2-{module}/build/libs").glob(
        f"soht2-{module}-*[0-9].jar"))), None)


def start_server(procs, work, java, extra_args):
    cwd = work / "server"
    cwd.mkdir()
    proc = procs.start("server", [
        java, "-jar", str(find_jar("server")), f"--server.port={PORTS['server']}",
        "--server.address=127.0.0.1", "--soht2.server.database-path=./soht2",
        f"--soht2.server.default-admin-password={ADMIN_PASSWORD}",
        f"--soht2.server.open-api-server-url=http://127.0.0.1:{PORTS['server']}",
        "--logging.level.root=warn", *extra_args], cwd=cwd)
    deadline = time.monotonic() + 120
    url = f"http://127.0.0.1:{PORTS['server']}/actuator/health"
    while True:
        try:
            with urllib.request.urlopen(url, timeout=2) as r:
                if r.status == 200:
                    break
        except Exception:
            if proc.poll() is not None or time.monotonic() > deadline:
                raise RuntimeError("server failed to start, see logs/server.log")
            time.sleep(0.5)
    query = urllib.parse.urlencode(
        {"username": BENCH_USER, "password": BENCH_PASSWORD, "target": "*:*"})
    credentials = base64.b64encode(f"admin:{ADMIN_PASSWORD}".encode()).decode()
    request = urllib.request.Request(
        f"http://127.0.0.1:{PORTS['server']}/api/user?{query}", method="POST",
        headers={"Authorization": f"Basic {credentials}", "X-SOHT2-Client": "soht2-client"})
    urllib.request.urlopen(request, timeout=10).close()
    return proc


def start_client(procs, work, java, transport, server_port, tag, extra_args):
    cwd = work / f"client-{tag}"
    cwd.mkdir()
    (cwd / "application-client.yaml").write_text(f"""\
soht2.client:
  url: http://127.0.0.1:{server_port}/api/connection
  transport: {transport}
  username: {BENCH_USER}
  password: "{BENCH_PASSWORD}"
  connections:
    - local-port: {PORTS['local_proxy']}
      remote-host: 127.0.0.1
      remote-port: {PORTS['mock_proxy']}
    - local-port: {PORTS['local_ssh']}
      remote-host: 127.0.0.1
      remote-port: {PORTS['sshd']}
logging.level:
  root: warn
  net.soht2.client.service.ConnectionService: debug
""")
    proc = procs.start(f"client-{tag}", [java, "-jar", str(find_jar("client")), *extra_args],
                       cwd=cwd)
    wait_port(PORTS["local_proxy"], 120, proc)
    wait_port(PORTS["local_ssh"], 30, proc)
    return proc


def run_mode(  # NOSONAR python:S3776
        procs, work, java, mode, profile_name, profile, server_proc, results, client_args):
    tag = f"{profile_name}-{mode}"
    shaped = profile["rtt"] or profile["rate"]
    started, pids = [], []
    if mode == "direct":
        if shaped:
            started.append(relay(procs, f"relay-{tag}-proxy", PORTS["local_proxy"],
                                 PORTS["mock_proxy"], profile))
            started.append(relay(procs, f"relay-{tag}-ssh", PORTS["local_ssh"], PORTS["sshd"],
                                 profile))
            proxy_port, ssh_port = PORTS["local_proxy"], PORTS["local_ssh"]
        else:
            proxy_port, ssh_port = PORTS["mock_proxy"], PORTS["sshd"]
    else:
        server_port = PORTS["server_relay"] if shaped else PORTS["server"]
        client = start_client(procs, work, java, mode, server_port, tag, client_args)
        started.append(client)
        pids = [server_proc.pid, client.pid]
        proxy_port, ssh_port = PORTS["local_proxy"], PORTS["local_ssh"]

    bench = Bench(work, proxy_port, ssh_port, profile, procs)
    out = results.setdefault(profile_name, {}).setdefault(mode, {})
    socks = master = None
    try:
        log(f"{tag}: warm-up")
        bench.warmup()
        master = bench.start_master()
        for scenario in SCENARIOS:
            if scenario.startswith("socks") and socks is None:
                socks = bench.start_socks()
            log(f"{tag}: {scenario}")
            cpu_before = cpu_seconds(pids) if pids else None
            try:
                samples = getattr(bench, scenario)()
                out[scenario] = {"samples": samples}
                if pids:
                    out[scenario]["cpu"] = cpu_seconds(pids) - cpu_before
            except Exception as e:
                log(f"{tag}: {scenario} FAILED: {e!r}")
                out[scenario] = {"error": repr(e)}
    finally:
        if socks is not None:
            procs.stop(socks)
        if master is not None:
            bench.stop_master(master)
        for proc in started:
            procs.stop(proc)
        time.sleep(1)
    if mode != "direct":
        client_log = (procs.logs / f"client-{tag}.log").read_text(errors="replace")
        upgraded = client_log.count(" - upgraded")
        fallbacks = client_log.count("falling back")
        out["_check"] = {"stream_upgrades": upgraded, "stream_fallbacks": fallbacks}
        if mode == "stream" and (fallbacks or not upgraded):
            log(f"{tag}: WARNING stream upgrades={upgraded}, fallbacks={fallbacks}")


def summarize(kind, samples):
    if kind == "throughput":
        return {"median": statistics.median(samples), "min": min(samples), "max": max(samples)}
    if kind == "duration":
        return {"median": statistics.median(samples)}
    ms = [s * 1000 for s in samples]
    return {"p50": percentile(ms, 0.5), "p95": percentile(ms, 0.95), "n": len(ms)}


def headline(kind, summary):
    return summary["median"] if kind in ("throughput", "duration") else summary["p50"]


def fmt_cell(kind, entry):
    if entry is None:
        return "—"
    if "error" in entry:
        return "error"
    s = summarize(kind, entry["samples"])
    if kind == "throughput":
        return f"{s['median']:.1f} MB/s"
    if kind == "duration":
        return f"{s['median']:.2f} s"
    return f"{s['p50']:.1f} / {s['p95']:.1f} ms"


def advantage(kind, duplex, stream):
    """Relative advantage of stream over duplex in percent (positive: stream is better)."""
    if not duplex or not stream or "error" in duplex or "error" in stream:
        return "—"
    d = headline(kind, summarize(kind, duplex["samples"]))
    s = headline(kind, summarize(kind, stream["samples"]))
    value = (s - d) / d if kind == "throughput" else (d - s) / d
    return f"{value * 100:+.0f} %"


def render(results, env, profiles, modes):
    lines = ["# SOHT2 tunnel benchmark results", "",
             f"Generated by `doc/bench/tunnel-bench.py` on {env['date']}.", "",
             "| Item | Value |", "|---|---|"]
    lines += [f"| {k} | {v} |" for k, v in env.items() if k != "date"]
    lines += ["", "Latency cells are `p50 / p95`; throughput is the median of repetitions "
              "(1 MB = 10^6 bytes); *stream vs duplex* is the relative advantage of stream on "
              "the headline value (p50, median) — positive means stream is better. CPU is the "
              "client + server JVM CPU time spent during the scenario.", ""]
    both = "duplex" in modes and "stream" in modes
    for name in profiles:
        p = PROFILES[name]
        data = results.get(name, {})
        lines += [f"## {p['title']}", "",
                  f"Bulk size {p['bulk_mb']} MB × {p['reps']} reps; page load {p['par_n']} × "
                  f"{p['par_kb']} KB over {p['par_conc']} connections; SOCKS parallel "
                  f"{p['socks_streams']} streams.", ""]
        header = ["Group", "Scenario", *modes]
        if both:
            header += ["stream vs duplex", "CPU duplex / stream"]
        lines += ["| " + " | ".join(header) + " |", "|" + "---|" * len(header)]
        for scenario, (group, title, kind) in SCENARIOS.items():
            row = [group, title]
            row += [fmt_cell(kind, data.get(m, {}).get(scenario)) for m in modes]
            if both:
                duplex = data.get("duplex", {}).get(scenario)
                stream = data.get("stream", {}).get(scenario)
                row.append(advantage(kind, duplex, stream))
                cpu = [f"{e['cpu']:.1f}" if e and "cpu" in e else "—" for e in (duplex, stream)]
                row.append(f"{cpu[0]} / {cpu[1]} s")
            lines.append("| " + " | ".join(row) + " |")
        checks = {m: data.get(m, {}).get("_check") for m in modes if m != "direct"}
        lines += ["", "Transport check (client log): " + ", ".join(
            f"{m}: {c['stream_upgrades']} stream upgrades, {c['stream_fallbacks']} fallbacks"
            for m, c in checks.items() if c), ""]
    return "\n".join(lines) + "\n"


def environment(java):
    def cmd(*args):
        r = subprocess.run(args, capture_output=True, text=True)
        out = (r.stdout + r.stderr).strip()
        return out.splitlines()[0] if out else "?"

    cpu = cmd("sysctl", "-n", "machdep.cpu.brand_string") if sys.platform == "darwin" \
        else platform.processor()
    return {
        "date": datetime.datetime.now().strftime("%Y-%m-%d %H:%M"),
        "SOHT2 version": (ROOT / "VERSION").read_text().strip(),
        "Git commit": cmd("git", "-C", str(ROOT), "rev-parse", "--short", "HEAD"),
        "OS": f"{platform.system()} {platform.release()} ({platform.machine()})",
        "CPU": f"{cpu}, {os.cpu_count()} cores",
        "Java": cmd(java, "-version"),
        "OpenSSH": cmd("ssh", "-V"),
        "Python": platform.python_version(),
    }


# noinspection bad-argument-type
def main_run(args):  # NOSONAR python:S3776
    profiles = [p for p in args.profiles.split(",") if p]
    modes = [m for m in args.modes.split(",") if m]
    for p in profiles:
        if p not in PROFILES:
            sys.exit(f"unknown profile {p}, expected one of {list(PROFILES)}")
    if args.quick:
        for p in PROFILES.values():
            p.update(small_n=20, conn_n=5, bulk_mb=max(2, p["bulk_mb"] // 10), reps=1, par_n=8,
                     exec_n=2, echo_n=20, socks_small_n=5)
    busy = [name for name, port in PORTS.items() if port_open(port)]
    if busy:
        sys.exit(f"ports already in use: {', '.join(f'{n}={PORTS[n]}' for n in busy)}")
    java = shutil.which("java") or sys.exit("java not found")
    if not find_jar("server") or not find_jar("client"):
        sys.exit("JARs not found; run ./gradlew :soht2-server:bootJar :soht2-client:bootJar")

    out_dir = Path(args.out_dir).resolve() / datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    logs = out_dir / "logs"
    logs.mkdir(parents=True)
    work = out_dir / "work"
    work.mkdir()
    procs = Procs(logs)
    results = {}
    env = environment(java)
    if args.server_arg:
        env["Server args"] = " ".join(f"`{a}`" for a in args.server_arg)
    if args.client_arg:
        env["Client args"] = " ".join(f"`{a}`" for a in args.client_arg)
    try:
        prepare_work(work)
        mocks = procs.start("mocks", [
            sys.executable, __file__, "mocks", "--proxy-port", str(PORTS["mock_proxy"]),
            "--https-port", str(PORTS["https_origin"]), "--http-port", str(PORTS["http_origin"]),
            "--cert", str(work / "tls.crt"), "--key", str(work / "tls.key")])
        for port in ("mock_proxy", "https_origin", "http_origin"):
            wait_port(PORTS[port], 15, mocks)
        sshd_bin = "/usr/sbin/sshd" if os.path.exists("/usr/sbin/sshd") else shutil.which("sshd")
        sshd = procs.start("sshd", [sshd_bin, "-D", "-e", "-f", str(work / "sshd_config")])
        wait_port(PORTS["sshd"], 15, sshd)
        server = None
        if any(m != "direct" for m in modes):
            log("starting server")
            server = start_server(procs, work, java, args.server_arg)
        for name in profiles:
            profile = PROFILES[name]
            server_relay = None
            if server and (profile["rtt"] or profile["rate"]):
                server_relay = relay(procs, f"relay-{name}-server", PORTS["server_relay"],
                                     PORTS["server"], profile)
            for mode in modes:
                run_mode(procs, work, java, mode, name, profile, server, results, args.client_arg)
                (out_dir / "results.json").write_text(json.dumps(
                    {"env": env, "profiles": {k: PROFILES[k] for k in profiles},
                     "results": results}, indent=1))
            if server_relay:
                procs.stop(server_relay)
    finally:
        procs.stop_all()
        shutil.rmtree(work, ignore_errors=True)
    report = render(results, env, profiles, modes)
    (out_dir / "report.md").write_text(report)
    print(report)
    log(f"results: {out_dir}")


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command")
    r = sub.add_parser("relay", help="internal: WAN emulation relay")
    r.add_argument("--listen", type=int, required=True)
    r.add_argument("--target", type=int, required=True)
    r.add_argument("--rtt", type=float, default=0)
    r.add_argument("--rate", type=float, default=0)
    m = sub.add_parser("mocks", help="internal: mock proxy and origins")
    for opt in ("--proxy-port", "--https-port", "--http-port"):
        m.add_argument(opt, type=int, required=True)
    m.add_argument("--cert", required=True)
    m.add_argument("--key", required=True)
    parser.add_argument("--profiles", default="lan,wan,slow",
                        help=f"comma-separated network profiles: {', '.join(PROFILES)}")
    parser.add_argument("--modes", default="direct,duplex,stream",
                        help="comma-separated modes: direct, duplex, stream, simple")
    parser.add_argument("--server-arg", action="append", default=[],
                        help="extra server argument, e.g. --server-arg=--soht2.server.x=y")
    parser.add_argument("--client-arg", action="append", default=[],
                        help="extra client argument, e.g. --client-arg=--soht2.client.x=y")
    parser.add_argument("--quick", action="store_true", help="small workloads (smoke test)")
    parser.add_argument("--out-dir", default=str(ROOT / "build" / "tunnel-bench"))
    args = parser.parse_args()
    if args.command == "relay":
        try:
            asyncio.run(relay_main(args.listen, args.target, args.rtt, args.rate))
        except KeyboardInterrupt:
            pass
    elif args.command == "mocks":
        mocks_main(args)
    else:
        main_run(args)


if __name__ == "__main__":
    main()
