# Tasks

## 1. Spike: JDK WebSocket client feasibility (gate)

- [x] 1.1 Evaluate Apache HttpClient 5.7 `httpclient5-websocket` (requires overriding HttpClient to 5.7 and HttpCore to 5.5.1); result: rejected because it connects directly to the target with no HTTP proxy or `CONNECT` support, and the override was reverted
- [x] 1.2 Write a throwaway test (not committed) that connects a JDK `java.net.http` WebSocket to a local WebSocket echo endpoint (a) through a local HTTP proxy requiring Basic auth, for both `ws` and `wss`, with `jdk.http.auth.tunneling.disabledSchemes` set to empty, and (b) over `wss` with a self-signed certificate for a mismatched host name using the trust-all `SSLContext` and `jdk.internal.httpclient.disableHostnameVerification`; verify both exchange binary messages and that `ws` through the proxy uses `CONNECT`. If (a) or (b) cannot be achieved, stop and report so the change can be re-planned (design Risks)
- [x] 1.3 Record the spike results (including whether `ws` needs `CONNECT`) in design.md D5/Risks and verify `openspec validate add-stream-transport --strict` still passes

## 2. Shared protocol constants

- [x] 2.1 Add to `Soht2Protocol`: `TRANSPORT_STREAM`, `HEADER_TRANSPORTS` (`X-SOHT2-Transports`), `HEADER_STREAM_ENCODING` (`X-SOHT2-Stream-Encoding`), `PATH_STREAM` (`stream`), message type bytes `DATA`/`DATA_COMPRESSED`/`WINDOW`, close reason `eos`; add `STREAM` to `TransportType`; verify `./gradlew :soht2-common:build` passes
- [x] 2.2 Add a small codec in `soht2-common` to encode/decode the 1-byte-prefixed messages (D2), rejecting unknown types and malformed `WINDOW` payloads; verify with unit tests for each type, an empty payload, an unknown type, and a short `WINDOW`

## 3. Server: advertisement and transport binding

- [x] 3.1 Add `X-SOHT2-Transports: simple, duplex, stream` to the open response in `ConnectionController` (keep `X-SOHT2-Transport: duplex` unchanged; superseded by 8.1, which removes it) and its OpenAPI annotation; verify in `ConnectionControllerTest` that both headers are present with the expected values
- [x] 3.2 Add the `NONE`/`HTTP`/`STREAM` binding to `ServerConnection` (D6) and bind `HTTP` in `Soht2Service.upload`, `download`, and `exchange`, answering 409 via `ExceptionHelper.conflict` on a `STREAM`-bound connection without closing it; verify with `Soht2ServiceTest` cases for each request type and that simple and duplex may still mix

## 4. Server: stream endpoint and handler

