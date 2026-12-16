# Design

## Context

See proposal.md - Why. Relevant observed behavior:

- `ConnectionService.exchange` performs local read, synchronous HTTP POST, local write, then idle
  sleep. Its local-read timeout is normally 100 ms; poll backoff reaches 1 second. A response
  containing remote bytes does not bypass the next normal local-read wait.
- The client catches socket failures by message, swallowing errors other than "Connection reset"
  and "Idle timeout". Its simple cleanup waits for DELETE before `serve` closes the local socket.
  The existing duplex `closeSession` already removes once, closes locally first, and skips DELETE
  after HTTP 410.
- `Soht2Service.exchange` holds both per-connection locks, writes the payload, reads the target,
  and copies its read buffer. EOF and socket failures return empty success. Polling refreshes
  `lastActivity` even for a dead target. Default client idle disconnection is disabled.
- Target buffers and locks are per connection; the synchronous client loop preserves ordering.
  No evidence supports introducing cross-session ordering or a global lock.
- Existing tests cover independent client sessions and copied server response buffers. The server
  reset test explicitly expects empty success, so it must change rather than be retained.
  Existing `EchoServer` accepts only one connection and cannot prove 16-session behavior.
- The main `tunnel-transport` specification promises unchanged simple behavior, and the archived
  duplex design deliberately excluded simple EOF changes. The delta explicitly revises this
  contract while retaining successful wire compatibility.

## Goals / Non-Goals

**Goals:** Implement the delta with the existing blocking socket architecture, bounded per-session
storage, and no extra production threads, queues, dependencies, or protocol negotiation.

**Non-Goals:** See proposal.md for scope. In particular, a TCP FIN remains a full tunnel close,
not an independently propagated half-close. Correct delivery before graceful EOF is required;
lossless recovery after reset, partial write, or a lost HTTP response is not promised.

## Decisions

### 1. Distinguish timeout, EOF, and failure at the server

Keep the simple endpoint's `byte[]` success response and per-session lock order. Recheck the
connection's open state after acquiring the locks to handle closure while waiting for a lock.
Use this outcome table:

| Target outcome | Simple response | Session |
|---|---|---|
| Positive read, including coalesced available bytes | 200 with copied bytes | Open |
| Ordinary target-read timeout | 200 with empty bytes | Open |
| EOF on the first read of an exchange | 410 via `ExceptionHelper.gone` | Closed |
| Target read/write/flush IOException other than the read timeout | 410 via `ExceptionHelper.gone` | Closed |
| Payload rejection, including decompressed size limit | Existing error, e.g. 413 | Existing behavior |

Scope timeout recovery to the target read, not the entire exchange. A write failure cannot safely
be acknowledged because some bytes might already have reached the target. Catch target I/O
separately from decompression and other request validation; do not turn validation failures into
connection closures.

On a positive read, retain `readAvailable` and return a copy. If EOF follows those bytes, return
the data first and observe EOF on the following exchange. Do not close before returning a final
data payload, probe past the buffer to determine EOF, or discard a partial final chunk.

Use the existing close + gone pattern; close is idempotent and releases target resources and
enqueues history. Keep expected EOF/reset logging low-noise and report unexpected failures with
connection ID and cause. Do not change duplex failure handling or logging.

No new EOS header is required for simple: current clients already terminate on a non-success
exchange, and new clients can recognize HTTP 410. The request that discovers EOF has already
passed ownership authorization before it closes the server connection. Later requests for the
removed ID may be denied by the existing ownership check; do not weaken authorization or promise
410 for every request to a missing ID.

Alternatives: returning 200 with an EOS header requires new-client parsing and leaves old clients
hanging; adding an opt-in transport version preserves a known defect unnecessarily. A server pump
would add queues and lifecycle complexity without being necessary for correct EOF.

### 2. Reuse close-once client cleanup

Route simple EOF, local read/write/flush failures, idle expiration, and failed HTTP exchanges
through the existing `closeSession` behavior. Replace message-based recovery with typed handling:
only the bounded local input read's `SocketTimeoutException` means "no upload bytes yet".
Other errors terminate. Do not recover a local output failure as idle or swallow it.

Order cleanup as removal, local socket close, then optional DELETE. Skip DELETE on HTTP 410;
other failures attempt cleanup once. Log the terminal reason without inventing success.
Keep the nullable socket support used by stream-based tests, but real sessions always close their
socket. Exercise shared cleanup against existing duplex tests.

Service shutdown must also close local sockets before waiting on remote cleanup and must not race
a simple loop into a second DELETE. Reuse the same per-session removal gate for shutdown rather
than clearing the map behind a loop that could still be blocked in a local read. Listener binding
and executor ownership remain unchanged.

Alternatives: retaining simple's separate cleanup leaves DELETE latency on the application's close
path; a new generic lifecycle framework is unnecessary.

### 3. Replace sleep with adaptive local socket reads

Keep one simple loop and at most one HTTP exchange in flight per session. Select the next local
read budget from the previous completed exchange:

| Previous exchange | Next local read budget |
|---|---|
| No previous exchange, or upload activity with an empty response | Configured socket-read-timeout |
| Nonempty response | 1 ms active-drain budget |
| Both request and response empty | Configured socket-read-timeout + next configured poll delay |

The 1 ms read is a bounded EOF-aware probe, not a periodic background timer. If bytes are already
available, it returns immediately and coalesces them as today. If no local bytes arrive, it times
out and issues the next download poll promptly. Following an empty exchange, resume normal idle
backoff instead of continuing 1 ms polling.

For idle periods, perform the combined wait as a socket read instead of `Thread.sleep`. This
preserves approximately the former idle polling interval (sleep plus local read) but wakes on
local input, EOF, or socket closure. There is no additional sleep afterward. Reset the consecutive
empty count whenever either direction transfers bytes.

