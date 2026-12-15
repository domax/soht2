# Measurement Results — tunnel-perf-quick-wins

Environment (all runs on the same local machine):
- Server: `soht2-server-1.4.2.jar`, `-Xmx768m`, port 18080, H2 at `/tmp/soht2-perf/`,
  Tomcat access log enabled, `net.soht2.server=debug` (production-like logging).
- Target: local threaded TCP echo server on 127.0.0.1:19001 (`request_queue_size = 128`).
- Driver: `load.py` — N concurrent tunnel sessions doing open/upload/download/delete rounds,
  32 KiB chunks, 30 s duration. Results also in `/tmp/soht2-perf/result-5.2-*.txt`.

## 5.2 History on vs off (32 sessions, 30 s, 32 KiB chunks)

| metric            | enable-history=true | enable-history=false |
|-------------------|--------------------:|---------------------:|
| rounds            | 159,347             | 159,599              |
| errors            | 0                   | 0                    |
| throughput (up=down) | 173.94 MB/s     | 174.21 MB/s          |
| round rate        | 5,308/s             | 5,317/s              |
| latency p50 / p95 / p99 | 5.7 / 9.8 / 12.2 ms | 5.7 / 9.8 / 12.3 ms |
| latency max       | 41.3 ms             | 69.8 ms              |

**Conclusion:** the difference is within run-to-run noise (<0.2% throughput, identical
percentile latencies). The async `soht2-history-writer` keeps all JDBC/Hibernate work off
the request path — history persistence has no measurable cost at this load.

### Side observation (pre-existing bug, out of scope for this change)
With the echo server's default accept backlog (5), concurrent `POST /api/connection`
opens beyond ~8 caused the target to RST; the server then returned **HTTP 200 with an
empty body** (no `X-SOHT2-Transport` header) instead of an error, because
`ServerConnection`'s constructor throws a checked `SocketException` through a vavr `Try`
and the CGLIB `@PreAuthorize` proxy rewraps it as `UndeclaredThrowableException`, which
no `HandlerExceptionResolver` maps to a response. With backlog 128 all 32/32 opens
succeed. Candidates for a separate change: proper error mapping for target-connect
failures, and/or client-side retry/backoff on open.

## 5.3 Larger read-buffer-size for bulk transfers (8 sessions, 30 s, 3 MiB chunks)

| metric            | default (1MB buf / 4MB max) | 3.5MB buf / 8MB max |
|-------------------|----------------------------:|--------------------:|
| rounds            | 11,528 / 11,490             | 11,125 / 11,152     |
| errors            | 0                           | 0                   |
| throughput (up=down) | 1208.21 / 1203.83 MB/s  | 1165.71 / 1168.94 MB/s |
| round rate        | 384.1 / 382.7 per s         | 370.6 / 371.6 per s |
| latency p50 / p95 / p99 | 20.1 / 25.2 / 32.5 ms | 20.8 / 27.5 / 36.7 ms |

(two runs per configuration; results in `/tmp/soht2-perf/result-5.3-*.txt`)

**Conclusion:** the larger buffer does **not** improve bulk throughput at this load — it is
consistently ~3% slower, likely because each `ServerConnection` allocates its read buffer
up front (3.5MB x connections of extra heap/GC pressure) while the download path already
returns after the first non-empty socket read, so fewer/larger reads buy little. The
default 1MB / 4MB settings are adequate; no configuration change recommended.
Note: at ~1.2 GB/s on loopback the local echo target and Python driver are likely the
bottleneck, so this mainly shows "no regression from the default" rather than a ceiling.

## 5.4 JFR profile under concurrent sessions (32 sessions, 30 s load)

Recorded with `-XX:StartFlightRecording=settings=profile,dumponexit=true` during a 32-session
load (174.61 MB/s, 0 errors); 643 `jdk.ExecutionSample` events analyzed.

**Findings:**
- `soht2-history-writer` thread confirmed started (jdk.ThreadStart), alongside dedicated
  `HikariPool-1:*`, `H2-save`, `H2-serialization`, `MVStore background writer` threads.
- **No DB frames on any request thread**: all `net.soht2.server` frames on `tomcat-handler-*`
  threads are in-memory service code (`Soht2Service`, `ConnectionController`,
  `CachingAuthenticationProvider`, `RequestSizeLimitFilter`). Zero H2 / Hikari / Hibernate /
  JDBC frames were sampled on request or close threads.
- **No DNS frames on the tunnel path**: the only `InetAddress` sample comes from Tomcat's
  `RemoteIpValve` CIDR check (unrelated to soht2; target was an IP literal anyway).
- Authentication is served from the Caffeine cache (`CachingAuthenticationProvider`,
  `CaffeineCache.lookup` frames) — no per-request DB user lookups sampled.

**Conclusion:** the close/open request paths contain no blocking DB or DNS work; history
persistence is fully offloaded to the dedicated writer thread. No blocking hot spots remain
in the close path.