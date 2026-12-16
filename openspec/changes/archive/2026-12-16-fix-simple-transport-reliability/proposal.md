# Proposal

## Why

The simple transport can leave forwarded proxy connections hanging because it reports remote EOF
and socket failures as empty successful exchanges. Its fixed local-read waits and idle sleeps also
add avoidable latency; these defects plausibly explain the reported Squid instability, although
the deployed failure has not been reproduced and normal concurrent sessions do not share streams.

## What Changes

- **BREAKING (terminal-state semantics only):** Stop preserving the legacy behavior that reports
  EOF and target socket failures as successful empty exchanges. Deliver final target bytes before
  graceful EOF, then terminate the session with HTTP 410; close failed target connections.
- Make simple client cleanup deterministic for EOF, local I/O failures, and failed exchanges.
  Close the local socket before waiting for server cleanup, without matching exception messages.
- Remove the normal local-read delay between active download chunks. Make idle polling waits
  wake on local input while retaining configured backoff when both directions are idle.
- Preserve per-session byte ordering, independent concurrent sessions, bounded buffers, one
  in-flight exchange per session, compression, and the existing successful wire format.
- Add focused concurrency, terminal-state, and timing coverage and document the changed behavior
  and remaining limitations of simple mode.

### Assumptions and scope

- The recommended scope from exploration is lifecycle correctness followed by low-complexity
  client polling optimization. Existing duplex behavior and the default transport remain unchanged.
- Correcting terminal-state semantics is intentional, not a new selectable transport. Existing
  clients already terminate on failed exchanges; no new request fields or negotiation are needed.
  A new client cannot repair an old server's missing EOF signal.
- The root cause of the user's deployed Squid failure remains a hypothesis, not an acceptance
  claim. Automated acceptance uses controlled local sockets and HTTP behavior.
- Out of scope: automatic retry/replay, sequence numbers for simple, parallel exchanges within
  one session, reordering buffers, TCP half-close support, multiplexing, new HTTP transports,
  global connection locks, server read-ahead pumps, and changes to duplex or proxy authentication.
- Server target-read timeout tuning and elimination of upload-only target-read waits are deferred.
  This change improves client waiting without changing the simple request/response architecture.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `tunnel-transport`: Correct simple terminal-state semantics, preserve ordered concurrent
  transfers, and define responsive active draining and input-wakeable idle polling.

## Impact

- Server: `Soht2Service.exchange`, the simple endpoint's documented HTTP outcomes, and related
  service/controller tests. Reuse `ServerConnection` locking/close and `ExceptionHelper` errors.
- Client: `ConnectionService` simple loop and cleanup; reuse the existing HTTP client, poll
  strategies, compression, and session state where practical.
- API: `POST /api/connection/{id}` keeps its path, request body, compression, and successful byte
  response. Graceful target EOF and target I/O failures now terminate with 410 instead of 200
  with an empty body. A normal target-read timeout still returns an empty success.
- Specifications: explicitly revise the promise of unchanged simple behavior; retain compatibility
  for successful transfers and old-server fallback.
- Documentation: root README transport/configuration guidance and `doc/tips-client.md`.
- No production dependency additions, database changes, or UI changes are expected.
