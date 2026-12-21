# Tasks

## 1. Reconnection logic in the UI hook

- [x] 1.1 In `soht2-ui/src/hooks/useWebSocket.ts`, track whether the current connection
  generation has ever reached `open` (ref flag), and on a server/network close of an established
  connection start an immediate reconnection through the existing connect path (fresh ticket, new
  socket) reporting `connecting` while in flight; verify with `cd soht2-ui && npm run lint` and a
  manual check that killing the server-side socket (or waiting a proxy timeout) recovers to `open`
  without a page reload.
- [x] 1.2 If the immediate reconnection attempt fails, schedule one further attempt after 5000 ms;
  report `error` only after that retry also fails; verify manually that a second failure ends in
  `error` (Connections screen falls back to manual) and that a successful delayed retry restores
  `open`.
- [x] 1.3 Ensure reconnection is fully cancelled by the existing intentional-close path:
  `close()`, hook cleanup on unmount, and generation bumps clear the pending retry timer and the
  established flag so no reconnect happens after an intentional close; verify manually that
  navigating away from the Connections tab does not reopen a socket (Network tab shows no new
  ticket/WebSocket requests).
- [x] 1.4 Verify `ConnectionsTable.tsx` needs no behavioral change: `open` re-engages live mode
  and final `error` falls back to manual via the existing `wsState` effect; adjust only if
  observation shows a conflict, and note any deviation in this file's tasks; verify with
  `cd soht2-ui && npm run build` succeeding. (No change needed; deviation: the manual browser
  checks in 1.1–1.3 were replaced by an automated jsdom harness driving the real hook with a
  fake WebSocket — all scenarios passed; `npm run lint` and `npm run build` pass.)

## 2. Documentation

- [x] 2.1 Add a bullet to the WebSocket Connection Signals section of `doc/tips-server.md`
  describing the UI reconnection policy (immediate attempt plus one retry after 5 s after a
  server/proxy-initiated close, then manual fallback); verify the bullet reads correctly in the
  rendered markdown and mentions the proxy-timeout motivation.

## Workflow follow-up

- Review the change, then apply it with `/opsx-apply`.
- Archive the change after implementation is verified.