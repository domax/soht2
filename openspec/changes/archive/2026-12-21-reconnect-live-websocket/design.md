# Design

## Context

See `proposal.md` — Why. The live WebSocket lifecycle is owned entirely by
`soht2-ui/src/hooks/useWebSocket.ts`: it issues a single-use ticket via `WsApi.issueTicket()`,
opens the socket, and reports `idle | connecting | open | error`. `ConnectionsTable.tsx` reacts
to `open` (select live mode) and `error` (fall back to manual, live option disabled) in a small
effect. There is currently no reconnection: any close ends in `error`.

Constraints: tickets are short-lived and single-use, so every reconnect must issue a fresh
ticket; the hook guards against stale callbacks with a `connectIdRef` counter bumped by
`close()`; there is no UI test runner, so verification is manual plus lint/build.

## Goals / Non-Goals

**Goals:**
- Transparently recover the live WebSocket after a server/proxy-initiated close, with at most
  one immediate attempt plus one attempt 5 seconds later.
- Keep `ConnectionsTable` and its mode-selection logic unchanged if possible.

**Non-Goals:**
- No server changes, no heartbeat/ping protocol, no configurable retry policy.
- No retry for a connection that never reached `open` (initial failure keeps current behavior).
- No reconnection after an intentional client-side `close()`.

## Decisions

1. **Reconnection lives in `useWebSocket`, not in `ConnectionsTable`.**
   The hook owns ticket issuance, the socket, and the stale-callback guard, so it is the natural
   place for the retry policy. Alternative (component-level reconnect loop) was rejected: it
   would duplicate ticket/connect orchestration and race the hook's `connectIdRef` guard.

2. **Reuse existing states; report `connecting` during reconnect attempts.**
   While a reconnect attempt is in flight the hook stays (or returns to) `connecting`, and only
   reports `error` after the delayed retry also fails. `ConnectionsTable` then needs no change:
   `open` re-engages live, final `error` falls back to manual. Alternative (a new `reconnecting`
   state) was rejected: it would force component changes and menu-state tweaks for no behavioral
   gain.

3. **Track "established" per connection generation.**
   A flag (ref) is set when a socket reaches `open`; reconnection is only considered for closes
   that happen after that flag, and `close()` / generation bump clears it. This preserves the
   current behavior where an initial connection failure ends in `error` with no retries.

4. **Retry sequence: immediate attempt, then one attempt after 5 s, then stop.**
   The immediate attempt reuses the same connect path (fresh ticket, new `WebSocket`). The
   delayed retry is a `setTimeout` (5000 ms) that is tracked in a ref and cleared on `close()`,
   unmount, and on any successful re-establishment. Alternative (exponential backoff, N retries)
   was rejected: the user specified a fixed, small policy and this is a single-screen admin UI.

5. **Reconnect regardless of the user's current refresh-mode toggle.**
   The hook does not know the selected mode; a successful reconnect reports `open`, and the
   existing component effect re-selects live mode (consistent with "live is the default when
   available"). This is recorded as an assumption in the proposal.

## Risks / Trade-offs

- [A proxy that closes on a fixed schedule causes periodic reconnect churn] → Each drop is a
  bounded two-attempt sequence with a fresh ticket; cost is negligible for an admin UI.
- [Server truly down after an established session] → Both attempts fail, hook reports `error`,
  screen falls back to manual — same as today's unavailable case; user reloads when the server
  returns.
- [Timer or socket leaks on unmount] → The existing `close()` cleanup path bumps `connectIdRef`
  and clears the pending retry timer; tasks include verifying both cancellation paths.
- [`connecting` during reconnect briefly re-enables nothing] → Live menu toggle is disabled
  unless state is `open`, which is acceptable during a short reconnect window.

## Migration Plan

Pure UI change; no data or API migration. Rollback is reverting the hook change.