Use monotonic time for idle TTL. Cap a wait by the remaining enabled idle duration; convert
durations safely to a positive finite socket timeout, never zero (Java interprets zero as
infinite). After each exchange, update the traffic timestamp only for real bytes and check idle
expiration. Empty responses do not refresh it. In-flight HTTP latency can still delay detection;
the timing acceptance scenarios use immediately completing HTTP responses.

Avoid redundant `setSoTimeout` calls when the computed value has not changed. Keep each request
payload at most `read-buffer-size` and retain a single reusable upload buffer; no read-ahead
queue or unbounded accumulation. Continue using the existing poll strategy calculation; do not
change constant/linear/exponential algorithms.

Alternatives:
- `available()`-only polling cannot distinguish an idle stream from EOF.
- Removing every wait would flood the HTTP pool and server while idle.
- A separate local reader and bounded queue can wake a dispatcher but adds another task, buffering,
  and cleanup synchronization; the existing socket read already supplies the necessary wakeup.
- Parallel same-session POSTs require sequencing and replay, not just locks, and are out of scope.

### 4. Preserve server short reads and fail-fast HTTP behavior

Do not increase the server simple read timeout or introduce held downloads into simple. The
server still waits up to its configured short target-read timeout when no response data exists.
Thus uploads still wait for the same exchange's response, and remote data arriving during idle
client backoff still waits for a poll. Duplex remains the preferred transport when supported.

Do not add application-level retries. Lost responses and partially applied uploads are ambiguous
without a negotiated exchange sequence and replay cache. HTTP transport configuration is unchanged;
do not claim protection from infrastructure-level request replay.

### 5. Prove lifecycle correctness separately from throughput

Use existing JUnit, Mockito, Awaitility, MockMvc, and JDK loopback socket/HTTP facilities. No Squid
installation, public endpoints, corporate proxy, or benchmark dependency is required.

- Server service tests: final bytes across more than three buffers followed by FIN, empty FIN,
  reset, deterministic injected target write failure, healthy read timeout, lock/close races,
  and preserved payload-limit behavior. Replace the old reset-as-success assertion.
- Controller tests: authenticated simple exchange reports the service's 410; normal byte/empty
  success, ownership checks, and non-browser request identification remain unchanged.
- Client tests: local input/output failures with different messages, EOF while draining, HTTP 410,
  a held DELETE proving local close precedes remote cleanup, one close under shutdown races,
  and continued acceptance of new sessions.
- Add a focused loopback HTTP fixture using the real `Soht2Client` and `ConnectionService` for
  active draining, idle wakeup, serial per-ID POSTs, and real HTTP 410 decoding. Existing client
  service tests mock `Soht2Client`, so those alone cannot establish the HTTP path.
- Exercise 16 independent sessions with distinct deterministic payloads of at least 2 MB per
  direction, small buffers, irregular chunk boundaries, and a deliberately delayed peer. Apply
  this to the client HTTP fixture and server target-socket tests. Use an ephemeral multi-accept
  target fixture rather than changing unrelated single-connection EchoServer users.
- Include a close-delimited HTTP response fixture, a CONNECT-like exchange of opaque bytes, and
  both identity and gzip transfer cases. These test transport behavior without claiming to
  implement a full HTTP proxy.
- Measure the delta's exact thresholds: 20 immediate 8 KB responses in under 1 second after the
  first response; local input starts an exchange within 200 ms during a 1 second backoff; no more
  than four extra polls in three idle seconds with a constant 1 second delay; 200 ms idle TTL
  closes within another 200 ms on immediate responses.

Coordinate states with latches/request observations rather than guessing sleeps. Collect timestamps,
request counts, full byte comparisons, and session IDs for failures. Release all fixtures in
finally/try-with-resources, and use bounded joins so failed assertions cannot leave tests hanging.
The suites provide component and wire-boundary coverage, not a reproduction of the user's deployed
Squid environment. Run existing duplex coverage unchanged to guard shared cleanup.

## Risks / Trade-offs

- [Terminal semantics intentionally change] -> Revise the main contract through this delta and
  document 410 behavior. Old clients can handle the existing error status; they do not gain new
  prompt-cleanup guarantees.
- [Old server still hides EOF] -> Deploy server first; document that a client-only upgrade cannot
  resolve this defect.
- [Active-drain probing has scheduling overhead] -> Use the short read only following nonempty
  responses, return to configured idle waits immediately, and assert idle request counts.
- [High-latency links or saturated pools dominate] -> Do not promise end-to-end Internet latency;
  thresholds explicitly use loopback and free pool capacity.
- [Half-close protocols or reset-tail delivery] -> Preserve existing full-close semantics and
  guarantee complete final delivery only for graceful EOF, not an aborted TCP stream.
- [Operating-system timing makes tests noisy] -> Use controlled fixtures and wide separation from
  the old behavior's roughly 2 seconds for 20 chunks; assert ordering/counts as well as timing.
- [Shared cleanup affects duplex] -> Keep transport decisions and duplex lanes unchanged and run
  their existing tests after cleanup reuse.

## Migration Plan

1. Deploy the server correction first. Legacy simple clients retain successful transfers but stop
   receiving empty successes for dead targets; duplex behavior stays unchanged.
2. Deploy the client correction for prompt local cleanup and adaptive polling. No new settings or
   required headers are introduced.
3. Document the adaptive meaning of simple `socket-read-timeout`/poll settings in README and the
   client tips, including remaining server-read waits and the absence of retry/half-close support.
4. Roll back client and server independently if necessary; server rollback restores the known EOF
   limitation. Selecting duplex remains the operational alternative where proxies support it.
