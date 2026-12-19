# Design

## Context

See proposal.md — Why. Current state that shapes the approach:

- The server has no WebSocket support yet; `soht2-server` uses Spring Boot 4.1, Spring Security
  with stateless HTTP Basic, Caffeine cache, and virtual threads.
- All connection lifecycle events funnel through `Soht2Service`: `open()` (pool put),
  `postCloseAction()` (pool remove + history enqueue), and `closeAbandonedConnections()`.
- The UI (`ConnectionsTable.tsx`) has a binary refresh model: manual menu item plus a 5-second
  `useInterval` auto-refresh, paused by `bypassCounter` while grid menus/panels are open.
  `ConnectionChangedEvent` (fired by the close dialog) triggers immediate reloads. Inactive tabs
  unmount the table via `TabPanel`, so polling already stops when the screen is inactive.
- UI auth is in-memory HTTP Basic only (`httpClient.setBasicAuth`); credentials are never
  persisted. Browsers cannot set an `Authorization` header on `new WebSocket()`.
- The `active-connections` spec already defines page-aware refresh, stale-response guarding
  (generation counter), and page-correction behavior that live refresh must reuse.

## Goals / Non-Goals

**Goals:**
- Server-pushed change signals over WebSocket, scoped by subscriber authorization.
- Ticket-based handshake authentication that does not expose Basic credentials.
- A three-mode refresh state machine (manual / automatic / live) with live default-on when
  available and manual fallback when not.
- Coalesced, pausable live refreshes that reuse the existing paged-query machinery.
- An extensible signal channel so History and Users can adopt it later without rework.

**Non-Goals:**
- Pushing connection data over the WebSocket (signals only).
- Live updates for History and Users screens (design for extensibility, not implemented).
- Multi-tab WebSocket multiplexing or session resumption.
- Changes to tunnel transport or the polling endpoints' contracts.

## Decisions

### D1. Transport: raw WebSocket via `spring-boot-starter-websocket`

Use Spring's native WebSocket support (`WebSocketHandler` + `WebSocketConfigurer`) rather than
STOMP/SockJS. Rationale: the payload is a trivial one-way signal; STOMP adds a subscription
protocol and SockJS adds fallback transports that complicate security and the client. The
project already uses plain HTTP; a raw handler keeps the surface small. Alternatives considered:
STOMP over SockJS (heavier, unnecessary), SSE (one-way but lacks the explicit "live mode"
semantics and reconnection control the user asked for; WebSocket was requested).

### D2. Handshake auth: short-lived single-use ticket

Add `POST /api/ws-ticket` (authenticated, CSRF-protected like other mutating endpoints) that
issues an opaque random ticket stored in a Caffeine cache with a short TTL (default 30s) and
single-use consumption. The UI calls it after login/when opening the socket, then connects
`ws(s)://<origin><context>/ws/connections?ticket=<t>`. A `HandshakeInterceptor` validates and
consumes the ticket, resolving the principal (username + role) into WebSocket session
attributes; an invalid/expired/reused ticket rejects the handshake (HTTP 401). Rationale:
browsers cannot set `Authorization` on a WebSocket; persisting Basic credentials in the browser
or passing them in the URL/subprotocol is a leak risk; a ticket keeps the stateless Basic model
intact and gives clean revocation. Alternatives considered: cookie/session auth (introduces
session state alongside stateless Basic — larger security-model change), credentials in query
param (leak risk), `Sec-WebSocket-Protocol` carrier (same leak risk, awkward).

### D3. Signal payload: minimal JSON, role-scoped fan-out

Signal message: `{"type":"connections-changed"}` (extensible `type` field so History/Users can
add their own signal types later, e.g. `history-changed`, `users-changed`). A
`ConnectionChangeNotifier` service holds the live WebSocket sessions and fans out on lifecycle
events: administrators (role `ADMIN` in session attributes) receive all signals; regular users
receive only signals for their own connections (the notifier filters by the connection owner
username captured at `open`/close time). Fan-out is best-effort and off the critical path
(send failures drop the session, mirroring the `Soht2HistoryWriter` philosophy). Rationale:
signals carry no data, so the server stays dumb and the client reuses its existing paged query;
role-scoping prevents cross-user information leaks about activity.

### D4. Client refresh state machine: `manual | automatic | live`

Replace the boolean `autoRefresh` with a `refreshMode` state. Live mode subscribes to the
WebSocket; on open, if the socket connects successfully, live becomes the default mode. On
handshake failure or socket error/close, live is disabled for the session and the mode falls
back to manual (per user decision); the menu shows the live item disabled with a hint. The
existing 5s automatic interval and manual refresh remain unchanged and available in all modes.
Mode selection is stored in `ConnectionSettings` so it survives tab switches (the settings
object already persists `autoRefresh`; it becomes `refreshMode` plus a derived
`autoRefresh`-compatible value for backward compatibility of the settings shape).

### D5. Pause + coalescing on the client

