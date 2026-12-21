# Proposal

## Why

The Connections screen's `live` refresh mode relies on a single WebSocket established at screen
init. Reverse proxies (e.g. Nginx) commonly close idle WebSockets after a fixed timeout (for
example one hour), so the live connection silently drops during normal use and the screen loses
live updates until a full page reload.

## What Changes

- The UI WebSocket hook (`soht2-ui` `useWebSocket`) will attempt to re-establish the connection
  after a live connection has been successfully established and is then closed by the server side
  (or the network):
  - an immediate reconnection attempt right after the close;
  - if that attempt fails, one further attempt after a 5-second delay;
  - if the retry also fails, final failback to `manual` refresh mode (existing behavior for a
    failed WebSocket).
- The existing fallback-to-manual behavior for an initial connection that never establishes
  remains unchanged (no retry loop for a connection that was never open).
- Intentional client-side close (component unmount / hook `close()`) SHALL NOT trigger any
  reconnection.

## Capabilities

### New Capabilities

(none)

### Modified Capabilities

- `live-connection-updates`: adds a requirement — after a live WebSocket has been established
  and is subsequently closed by the server side, the UI SHALL attempt an immediate reconnection
  and, on failure, one retry after 5 seconds before falling back to manual mode. Existing
  requirements are unchanged.

## Impact

- `soht2-ui/src/hooks/useWebSocket.ts` — reconnection logic (retry policy, new-connection state).
- `soht2-ui/src/components/ConnectionsTable.tsx` — likely no change: it already falls back to
  `manual` when the hook reports `error` and back to `live` when the hook reports `open`; the
  reconnection states must stay consistent with that (verify during implementation).
- No server-side changes: each reconnection issues a fresh single-use ticket via the existing
  `POST /api/ws-ticket` endpoint.
- Documentation: `doc/tips-server.md` WebSocket notes if they describe the fallback behavior.

## Out of scope / assumptions

- Reconnection policy is fixed in the UI (immediate + one 5-second retry); no user-configurable
  retry count, no long-term heartbeat/keepalive protocol change.
- Reconnection is driven by the hook regardless of the user's current refresh-mode toggle, since
  the hook does not know the selected mode; a successful reconnect re-engages live mode through
  the existing state-driven effect (assumption — matches "live is the default when available").
- Reconnection also covers non-server-initiated drops (network failure) once the connection was
  open; the retry policy is the same.
- Signals are best-effort by spec; missed signals during the gap are tolerated (no replay needed).