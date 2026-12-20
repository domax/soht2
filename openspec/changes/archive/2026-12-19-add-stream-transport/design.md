# Design

## Context

See proposal.md for motivation and specs/ for the required behavior.

Current state relevant to the approach:

- **Open** (`POST /api/connection`) connects the target, checks `isTargetAllowed`, registers a
  `ServerConnection`, notifies `ConnectionChangeNotifier`, and answers with
  `X-SOHT2-Transport: duplex`. The client (`Soht2Client.open`) detects duplex with
  `equalsIgnoreCase("duplex")` on that header.
- **Duplex/simple** data paths live in `Soht2Service` (`upload`, `download`, `exchange`), guarded
  by `ServerConnection.writeLock`/`readLock`. `closeAbandonedConnections` skips connections with a
  held download (`downloadInFlight`).
- **WebSocket on the server** already exists for UI signals: `WebSocketConfig` registers
  `/ws/connections` with a ticket interceptor; `SecurityConfig` permits `/ws/**` and requires
  authentication for `/api/**`. The server uses Tomcat, Spring WebSocket, and virtual threads.
- **Client HTTP**: Apache HttpClient 5 (Spring Boot managed 5.6.x) customized in
  `HttpClientConfig` for proxy, Basic proxy auth, and trust-all TLS. Sessions run in
  `ConnectionService.serve`, which dispatches to `duplex(state)` or `exchange(state)`.
- **Constants** shared by both sides live in `Soht2Protocol` (`soht2-common`).

## Goals / Non-Goals

**Goals:**

- Reuse the existing open, authorization, history, and notification path unchanged; the stream
  transport only replaces how bytes move after open.
- Bounded memory per session on both sides, with backpressure end to end.
- Zero-cost fallback: a failed upgrade continues the same connection with duplex.
- Apache HttpClient stays the client's only stack for tunnel HTTP requests; the JDK
  `java.net.http` client is used only for stream WebSockets.

**Non-Goals:**

- Server-to-client frame compression (duplex downloads are not compressed today either, since
  `application/octet-stream` is not in `server.compression.mime-types`).
- Any change to simple or duplex wire behavior, other than rejecting them on a stream-bound
  connection.

## Decisions

### D1. Open over HTTP, then upgrade on `/api/connection/{id}/stream`

The client keeps calling `POST /api/connection`, then issues the WebSocket upgrade to
`{soht2.client.url}/{id}/stream`, with the scheme mapped `http`→`ws`, `https`→`wss`.

- The handler is registered in `WebSocketConfig` on the pattern `/api/connection/*/stream`, so
  the handshake `GET` falls under the existing `/api/**` authenticated rule (HTTP Basic,
  `CachingAuthenticationProvider`). CSRF does not apply to `GET`. The `/ws/**` ticket path stays
  UI-only.
- A new `StreamHandshakeInterceptor` extracts `{id}`, then rejects the upgrade without switching
  protocols: missing/closed connection → 410, not owner (`isConnectionOwner`) → 403, binding
  conflict → 409 (D6). It stores the `ServerConnection` in the handshake attributes.
- Allowed origins mirror `WebSocketConfig.allowedOrigins()`; the client sends no `Origin`, which
  Spring's origin check accepts.

*Alternatives:* a single "open-and-upgrade" handshake saves one round trip but duplicates target
connect/authorization logic in a handshake and loses free fallback (the target would have to be
reconnected for duplex). Reusing the UI ticket endpoint was rejected: the client can send Basic
credentials directly, and tickets add a round trip and another secret.

### D2. Wire format: binary messages with a 1-byte type prefix

All messages are binary; the first byte is the type, defined in `Soht2Protocol`:

| Type | Direction | Payload |
|---|---|---|
| `DATA` (0) | both | raw tunnel bytes |
| `DATA_COMPRESSED` (1) | client → server | bytes compressed with the session encoding |
| `WINDOW` (2) | client → server | 8-byte big-endian credit increment (≥ 0) |