- [x] 4.1 Implement `StreamHandshakeInterceptor` (410 missing/closed, 403 not owner, 409 binding conflict, store `ServerConnection` in attributes) and register a `StreamWebSocketHandler` in `WebSocketConfig` at `/api/connection/*/stream` with the configured allowed origins; verify with tests for 401 without credentials, 403 another user, 410 unknown id, 409 after a download, 409 on a second upgrade
- [x] 4.2 Implement inbound handling with partial messages (keep Tomcat's default binary buffer; assemble each message in the handler and close `1009` once it exceeds `max-request-size`): decode, decompress with the existing bounded `decompress`, write to the target under `writeLock`, update `lastActivity`/`bytesWritten`, add `WINDOW` credits; close `1009` on oversize or decompression overflow, `1002` on protocol violation, `1011` on target write failure; verify with tests for data written in order, compressed message, oversized message (no bytes written), compression bomb (no bytes written)
- [x] 4.3 Implement the per-session outbound pump on a virtual thread (D4): send `DATA` only within granted credits, coalesce available bytes up to `min(credits, read-buffer-size)`, close `1000 eos` after final bytes on target EOF and `1011` on target read failure; close the `ServerConnection` from `afterConnectionClosed`/`handleTransportError` and close the WebSocket from `ServerConnection.close()`; verify with tests: target EOF delivers final bytes then `eos`, server sends nothing without credit, connection removed from active list after close
- [x] 4.4 Skip stream-attached connections in `closeAbandonedConnections` and set the WebSocket session max idle timeout to `abandoned-connections.timeout` (D8); verify with tests that a session receiving only pings stays open past the timeout and a silent session is closed with `1001`. If inbound pings do not count as activity, record it in design.md D8 and add the `WINDOW(0)`-with-ping fallback to task 5.4
- [x] 4.5 Document the stream endpoint, close codes, and reverse-proxy requirements (WebSocket upgrade on `/api/connection/*/stream`, idle timeout above the ping interval) in `doc/tips-server.md` and the server section of `README.md`; verify the docs match the implemented paths and codes

## 5. Client: configuration and WebSocket client

- [x] 5.1 Add `soht2.client.stream.ping-interval` (`PT20S`), `handshake-timeout` (`PT10S`), `receive-window` (`1MB`) to `Soht2ClientProperties` with validation in `afterPropertiesSet()` and defaults in `application.yaml`; verify `Soht2ClientPropertiesTest` covers `transport: stream` binding and each non-positive value failing with the property name
- [x] 5.2 Add a `WebSocketClientConfig` bean building a JDK `HttpClient` (D5) with a virtual-thread executor, `connectTimeout` = `handshake-timeout`, `ProxySelector` and a proxy-only Basic `Authenticator` from `soht2.client.proxy`, and the shared trust-all `SSLContext` (extracted from `HttpClientConfig`) when `disable-ssl-verification` is set; set `jdk.http.auth.tunneling.disabledSchemes` / `jdk.internal.httpclient.disableHostnameVerification` before building only when the matching feature is configured; close the client on context close; verify with tests for direct, Basic-auth proxy, and trust-all TLS modes, and an untrusted certificate failing when verification is enabled
- [x] 5.3 Parse `X-SOHT2-Transports` into `OpenResult.stream` in `Soht2Client.open` and add a `Soht2Client.stream(...)` method performing the upgrade to `{url}/{id}/stream` (scheme `ws`/`wss`) with Basic credentials, `X-SOHT2-Client`, and `X-SOHT2-Stream-Encoding`, bounded by `handshake-timeout`; verify with `Soht2ClientTest` for header parsing (present, absent, mixed case) and upgrade timeout

## 6. Client: stream session

- [x] 6.1 Implement the stream session in `ConnectionService` (D5): the listener assembles fragments by the `last` flag, enqueues each complete message into a per-session queue, then calls `request(1)`; a writer virtual thread writes to the local socket and grants `WINDOW` credits (initial `receive-window`, then batched at half the window); the session thread reads local bytes, compresses per entry, sends `DATA`/`DATA_COMPRESSED`, under a per-session send lock that waits for each send future (serializing `DATA` and `WINDOW`); verify with a loopback test of several MB each way concurrently, byte-exact and in order
- [x] 6.2 Implement end-of-stream and failure handling: local EOF → final data then close `1000`; server `1000 eos` → close local after queued data is written; any other close/error → `closeSession` without resume; verify with tests for target EOF after data, local EOF after data, target reset, and a dropped WebSocket
- [x] 6.3 Implement keepalive and idle handling: ping when nothing sent for `ping-interval`, fail after `2 × ping-interval` without any server message, and apply `disconnect-on-idle-timeout` to `DATA` bytes only; verify with tests using short intervals for an idle session staying open, an unresponsive server being closed, and keepalive-only traffic hitting the idle timeout
- [x] 6.4 Implement flow-control verification: verify with a test where the local reader stalls while the target sends 50 MB with a 1 MB window that the client's queued bytes never exceed the window, all bytes arrive after the reader resumes, and a second concurrent session keeps flowing
- [x] 6.5 Wire selection and fallback in `ConnectionService.serve` (D7): with `transport: stream` and `opened.stream()`, try the upgrade; on non-advertisement, failure, or timeout continue the same connection via `duplex(state)` or `exchange(state)`, logging the first fallback as a warning; verify with tests for a duplex-only server, a rejected upgrade, a hanging upgrade (2 s timeout), and that the target sees a single connection
- [x] 6.6 Document the `stream` transport in `README.md` (Transport section and `application-client.yaml` example with `soht2.client.stream.*`), `doc/tips-client.md` (when to use, proxy requirements, memory = sessions × receive-window, fallback), and `AGENTS.md` (transport list and the note that the JDK `java.net.http` client is used only for stream WebSockets, with its JVM-wide proxy/TLS properties); verify the documented properties match `Soht2ClientProperties`

## 7. Integration checks

- [x] 7.1 Run `./gradlew spotlessApply build` and verify all modules build and every test passes
- [x] 7.2 Run the server and a client with `transport: stream` locally, tunnel an interactive session (e.g. SSH) and a large download, and verify the connection appears in the Connections UI and its history record has correct byte counts after close
- [x] 7.3 Run `openspec validate add-stream-transport --strict` and verify it passes

## 8. Single transport advertisement header

- [x] 8.1 Remove `X-SOHT2-Transport` from `ConnectionController.open()` and its OpenAPI annotation, keeping only `X-SOHT2-Transports`; verify in `ConnectionControllerTest` that the open response carries `X-SOHT2-Transports` and no `X-SOHT2-Transport`
- [x] 8.2 Remove `HEADER_TRANSPORT` from `Soht2Protocol` and update the javadoc of `HEADER_TRANSPORTS`, `TRANSPORT_DUPLEX`, and `TRANSPORT_SIMPLE` that refers to it; verify all modules compile
- [x] 8.3 Derive `OpenResult.duplex` (like `stream`) from `X-SOHT2-Transports` in `Soht2Client.open`, and switch the open-response stubs in `Soht2ClientTest`, `SimpleTransportTest`, and any other client test to that header; verify with `Soht2ClientTest` cases for a listed duplex, a missing header (simple), a legacy `X-SOHT2-Transport: duplex` only (simple), and mixed case
- [x] 8.4 Document the breaking change: `README.md` (transport advertisement, fallback, and upgrade-together note), `doc/tips-client.md` (rollback/fallback wording), `doc/tips-server.md` if it mentions the legacy header, and `AGENTS.md` (protocol constants list); verify no doc still mentions `X-SOHT2-Transport` as current behavior
- [x] 8.5 Run `./gradlew spotlessApply build` and `openspec validate add-stream-transport --strict`; verify both pass

## Workflow follow-up

- Archive the change with `/opsx-archive` after review.
