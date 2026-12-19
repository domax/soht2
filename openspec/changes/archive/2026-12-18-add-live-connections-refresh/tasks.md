# Tasks

## 1. Server: WebSocket dependency and ticket endpoint

- [x] 1.1 Add `spring-boot-starter-websocket` to `soht2-server/build.gradle` and verify the
  project compiles (`./gradlew :soht2-server:compileJava`).
- [x] 1.2 Implement a Caffeine-backed ticket service (issue opaque single-use ticket with short
  TTL, consume-once semantics, principal resolution) and verify with a unit test covering issue,
  consume, reuse-rejection, and expiry.
- [x] 1.3 Add `POST /api/ws-ticket` controller endpoint (authenticated, CSRF-protected) that
  issues a ticket and verify with a controller test that an authenticated request returns a
  ticket and an unauthenticated request returns 401.

## 2. Server: WebSocket handler, handshake auth, and fan-out

- [x] 2.1 Implement the WebSocket handler and `WebSocketConfigurer` registration for
  `/ws/connections` with a `HandshakeInterceptor` that validates/consumes the ticket and stores
  the principal (username + role) in session attributes; verify with a test that a valid ticket
  succeeds and an invalid/expired/reused ticket is rejected.
- [x] 2.2 Implement `ConnectionChangeNotifier` that fans out typed change signals to live
  sessions, scoped by authorization (admins receive all, regular users only their own
  connections), best-effort off the critical path; verify with a unit test covering role-scoped
  delivery and send-failure session drop.
- [x] 2.3 Hook the notifier into `Soht2Service` lifecycle points (`open`, close/post-close,
  `closeAbandonedConnections`) and verify with a test that open and close produce signals for
  the right scopes.
- [x] 2.4 Wire Spring Security so `/api/ws-ticket` requires authentication and the WebSocket
  handshake path is reachable only with a valid ticket; verify with a security test that
  anonymous handshake and anonymous ticket requests are rejected.

## 3. UI: WebSocket client and ticket integration

- [x] 3.1 Add API client functions to request a ticket (`POST /api/ws-ticket`) in
  `soht2-ui/src/api/soht2Api.ts` and verify the request includes auth and CSRF headers like
  other mutating calls.
- [x] 3.2 Implement a shared WebSocket client module/hook (connect with ticket, expose
  open/error/close state and signal events, typed signal payload) in `soht2-ui/src/api/` or
  `soht2-ui/src/hooks/`; verify it compiles and lints (`npm run lint`).
- [x] 3.3 In `soht2-ui/src/api/soht2Api.ts`, add the `X-SOHT2-Client: soht2-client` header to all
  mutating requests only when the UI runs in dev mode (`import.meta.env.DEV`, i.e. `npm run dev`),
  so CSRF-protected calls (including `POST /api/ws-ticket`) work cross-origin in dev; verify it
  compiles and lints (`npx tsc -b`, `npm run lint`).

## 4. UI: ConnectionsTable refresh-mode state machine

- [x] 4.1 Replace the boolean `autoRefresh` with a `refreshMode` state (`manual | automatic |
  live`) in `ConnectionsTable.tsx` and `ConnectionSettings`, keeping the settings shape
  backward-compatible; verify the component compiles and existing manual/automatic behavior is
  preserved.
- [x] 4.2 Engage live mode as the default when the WebSocket connects successfully, and disable
  the live option with fallback to manual mode when the WebSocket cannot be established or
  fails; verify the menu reflects mode availability and selection.
- [x] 4.3 Implement pause conditions (screen inactive, `bypassCounter`, filter-editing debounce
  window, paging/sorting in flight) gating live refreshes without closing the socket; verify
  that signals arriving while paused do not refresh the table.
- [x] 4.4 Implement signal coalescing (~750ms debounce) so a burst produces at most one refresh
  using the current query and page, reusing the existing generation/stale-response machinery;
  verify with a test or manual check that a burst triggers a single reload.
- [x] 4.5 Update the header menu to offer the three modes (manual refresh, automatic toggle,
  live toggle) with correct disabled states; verify the menu renders and behaves as specified.

## 5. Integration and documentation

- [x] 5.1 Run the full build and tests (`./gradlew build`) and verify all modules pass.
- [x] 5.2 Manually verify end-to-end: open the UI, confirm live mode is default when the socket
  connects, confirm a connection open/close updates the table, confirm pause during menu/filter
  interaction, and confirm fallback to manual when the socket is unavailable.
- [x] 5.3 Update README config reference and `doc/tips-*.md` if server tunables (ticket TTL,
  coalescing window) or proxy/WebSocket-upgrade notes are added; verify docs match the
  implemented behavior.

## Workflow follow-up

- Archive this change with `/opsx-archive` once implementation and verification are complete.