- The session encoding is sent once on the upgrade request in `X-SOHT2-Stream-Encoding`
  (`gzip`/`deflate`, absent for `none`), derived from the connection entry's `compression.type`.
  The client compresses with `Compressor` when the payload ≥ `compression.min-request-size`;
  the server decompresses with the existing bounded `decompress(..., max-request-size)`.
- Unknown type, a `DATA_COMPRESSED` without an encoding, or a malformed `WINDOW` → close `1002`.

*Alternatives:* `permessage-deflate` would compress both directions
transparently but cannot honor `min-request-size`, is not bounded by `max-request-size`, and gives
the server no per-message decompression limit; it is not used (the JDK client never offers it). Text/JSON control
frames were rejected to keep a single binary handler and avoid parsing overhead.

### D3. Close codes

| Situation | Sender | Code / reason |
|---|---|---|
| Target EOF (after final `DATA`) | server | `1000` `eos` |
| Local EOF or client stop (after final `DATA`) | client | `1000` |
| Target I/O failure / internal error | server | `1011` |
| Message or decompressed content > `max-request-size` | server | `1009` |
| Protocol violation (D2, window overrun) | either | `1002` |
| Abandoned / server shutdown | server | `1001` |

The client maps `1000 eos` to a normal local close, and any other close or error to a failed
session (`closeSession`). Neither side resumes (spec: *Stream failures end the session without
resume*).

### D4. Server threads: blocking inbound write, one outbound pump per session

```
WS in  --> StreamWebSocketHandler.handleBinaryMessage
             -> decode/decompress -> target.write() (under writeLock, blocking)
             -> WINDOW: credits.add(n); signal pump
WS out <-- pump (virtual thread, started in afterConnectionEstablished)
             loop: wait credits > 0 -> read target (readLock, soTimeout loop,
                   readAvailable coalescing, up to min(credits, read-buffer-size))
                   -> sendMessage(DATA) -> credits -= n
             EOF -> close 1000 eos;  IOException -> close 1011
```

- A blocking target write in the handler stops Tomcat from reading the WebSocket, which pushes
  back through TCP to the client (inbound backpressure).
