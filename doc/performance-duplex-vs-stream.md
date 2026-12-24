Tunnel Performance: `duplex` vs `stream`
=========================================

This document compares the two recommended SOHT2 tunnel transports, `duplex` (default) and
`stream` (opt-in WebSocket), on the two most common uses of the tunnel:

1. **Remote HTTP proxy** (squid) to get around corporate proxy restrictions: plain HTTP requests
   and HTTPS via `CONNECT`.
2. **Remote SSH server**: remote commands and scripts, interactive terminal sessions, `scp`, and
   `ssh -D` as a SOCKS5 proxy.

All numbers come from the real server and client JARs running against mocked remote resources on
one machine. The harness is [`doc/bench/tunnel-bench.py`](bench/tunnel-bench.py), and anyone can
rerun it (see [Reproducing](#reproducing)).

TL;DR
-----

* **Prefer `stream` when the tunnel crosses a real WAN.** In all 26 WAN measurements with default
  settings, stream is ahead of duplex or within noise (at most 4 % behind). The gains are largest
  where they are most noticeable:
  * SSH logins and SOCKS channel opens are **11–37 % faster**.
  * Uploads (`scp`, HTTPS POST) run **26–81 % faster** and nearly reach plain-TCP speed.
  * The client and server use 2–10 times less CPU for interactive traffic.
* **For one request and one response, the two transports are equal.** A keystroke echo or a
  keep-alive HTTP GET costs one network round trip with either transport, about the same as plain
  TCP.
* **With default settings, both transports limit a single download to about 1 MB per round trip**
  (about 12 MB/s at 30 ms RTT, roughly half of the link). Raising
  `soht2.client.stream.receive-window` to 4 MB lets stream reach line rate for SSH and SOCKS
  downloads. Duplex gains much less from larger buffers.
* **Duplex wins only on uploads over a very fast link.** On loopback, stream uploads reach
  130–155 MB/s and duplex uploads reach 160–470 MB/s. Both far exceed what a corporate WAN carries.
* **Opening a new tunnel session costs extra round trips with either transport**, compared with
  plain TCP. On a 100 ms link, an SSH login takes 0.94 s directly, 1.15 s with stream, and 1.36 s
  with duplex. For scripts that run many `ssh` commands, reuse connections (`ControlMaster`)
  regardless of the transport.

Test Setup
----------

```text
  client side                 emulated WAN                    server side
  -----------                 ------------                    -----------
  load generator              relay (Python):                 soht2-server (JAR)
  (Python, ssh, scp, ssh -D)  RTT + rate limit,                 |-> mock squid --CONNECT--> TLS origin
        |                     max 50 ms queue,                  |-> sshd (OpenSSH) --ssh -D--> HTTP origin
        v                     shared by all connections
  soht2-client (JAR) -------> relay ----------------------->  soht2-server

  direct mode (baseline): load generator -> relay -> mock squid / sshd (no tunnel)
```

* **Modes compared:**
  * `direct` sends plain TCP through the same emulated WAN with no tunnel; it is the baseline.
  * `duplex` and `stream` run the client with `soht2.client.transport` set accordingly.

  Every mode runs a warm-up pass first so that the JIT has compiled the code paths. For each stream
  run, the client log is checked to confirm that every session was upgraded to a WebSocket and
  never fell back to another transport.
* **Remote resources:**
  * The mock squid is a forward proxy. It answers absolute-URI requests itself, like cache hits,
    and tunnels `CONNECT` to a TLS 1.3 origin.
  * A real unprivileged OpenSSH `sshd` handles SSH sessions, and a plain HTTP origin sits behind
    `ssh -D`.
  * All payloads are random (incompressible), like TLS and SSH traffic. Compression is `none`.
* **Network profiles:** the client–server link runs through a relay that adds latency, limits the
  rate per direction, and lets at most 50 ms of data queue before TCP back-pressure applies, like
  a router.

  | Profile | RTT | Rate | Represents |
  |---|---|---|---|
  | LAN | 0 (loopback, no relay) | unlimited | Raw CPU/protocol cost of the tunnel |
  | WAN | 30 ms | 200 Mbit/s | Typical corporate WAN/VPN to a cloud region |
  | Slow WAN | 100 ms | 20 Mbit/s | Distant region, constrained office uplink |

* **Default configuration:** the server and client use their default settings unless a section
  says otherwise. In particular, `read-buffer-size` is 1 MB on both sides,
  `stream.receive-window` is 1 MB, and history is enabled.
* **Environment:** SOHT2 1.5.1 (commit `2a397d4`), macOS 26 (Darwin 25.6.0) on an Apple M2 Pro
  (12 cores), Java 25.0.5, OpenSSH 10.5p1, Python 3.13.13.

### Scenarios

| Group | Scenario | What it measures |
|---|---|---|
| Proxy | HTTP GET 1 KB, keep-alive | Request latency on an already open proxy connection (browsing via squid) |
| Proxy | HTTPS new connection | New local connection → tunnel open → `CONNECT` → TLS handshake → GET 1 KB |
| Proxy | HTTPS download / upload | Bulk transfer through `CONNECT` (downloading or uploading a file via the proxy) |
| Proxy | Page load | Fetching many 128–256 KB HTTPS resources over 8 parallel new connections, measured as total time |
| SSH | ssh connect + run command | Time of `ssh host true`: TCP + SSH handshake + auth + exec (scripted remote commands) |
| SSH | Interactive keystroke echo | Round trip of one keystroke in an open session (`ssh -T host cat`) |
| SSH | Echo while another session runs scp | Keystroke echo in one session while `scp` downloads in another session through the same tunnel |
| SSH | scp upload / download | Bulk `scp` over an existing SSH connection (`ControlMaster`), so handshakes are excluded |
| SOCKS5 | New SOCKS connection + GET 1 KB | New SSH channel through `ssh -D` + small HTTP request |
| SOCKS5 | SOCKS download, 1 / N streams | Bulk download through `ssh -D` (one stream, then 4–8 parallel streams) |

Latency cells show `p50 / p95`, and throughput is the median of the repetitions, where
1 MB = 10⁶ bytes. The *stream vs duplex* column gives the relative advantage of stream on p50 or
the median: **positive means stream is better**. CPU is the total CPU time that the client and
server JVMs spent during the scenario.

Results (Default Configuration)
-------------------------------

### LAN (loopback, no shaping)

Bulk size 100 MB × 3 reps; page load 32 × 256 KB over 8 connections; SOCKS parallel 8 streams.

| Group | Scenario | direct | duplex | stream | stream vs duplex | CPU duplex / stream |
|---|---|---|---|---|---|---|
| Proxy | HTTP GET 1 KB, keep-alive connection | 0.2 / 0.4 ms | 1.3 / 1.8 ms | 0.4 / 0.7 ms | +69 % | 0.9 / 0.2 s |
| Proxy | HTTPS new connection: CONNECT + TLS + GET 1 KB | 1.9 / 2.4 ms | 8.2 / 10.7 ms | 6.4 / 7.1 ms | +22 % | 1.4 / 0.8 s |
| Proxy | HTTPS download (bulk) | 376.8 MB/s | 311.3 MB/s | 451.2 MB/s | +45 % | 2.1 / 1.1 s |
| Proxy | HTTPS upload (bulk) | 356.6 MB/s | 472.7 MB/s | 153.7 MB/s | -67 % | 1.4 / 2.6 s |
| Proxy | Page load: parallel HTTPS connections | 0.04 s | 0.09 s | 0.09 s | -8 % | 0.6 / 0.5 s |
| SSH | ssh connect + run command | 132.0 / 135.0 ms | 132.0 / 133.4 ms | 131.4 / 134.7 ms | +0 % | 0.8 / 0.2 s |
| SSH | Interactive keystroke echo | 0.1 / 0.2 ms | 0.6 / 0.8 ms | 0.3 / 0.4 ms | +58 % | 0.6 / 0.2 s |
| SSH | Keystroke echo while another session runs scp | 0.1 / 0.2 ms | 1.0 / 2.1 ms | 1.4 / 8.0 ms | -33 % | 11.4 / 9.3 s |
| SSH | scp upload (bulk, existing connection) | 149.3 MB/s | 162.8 MB/s | 128.5 MB/s | -21 % | 4.7 / 3.3 s |
| SSH | scp download (bulk, existing connection) | 161.6 MB/s | 149.0 MB/s | 161.7 MB/s | +9 % | 4.3 / 4.0 s |
| SOCKS5 | New SOCKS connection + HTTP GET 1 KB | 0.7 / 1.2 ms | 1.5 / 2.2 ms | 1.0 / 2.0 ms | +35 % | 0.2 / 0.1 s |
| SOCKS5 | SOCKS download, 1 stream (bulk) | 306.4 MB/s | 288.2 MB/s | 298.3 MB/s | +3 % | 1.4 / 1.9 s |
| SOCKS5 | SOCKS download, parallel streams (bulk) | 312.6 MB/s | 269.7 MB/s | 287.0 MB/s | +6 % | 1.3 / 0.8 s |

### WAN (30 ms RTT, 200 Mbit/s)

Bulk size 40 MB × 3 reps; page load 32 × 256 KB over 8 connections; SOCKS parallel 8 streams.

| Group | Scenario | direct | duplex | stream | stream vs duplex | CPU duplex / stream |
|---|---|---|---|---|---|---|
| Proxy | HTTP GET 1 KB, keep-alive connection | 33.8 / 35.2 ms | 35.3 / 38.0 ms | 36.4 / 37.6 ms | -3 % | 1.0 / 0.3 s |
| Proxy | HTTPS new connection: CONNECT + TLS + GET 1 KB | 107.7 / 110.4 ms | 209.6 / 226.6 ms | 195.2 / 199.9 ms | +7 % | 1.7 / 1.3 s |
| Proxy | HTTPS download (bulk) | 23.4 MB/s | 12.3 MB/s | 12.6 MB/s | +2 % | 1.9 / 1.9 s |
| Proxy | HTTPS upload (bulk) | 23.4 MB/s | 12.4 MB/s | 22.3 MB/s | +81 % | 1.5 / 2.0 s |
| Proxy | Page load: parallel HTTPS connections | 0.66 s | 1.00 s | 0.96 s | +4 % | 0.5 / 0.6 s |
| SSH | ssh connect + run command | 406.6 / 413.6 ms | 509.4 / 513.7 ms | 454.4 / 483.5 ms | +11 % | 0.5 / 0.2 s |
| SSH | Interactive keystroke echo | 33.5 / 34.7 ms | 34.9 / 35.9 ms | 33.7 / 35.2 ms | +3 % | 0.6 / 0.2 s |
| SSH | Keystroke echo while another session runs scp | 79.1 / 81.5 ms | 48.4 / 54.3 ms | 50.1 / 55.5 ms | -4 % | 0.6 / 1.0 s |
| SSH | scp upload (bulk, existing connection) | 19.6 MB/s | 11.3 MB/s | 19.9 MB/s | +77 % | 1.3 / 2.1 s |
| SSH | scp download (bulk, existing connection) | 19.2 MB/s | 10.5 MB/s | 12.1 MB/s | +15 % | 1.4 / 1.2 s |
| SOCKS5 | New SOCKS connection + HTTP GET 1 KB | 69.6 / 70.9 ms | 109.6 / 145.6 ms | 69.4 / 72.1 ms | +37 % | 1.0 / 0.1 s |
| SOCKS5 | SOCKS download, 1 stream (bulk) | 24.0 MB/s | 12.7 MB/s | 13.5 MB/s | +6 % | 1.3 / 0.8 s |
| SOCKS5 | SOCKS download, parallel streams (bulk) | 23.8 MB/s | 13.0 MB/s | 13.4 MB/s | +3 % | 1.1 / 0.8 s |

### Slow WAN (100 ms RTT, 20 Mbit/s)

Bulk size 8 MB × 2 reps; page load 16 × 128 KB over 8 connections; SOCKS parallel 4 streams.

| Group | Scenario | direct | duplex | stream | stream vs duplex | CPU duplex / stream |
|---|---|---|---|---|---|---|
| Proxy | HTTP GET 1 KB, keep-alive connection | 104.3 / 105.3 ms | 109.0 / 113.0 ms | 105.2 / 106.4 ms | +4 % | 0.6 / 0.1 s |
| Proxy | HTTPS new connection: CONNECT + TLS + GET 1 KB | 318.3 / 320.1 ms | 550.7 / 661.1 ms | 534.3 / 540.0 ms | +3 % | 1.0 / 0.5 s |
| Proxy | HTTPS download (bulk) | 2.3 MB/s | 1.7 MB/s | 1.8 MB/s | +5 % | 0.5 / 0.4 s |
| Proxy | HTTPS upload (bulk) | 2.3 MB/s | 1.7 MB/s | 2.1 MB/s | +26 % | 0.4 / 0.6 s |
| Proxy | Page load: parallel HTTPS connections | 1.29 s | 1.81 s | 1.77 s | +2 % | 0.6 / 0.4 s |
| SSH | ssh connect + run command | 938.6 / 945.2 ms | 1363.1 / 1369.0 ms | 1145.6 / 1152.9 ms | +16 % | 0.6 / 0.2 s |
| SSH | Interactive keystroke echo | 103.2 / 103.9 ms | 105.6 / 108.2 ms | 105.0 / 105.7 ms | +1 % | 0.4 / 0.2 s |
| SSH | Keystroke echo while another session runs scp | 158.6 / 164.1 ms | 160.8 / 172.8 ms | 105.1 / 168.2 ms | +35 % | 0.6 / 0.6 s |
| SSH | scp upload (bulk, existing connection) | 1.8 MB/s | 1.4 MB/s | 1.8 MB/s | +33 % | 0.7 / 0.7 s |
| SSH | scp download (bulk, existing connection) | 1.8 MB/s | 1.3 MB/s | 1.6 MB/s | +25 % | 0.5 / 0.4 s |
| SOCKS5 | New SOCKS connection + HTTP GET 1 KB | 208.6 / 210.6 ms | 315.8 / 322.4 ms | 210.2 / 212.8 ms | +33 % | 0.3 / 0.1 s |
| SOCKS5 | SOCKS download, 1 stream (bulk) | 2.3 MB/s | 1.8 MB/s | 1.9 MB/s | +7 % | 0.3 / 0.3 s |
| SOCKS5 | SOCKS download, parallel streams (bulk) | 2.3 MB/s | 1.8 MB/s | 1.9 MB/s | +6 % | 0.3 / 0.3 s |

Every stream session in every profile was upgraded to a WebSocket (117, 95, and 59 sessions in
the three profiles), and no session fell back to another transport. An earlier full run gave the
same picture; individual cells differed by only a few percent.

Results (Tuned Buffers)
-----------------------

To check whether the bulk download limit above comes from the transports or from their buffers, the
WAN profiles were run again with larger buffers:

* server: `soht2.server.read-buffer-size=4MB`;
* client: `soht2.client.stream.receive-window=4MB` and `soht2.client.read-buffer-size=3MB`.

The rows below show only the bulk transfers that the buffers affect and the echo measurement that
they influence indirectly. The latency rows were the same as with default settings.

| Profile | Scenario | direct (default run) | duplex | stream | stream vs duplex |
|---|---|---|---|---|---|
| WAN | HTTPS download (bulk) | 23.4 MB/s | 17.5 MB/s | 18.3 MB/s | +5 % |
| WAN | HTTPS upload (bulk) | 23.4 MB/s | 16.9 MB/s | 22.4 MB/s | +32 % |
| WAN | scp upload (bulk, existing connection) | 19.6 MB/s | 11.1 MB/s | 19.9 MB/s | +79 % |
| WAN | scp download (bulk, existing connection) | 19.2 MB/s | 10.6 MB/s | 18.9 MB/s | +78 % |
| WAN | SOCKS download, 1 stream (bulk) | 24.0 MB/s | 12.5 MB/s | 23.9 MB/s | +91 % |
| WAN | SOCKS download, parallel streams (bulk) | 23.8 MB/s | 18.6 MB/s | 19.6 MB/s | +5 % |
| WAN | Keystroke echo while another session runs scp | 79.1 / 81.5 ms | 48.2 / 60.9 ms | 79.3 / 81.8 ms | -65 % |
| Slow WAN | scp download (bulk, existing connection) | 1.8 MB/s | 1.2 MB/s | 1.8 MB/s | +41 % |
| Slow WAN | SOCKS download, 1 stream (bulk) | 2.3 MB/s | 1.8 MB/s | 2.3 MB/s | +28 % |

Analysis
--------

### Request/response latency: a tie

When exactly one message travels each way, both transports add almost nothing to plain TCP: a
keystroke echo or a keep-alive HTTP GET over WAN costs one RTT plus about 1–5 ms. On loopback,
stream is about 1 ms faster per exchange because it sends a WebSocket frame instead of an HTTP
request, but nobody can perceive that difference.

### Chatty exchanges: stream saves round trips

In a duplex session, the client keeps **one** download request waiting on the server at a time. If
the remote host sends a second burst of data before the next download request has reached the
server, that burst waits for up to one RTT. This explains the extra RTT that duplex shows whenever
the server sends several messages in quick succession:

* **SOCKS over `ssh -D`:** the "channel open confirmation" is followed shortly by the HTTP
  response. Duplex takes about 1 RTT more than plain TCP, while stream matches plain TCP.
* **SSH login:** the key exchange, authentication, and session setup alternate many messages.
  Compared with plain TCP, duplex adds about 3.4 RTT at 30 ms and 4.2 RTT at 100 ms; stream adds
  about 1.6 and 2.1 RTT.
* **HTTPS through squid (`CONNECT` + TLS):** a new local connection also opens a new tunnel
  session, so both transports add 2–3.5 RTT. Stream is slightly faster and has a much tighter p95.

Stream keeps one WebSocket open for both directions, so the server writes data to the client as
soon as the data arrives. Opening a stream session costs two round trips (the open POST and then the
WebSocket upgrade); after that, stream behaves like plain TCP.

### Bulk throughput: buffer-limited by default, stream scales when tuned

* **Uploads:** duplex sends upload chunks one at a time and waits for each POST to complete (stop
  and wait), so it reaches about `read-buffer-size / (RTT + transfer time)`, which is roughly half
  of the link at 30 ms RTT. Stream sends frames continuously and reaches 91–100 % of plain TCP on
  both WAN profiles, even with the default settings.
* **Downloads:** with the defaults, both transports reach about 1 MB per round trip. For duplex,
  this is the server `read-buffer-size` per download response. For stream, it is the 1 MB
  `receive-window`. With a 4 MB window, stream reaches line rate on single SSH and SOCKS streams:
  18.9–23.9 MB/s against 19–24 MB/s for plain TCP. Duplex improves for HTTPS downloads (from 12.3
  to 17.5 MB/s) and parallel SOCKS downloads (from 13.0 to 18.6 MB/s), but single SSH and SOCKS
  downloads stay at 10.5–12.5 MB/s. Every download response still costs one round trip.
* **Parallel streams:** when many sessions share the link, both transports gain throughput, and the
  gap between them shrinks to 3–6 %.

### Interactive response while a bulk transfer runs

This scenario measures keystroke delay while a bulk transfer fills the same WAN link. The more a
transfer fills the link, the longer keystrokes wait in the emulated router queue (50 ms at most).
Plain TCP fills the link and shows about +45 ms at 30 ms RTT. With the default settings, both
transports fill only about half the link, so keystrokes see only +15 ms of extra delay. With tuned
buffers, stream fills the link like plain TCP, and its keystroke delay rises to the same level
(the -65 % in the tuned table). **The higher delay reflects the shared link, not stream overhead.**
On the slow link, stream delivered keystrokes faster (p50 105 ms vs 161 ms).

On loopback, a parallel 160 MB/s `scp` adds a few milliseconds of jitter to stream echoes
(p95 8 ms) and less to duplex echoes (p95 2 ms). Users cannot notice either delay.

### CPU and loopback limits

Stream uses 2–10 times less client and server CPU for latency-bound scenarios because it builds no
HTTP request per message, and it is about equal on downloads. However, stream **uploads** use more
CPU, and on loopback they reach only 130–155 MB/s, compared with 160–470 MB/s for duplex. That
level is 5–10 times more than a 200 Mbit/s link carries, so it does not matter for WAN tunnels. It
does show where stream could be optimized: the client WebSocket send path.

### Page loads

When a browser opens many new HTTPS connections through squid, each new tunnel session pays its
open cost (2–3.5 RTT on top of plain TCP for either transport). The two transports finish within
2–8 % of each other, and both take 1.4–1.5 times as long as plain TCP on WAN. For heavy browsing
through the tunnel, the cost of opening sessions matters more than the choice of transport.

Recommendations
---------------

| Use case | Recommendation |
|---|---|
| SSH interactive, scripts, `scp`, `ssh -D` | Use `stream`. It gives faster logins, faster SOCKS channel opens, and line-rate uploads. To get line-rate downloads, raise `soht2.client.stream.receive-window` (e.g. `4MB`, about 2× the link's bandwidth × RTT). Reuse connections (`ControlMaster`/`ControlPersist`) for scripts. |
| Remote squid (HTTP/HTTPS browsing) | Use `stream` when the corporate proxy allows WebSockets or `CONNECT`. Latency is about the same, uploads are about 2× faster on WAN, and stream uses less CPU. Use `duplex` when the corporate proxy blocks WebSockets; the client falls back to duplex automatically if the upgrade fails. |
| Proxies that kill long-held requests | Use `simple` (not benchmarked here). |
| Very fast links (LAN, >1 Gbit/s) with heavy uploads | Duplex uploads have more headroom, but either transport saturates typical WANs. |

The `receive-window` setting trades memory for throughput: each stream session can buffer up to
the window size on the client. Size it at about 2× the bandwidth–delay product of the link. For
example, a 200 Mbit/s link with 30 ms RTT has a bandwidth–delay product of about 0.75 MB, so a
window of 1.5–4 MB fits.

Limitations
-----------

* All processes ran on one machine, so the LAN results measure CPU and protocol overhead rather
  than a network. On the WAN profiles, the emulated latency dominates.
* The WAN emulation uses fixed latency, a rate limit, and a bounded queue, without packet loss or
  jitter. TCP still runs over loopback, so its congestion control does not react to the emulated
  link.
* The benchmark used no real corporate proxy or TLS between the client and the server. A real
  proxy adds the same overhead to every HTTP request, which penalizes duplex (more requests) more
  than stream (one long-lived connection).
* The mock squid serves plain-HTTP responses itself and does not fetch them from an origin; this
  isolates the tunnel cost.
* Sample sizes are moderate (2–3 bulk repetitions, 20–300 latency samples). Differences under
  about 5 % are within run-to-run noise.

Reproducing
-----------

Requires Java 21+, Python 3.9+, and the OpenSSH (`ssh`, `scp`, `sshd`, `ssh-keygen`) and `openssl`
command-line tools. It needs no root privileges and uses ports 18080–18204 on `127.0.0.1`.

```bash
./gradlew :soht2-server:bootJar :soht2-client:bootJar
python3 doc/bench/tunnel-bench.py                        # all profiles: direct, duplex, stream
python3 doc/bench/tunnel-bench.py --quick --profiles lan # ~1 minute smoke test
# tuned buffers, WAN profiles only:
python3 doc/bench/tunnel-bench.py --profiles wan,slow --modes duplex,stream \
  --server-arg=--soht2.server.read-buffer-size=4MB \
  --client-arg=--soht2.client.stream.receive-window=4MB \
  --client-arg=--soht2.client.read-buffer-size=3MB
```

A full run takes about 11 minutes. Each run writes `report.md` (the tables above), `results.json`
(raw samples), and per-process logs to `build/tunnel-bench/<timestamp>/`. Use `--modes simple` to
include the `simple` transport.
