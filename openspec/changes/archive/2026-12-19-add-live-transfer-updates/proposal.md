# Proposal

## Why

Live refresh currently signals only connection opening and closing, leaving the Connections
table's byte counters stale during long-lived transfers. Signal changes that affect the displayed
byte totals without turning every socket operation into a WebSocket message or table reload.

## What Changes

- Emit the existing `connections-changed` signal when either counter's formatted value differs
  from its value at the previous signal for that connection, using the UI's `formatBytes()`
  semantics with its default two decimal places.
- Apply a configurable per-connection minimum transfer-notification interval,
  `soht2.server.live-transfer-update-interval`, defaulting to `PT1S`. Opening and closing
  notifications are queued immediately, without the transfer cooldown.
- Isolate all live signaling from tunnel data transfer: tunnel threads at most queue a
  payload-free signal, while formatting, comparison, serialization, and WebSocket sends run on
  dedicated background threads. This applies to open, close, and transfer signals alike.
- Retain changes during the cooldown so an open connection receives a trailing notification
  even if traffic stops before the cooldown expires.
- Preserve owner/admin authorization, payload-free signals, and all three tunnel transports.
- Make live UI refresh coalescing non-starving under sustained signals and retain pending
  refreshes through grid interactions and in-flight requests.

### Assumptions and confirmed decisions

- The user confirmed reuse of `connections-changed`, not a new wire event type, and trailing
  notifications after traffic stops. The signal triggers a reload; it does not carry counters.
- The opening signal establishes the initial counter baseline and starts the first cooldown.
  The interval is server-wide configuration, applied independently to each connection.
- The interval must be positive and represent at least one millisecond. It is a minimum spacing,
  not a hard real-time delivery promise.
- Equality is display equality, not raw-byte equality. Filtering/sorting remains based on the
  existing raw counters and is reevaluated when a refresh occurs.
- UI signals are informational only and may be coalesced, delayed, or dropped. Tunnel data
  transfer, open, and close have priority and must never wait for or fail because of signaling.

### Out of scope

- Transfer rates, per-packet events, new WebSocket endpoints or payload fields, per-user interval
  overrides, runtime configuration changes, and changes to the UI byte-formatting contract.
- Client tunnel changes, byte-accounting changes, new polling modes, or durable/acknowledged
  notification delivery.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `live-connection-updates`: Add display-aware, rate-limited transfer signals and ensure live
  refresh continues under sustained traffic without losing deferred updates.

## Impact

- **Server:** `Soht2Service`, per-connection notification state alongside `ServerConnection`,
  a server-side byte-display formatter, a dedicated transfer sampler component,
  `Soht2ServerConfig`, and `application.yaml`. `ConnectionChangeNotifier` becomes an
  asynchronous, coalescing dispatcher (same `WsSignal` payload, same scoping); socket I/O paths
  stay free of notification work.
- **UI:** `ConnectionsTable.tsx` live-refresh scheduling. `functions.ts` remains the formatting
  reference; the generic `useTimeout` debounce behavior should remain unchanged for other users.
- **Compatibility:** Existing browsers already reload on the reused signal; REST response shapes,
  ticket authentication, and tunnel protocols do not change.
- **Verification/docs:** Focused server formatting, timing, scoping, and transport tests; UI
  sustained-signal/deferred-refresh checks; configuration and live-update documentation in
  `README.md` and `doc/tips-server.md`. No new runtime dependencies are planned.