- The pump is the only sender of data messages, so no send lock is needed for data; closes from
  other threads go through `ServerConnection.close()`, which closes the target socket (releasing
  the pump's read) and then closes the WebSocket session tolerating `IllegalStateException`.
- `ServerConnection` gains: a reference to the attached `WebSocketSession`, the credit counter
  (`AtomicLong` + condition/park), and is closed from `afterConnectionClosed` /
  `handleTransportError`. History and notifications therefore stay on the existing close path.
- The handler supports partial messages and assembles each message itself, rejecting it with
  `1009` as soon as its size exceeds `max-request-size`, before any of its data reaches the target.
  Tomcat's binary message buffer stays at its small default: Tomcat allocates that buffer eagerly
  for every WebSocket session (container-wide, including UI sessions), so sizing it to
  `max-request-size + 1` would pin about 4 MB of heap per session. Assembly memory is only
  allocated while a message is actually arriving.

*Alternative:* `ConcurrentWebSocketSessionDecorator` for all sends — unnecessary with a single
data sender and adds another buffer to size.

### D5. Client: JDK `java.net.http` WebSocket, credit-based receive window

**Library.** A single JDK `HttpClient` (new `WebSocketClientConfig` in `config/`) is built for
stream WebSockets only, with a virtual-thread executor, `connectTimeout` = `handshake-timeout`, and
the same connectivity settings as `HttpClientConfig`:

- Proxy: `ProxySelector.of(host:port)`; with a proxy username, an `Authenticator` answering only
  `RequestorType.PROXY` with the configured credentials. The JDK disables Basic for `CONNECT`
  tunneling by default, so the config sets `jdk.http.auth.tunneling.disabledSchemes` to empty
  before building the client, only when proxy authentication is configured.
- TLS: with `disable-ssl-verification`, the shared trust-all `SSLContext` (extracted from
  `HttpClientConfig.trustAllSslContext()`) plus `jdk.internal.httpclient.disableHostnameVerification`
  set before building the client.
- Both properties are JVM-wide and read once by the JDK client; this is acceptable because nothing
  else in the client uses `java.net.http`. No new dependency; WebSocket over HTTP/2 and
  `permessage-deflate` are not offered by the JDK client.
- The bean is closed (`HttpClient.close()`/`shutdownNow()`) on context close.
- Spike result (JDK 21): with both properties set, `ws` and `wss` through a Basic-auth `CONNECT`
  proxy and trust-all `wss` with a mismatched host name all exchanged binary messages, while a
  verifying client still rejected the untrusted certificate. Without the properties, proxy
  authentication failed (`WebSocketHandshakeException`, Basic never sent) and the mismatched host
  name was rejected, so both are required. They are read when the JDK client initializes, so they
  are set before the first `java.net.http` client is built in the JVM.

**Receive path:**

```
onBinary(data, last) --copy/append--> message assembly (fragments until last)
        last: enqueue byte[] into per-session inbound queue; webSocket.request(1)
                                   |
             writer (virtual thread): take -> local.write()
                                   -> delivered += n
                                   -> if delivered >= window/2: send WINDOW(delivered); reset
```

- The JDK client may deliver one message in several fragments; the listener assembles them using
  the `last` flag and requests the next message (`request(1)`) only after enqueueing.
- Right after the upgrade, the client sends `WINDOW(receive-window)`. The server never sends more
  than granted, so the queue is bounded by `receive-window`; queued plus assembling bytes
  exceeding the window are a protocol violation (`1002`).
- Credits are kept even though the JDK client has demand-based backpressure: with TCP
  backpressure alone, a stalled local reader would block the server pump inside Tomcat's blocking
  send, which fails after Tomcat's blocking-send timeout (default 20 s) and would kill the session.
- One slow local reader only stops its own credits; other sessions are unaffected (spec: *Other
  sessions unaffected*).

**Send path:** the JDK client allows only one outstanding binary send per WebSocket, so each
session has a send lock: a sender takes the lock, calls `sendBinary(..., true)`, and waits for the
returned future before releasing it. This serializes `DATA` (session thread) and `WINDOW` (writer
thread) messages and gives outbound backpressure: the session thread (the existing upload-loop
pattern, waking every `duplexWakeMillis()`) reads the local socket only after the previous send
completed.

**Keepalive and liveness:** on each wake, if nothing was sent for `ping-interval`, the client
calls `sendPing`; if no message (data or pong via `onPong`) arrived for `2 × ping-interval`, the
session fails. Idle timeout tracks only `DATA` bytes (spec: *Stream idle timeout counts data
only*).

*Alternatives:* Apache HttpClient 5.7 `httpclient5-websocket` was the first choice (one HTTP
stack), but the implementation spike found it connects directly to the target host with no HTTP
proxy route or `CONNECT` tunneling (only SOCKS), so it cannot honor `soht2.client.proxy`. OkHttp
or Tomcat's Jakarta WebSocket client would add a dependency or a container API to the client.

### D6. Transport binding on `ServerConnection`

`ServerConnection` gets a binding of `NONE`, `HTTP` (simple/duplex), or `STREAM`, set with
compare-and-set:

- `upload`, `download`, `exchange` bind `NONE → HTTP`; finding `STREAM` → 409
  (`ExceptionHelper.conflict`), without closing the connection.
- The handshake binds `NONE → STREAM`; finding `HTTP` or `STREAM` → 409.

Simple and duplex may still mix on one connection as they do today.

### D7. Capability advertisement and fallback

- Open responses carry only `X-SOHT2-Transports: simple, duplex, stream` (constant
  `HEADER_TRANSPORTS`); the legacy `X-SOHT2-Transport: duplex` header and its `HEADER_TRANSPORT`
  constant are removed, since the list holds everything the client needs.
- `Soht2Client.OpenResult` derives both `duplex` and `stream` from that list (case-insensitive);
  a response without the header (an older server) means simple only.
- `ConnectionService.serve`: if `transport == STREAM` and `opened.stream()`, attempt the upgrade
  with `future.get(handshake-timeout)` (cancelling the future on timeout); on any failure fall
  through to the existing `isDuplex(opened) ? duplex(state) : exchange(state)`. The first
  fallback is logged as a warning (same pattern as `isFallbackLogged`).
- `TransportType` gains `STREAM`, so `soht2.client.transport: stream` binds; unknown values still
  fail startup.

### D8. Server liveness and abandoned connections

`closeAbandonedConnections` skips connections with an attached stream (as for
`downloadInFlight`). Instead, the stream session's Tomcat read idle timeout
(`org.apache.tomcat.websocket.READ_IDLE_TIMEOUT_MS` session user property) is set to
`abandoned-connections.timeout`, so a client that sends nothing — not even pings — is closed with
`1001`, which closes the `ServerConnection`. The read idle timeout is used rather than the session
max idle timeout because Tomcat applies the latter only when *both* directions are idle, so a busy
pump would keep a silent client alive.

*Verified (task 4.4, Tomcat 11.0):* `WsFrameBase` updates the session's last read activity for
every inbound frame, so client pings count as activity; tests show a pinging session stays open
past the timeout and a silent one is closed with `1001`. The `WINDOW(0)`-with-ping fallback is not
needed.

### D9. New settings

| Property | Default | Notes |
|---|---|---|
| `soht2.client.stream.ping-interval` | `PT20S` | > 0 |
| `soht2.client.stream.handshake-timeout` | `PT10S` | > 0 |
| `soht2.client.stream.receive-window` | `1MB` | > 0 |

No new server settings: frame limits reuse `max-request-size`, liveness reuses
`abandoned-connections.timeout`, and the pump reuses `read-buffer-size` and `socket-read-timeout`.

## Risks / Trade-offs

- **[Removing `X-SOHT2-Transport` breaks duplex detection across versions]** → accepted as a
  breaking change: earlier clients use simple against the new server, and new clients use simple
  against older servers. Both still work; the release notes require upgrading the server and
  clients together.
- **[JDK client proxy/TLS behavior depends on JVM-wide system properties]** → Task group 1 is a
  spike with the JDK client through a Basic-auth proxy (`ws` and `wss`) and with a self-signed
  certificate and mismatched host name. If it cannot tunnel through the proxy, stop and re-plan.
  The properties are set only when the corresponding feature is configured and affect only
  `java.net.http`, which the client uses for nothing else.
- **[`ws://` through a forward proxy]** → verified by the spike: the JDK client tunnels both `ws`
  and `wss` through the proxy with `CONNECT` (first without credentials, then with Basic after
  `407`).
- **[Corporate proxies block upgrades]** → per-session fallback to duplex; each session pays at
  most `handshake-timeout` (a sticky fallback is out of scope).
- **[Reverse proxies close idle WebSockets]** → 20 s pings; docs require proxy idle/read
  timeouts above the ping interval and upgrade support on `/api/connection/*/stream`.
- **[Memory: sessions × receive-window]** → bounded and documented; 100 sessions at 1 MB is
  ≤ 100 MB worst case on the client.
- **[Listener callbacks run on the shared client executor]** → callbacks only copy and enqueue;
  local socket I/O runs on per-session virtual threads.
- **[Pump blocked in `sendMessage` when the client is slow]** → bounded by the credit window,
  so a send never queues more than the granted bytes.

## Migration Plan

1. Upgrade the server and clients together. Until upgraded, earlier clients tunnel with simple
   against the new server, because the legacy `X-SOHT2-Transport` header is gone.
2. `stream` stays opt-in via `soht2.client.transport: stream`.
3. Rollback: set `soht2.client.transport: duplex` (no server change). A new client against an
   older server (no `X-SOHT2-Transports`) falls back to simple automatically.

## Open Questions

- ~~Exact HttpClient 5.7.x version and `httpcore5` override~~ — resolved: HttpClient 5.7
  (requires HttpCore 5.5.1) was evaluated and rejected because `httpclient5-websocket` has no
  HTTP proxy support; the JDK client is used instead (D5).