Live refreshes are gated by a single "may refresh" predicate combining:
- screen active (tab shown — already free via `TabPanel` unmount/remount),
- `bypassCounter === 0` (no grid menu/preference panel open — existing mechanism),
- no filter editing in progress (the 700ms debounce window),
- no paging/sorting change in flight.

Incoming signals are coalesced with a short debounce (~750ms, reusing the `useDebounce` hook
pattern): a burst produces at most one `load(queryRef.current, true)` call, which already
reuses the generation/stale-response machinery and page-correction behavior. Pausing does not
close the socket or change the mode; queued signals are simply dropped (the next signal after
resume triggers a refresh). Rationale: satisfies the "reasonable frequency" and "stop while
user uses controls" requirements without server-side rate limiting.

### D6. Extensibility for History/Users

The notifier, ticket endpoint, and WebSocket handler are generic: the ticket resolves a
principal, the handler broadcasts typed signals, and the client socket is a shared module
(`src/api/` or a hook) that any table can subscribe to. History and Users would later add their
own signal types and mode state machines without touching the transport. This change wires only
Connections.

### D7. Security wiring

- `/api/ws-ticket` is under `/api/**` → already requires authentication; CSRF applies (the UI
  sends the `X-XSRF-TOKEN` header like other POSTs; see D8 for the dev-mode exception).
- The WebSocket handshake path `/ws/connections` is permitted for the handshake itself but the
  `HandshakeInterceptor` enforces ticket validity; no anonymous signal delivery is possible.
- CORS: the WebSocket is same-origin (UI served by the server), so no CORS change is needed for
  production; Spring attaches an origin-checking interceptor to every WebSocket registration, so
  `WebSocketConfig` passes `soht2.server.cors.allowed-origins` to the registration — if a separate
  origin is ever used (e.g. the Vite dev server), that origin must be listed there (documented as
  a limitation).

### D8. Dev-mode cross-origin support: `X-SOHT2-Client` header under `npm run dev`

In dev mode the UI runs on the Vite dev server (`http://localhost:5173`) while the API lives at
`http://localhost:8080/soht2` — cross-origin. The browser does not persist the server's
`XSRF-TOKEN` cookie from a cross-origin `fetch` response, so the `X-XSRF-TOKEN` header is never
sent and CSRF-protected mutating calls (including `POST /api/ws-ticket`) fail with 403.

To make dev mode work, the UI sends the existing `X-SOHT2-Client: soht2-client` header on all
mutating requests **only when running in dev mode** (`import.meta.env.DEV`, i.e. `npm run dev`).
The server already ignores CSRF for requests carrying this header (`SecurityConfig`), a mechanism
established for the `soht2-client` transport. Production builds (same-origin) do not send the
header, so the cookie-based CSRF flow stays fully in effect there.

Security posture is unchanged: HTML forms cannot set custom headers, and cross-origin requests
with the header still require a CORS preflight that succeeds only for origins listed in
`soht2.server.cors.allowed-origins` (which must include the Vite origin in dev — a setup
prerequisite, documented alongside the header).

Alternatives considered: Vite dev proxy (makes dev same-origin but changes dev tooling, out of
scope here); cookie/credentials-based CSRF in dev (larger security-model change); disabling CSRF
for a dev profile (weakens the guarantee and diverges from production behavior).

## Risks / Trade-offs

- [Ticket endpoint adds an authenticated POST per socket open] → Tickets are cheap (Caffeine
  put); the UI opens one socket per tab and reconnects only on failure, so volume is low.
- [Signal-only means each subscriber re-queries on change] → Acceptable at current scale;
  coalescing bounds refresh frequency; full-row push was rejected as premature (would duplicate
  paging logic server-side).
- [WebSocket through a reverse proxy may be blocked/buffered] → Fallback to manual mode is
  explicit and the live option is disabled; document that proxies must allow WebSocket upgrade
  (README/tips note).
- [Stale sessions after server restart] → Client detects socket close, disables live, falls
  back to manual; no automatic reconnect storm (reconnect only on explicit user action or page
  reload — keep it simple; document as a possible future enhancement).
- [Settings shape change (`autoRefresh` → `refreshMode`)] → Keep `ConnectionSettings`
  backward-compatible by deriving the old field; settings are in-memory per page session, so
  migration risk is minimal.
- [Fan-out on the close path could add latency] → Notifier send is best-effort and off the
  critical path; failures only drop the session.

## Migration Plan

No data migration. Deploy server and UI together (the UI degrades gracefully to manual mode if
the server lacks the endpoint/socket). Rollback: revert the UI to the two-mode model; the server
WebSocket/ticket additions are inert without a client. No config is required by default;
optional tunables (ticket TTL, coalescing window) may be added later without spec changes.

## Open Questions

- Exact coalescing window (750ms proposed) and ticket TTL (30s proposed) are tunable defaults
  that do not change the specs or task breakdown.
- Whether to add automatic WebSocket reconnect with backoff is deferred; current design falls
  back to manual and requires a page reload to retry.