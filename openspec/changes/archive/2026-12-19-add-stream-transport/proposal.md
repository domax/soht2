# Proposal

## Why

The `duplex` transport already decouples upload from download, but it still pays per-chunk HTTP
request/response overhead, re-issues a held download request at least every
`download-hold-timeout`, and uses two HTTP connections per session. A single long-lived, full
bidirectional WebSocket per session carries both directions as frames over one TCP connection,
delivering bytes as soon as either peer produces them. The JDK's built-in `java.net.http`
WebSocket client supports HTTP proxies and custom TLS, so this can be added without a new client
dependency. (Apache HttpClient 5.7's `httpclient5-websocket` module was evaluated first and
rejected: it cannot connect through an HTTP proxy.)

## What Changes

- Add a third, opt-in tunnel transport `stream`, selected with `soht2.client.transport: stream`.
  `duplex` remains the default; `simple` is unchanged.
- The tunnel is still opened with the existing `POST /api/connection` request. The client then
  upgrades to a WebSocket on a new per-connection endpoint under `/api/connection/{id}/...`,
  authenticated with the same HTTP Basic credentials and connection-owner check as other tunnel
  requests (not the UI's ticket-based `/ws/**` endpoint).
- Both directions of a `stream` session travel as binary WebSocket messages; target end-of-stream,
  local EOF, and failures are signaled with WebSocket close frames. A dropped WebSocket ends the
  session (no resume), matching how duplex already ends a session on a failed request.
- Flow control: the server only sends target data within a credit window granted by the client,
  so a slow local application cannot make the client buffer unboundedly.
- Keepalive pings keep idle sessions alive through proxies; pings do not count as traffic for
  `disconnect-on-idle-timeout`.
- **BREAKING**: the open response advertises the supported transports in a single header,
  `X-SOHT2-Transports` (e.g. `simple, duplex, stream`); the legacy `X-SOHT2-Transport: duplex`
  header is removed. Earlier clients detect duplex only through the removed header, so against the
  new server they fall back to `simple`; a new client against an older server (no
  `X-SOHT2-Transports`) uses `simple`. Upgrade the server and clients together.
- When `stream` is selected but the server does not advertise it or the WebSocket handshake fails,
  the client continues the same opened connection with `duplex` (and with `simple` if the server
  lacks duplex), without reconnecting to the target.
- Once a connection is bound to `stream`, the server rejects duplex/simple data requests for it,
  and vice versa.
- Client WebSocket stack: the stream WebSocket uses the JDK `java.net.http` client (no new
  dependency); it honors the existing proxy (with Basic auth) and `disable-ssl-verification`
  settings. Apache HttpClient 5 remains the only stack for tunnel HTTP requests.

## Capabilities

### New Capabilities

_None._ The `stream` transport is a new mode of the existing tunnel transport.

### Modified Capabilities

- `tunnel-transport`: add requirements for the `stream` transport (bidirectional streaming,
  end-of-stream and failure signaling, flow control, keepalive and idle timeout, ownership,
  transport binding, size bounds, advertisement and fallback, abandoned-connection handling),
  extend "Transport is selectable on the client" to accept `stream`, and change "Client falls back
  to simple for older servers" to detect duplex only from `X-SOHT2-Transports`.
- `client-tunneling`: require that the stream WebSocket connection honors the configured proxy,
  proxy Basic authentication, `disable-ssl-verification`, and the non-browser client identification.

## Impact

- **Common**: `Soht2Protocol` gains the stream path suffix, the capability header, close
  reasons/codes, and the `TransportType.STREAM` value; the legacy `HEADER_TRANSPORT`
  (`X-SOHT2-Transport`) constant is removed.
- **Server**: new WebSocket handler + handshake interceptor registered in `WebSocketConfig`;
  `SecurityConfig` (handshake under `/api/**`); `ConnectionController` open response header
  (only `X-SOHT2-Transports`);
  `Soht2Service`/`ServerConnection` (transport binding, stream pump, abandoned-connection check);
  new `soht2.server.*` stream settings; Tomcat WebSocket buffer sizing.
- **Client**: new `WebSocketClientConfig` building a JDK `HttpClient` that mirrors the proxy and
  TLS settings of `HttpClientConfig` (no `build.gradle` change); `ConnectionService` (stream session loop and
  fallback); `Soht2Client.open` (capability parsing); `Soht2ClientProperties` (new
  `soht2.client.stream.*` settings and validation).
- **Docs**: `README.md` (Transport section, config examples), `doc/tips-client.md`,
  `doc/tips-server.md`, `AGENTS.md` (transport list, HTTP-stack note).
- **Operations**: reverse proxies must allow WebSocket upgrades on `/api/connection/*/stream`
  (already required for `/ws/connections`) with an idle timeout longer than the ping interval.

## Assumptions

- The JDK `java.net.http` WebSocket client can tunnel `ws` and `wss` through an HTTP proxy with
  Basic authentication (with the JVM-wide `jdk.http.auth.tunneling.disabledSchemes` set to
  empty) and can accept any certificate and host name (trust-all `SSLContext` plus the JVM-wide
  `jdk.internal.httpclient.disableHostnameVerification`). This is verified by a spike as the
  first implementation task; if it fails, the change is paused and re-planned.
- Tomcat (the server's embedded container) handles the server side; no new server dependency is
  needed beyond the WebSocket starter already in use.

## Out of Scope

- Making `stream` the default transport.
- Resuming a `stream` session after the WebSocket drops.
- Remembering a failed upgrade across sessions (sticky fallback); each session tries once.
- WebSocket over HTTP/2 (RFC 8441) and `permessage-deflate`.
- TCP half-close semantics.
- Showing a session's transport in the admin UI.
