# Proposal

## Why

When a target connection fails during `POST /api/connection` (connection refused, reset from an
overflowed accept backlog, or a sneakily-thrown checked `IOException` escaping the
`ServerConnection` constructor), no exception handler maps the failure: the server can answer the
open request with **HTTP 200 and an empty body** (no `X-SOHT2-Transport` header) instead of an
error. Verified during the `tunnel-perf-quick-wins` measurements: a burst of 16 concurrent opens
against a target with a small accept backlog produced ~9 empty-200 responses. The client then
fails on a null body (NPE), so session opens fail, hang, or retry unclearly — a likely contributor
to the observed slowness under many concurrent sessions. The existing `tunnel-transport`
requirement "Target connect is bounded" already promises an error status for open requests; the
implementation does not honor it for any failure mode.

## What Changes

- Map target-connect failures on the open path to a defined HTTP error status with a
  human-readable message, so the open endpoint never answers a failed open with 200/empty body
  or an unmapped exception.
- Catch connect failures explicitly around target connection establishment in
  `Soht2Service.open` (vavr `Try.of(...)` / `ServerConnection.builder().build()` sneakily throws
  checked `IOException`s), and convert them to a mapped `ResponseStatusException`.
- Clarify the `tunnel-transport` spec: open requests that fail to connect to the target SHALL be
  answered with an explicit error status (not "the same status as other target failures", which
  is ambiguous and was not implemented).
- Update `ConnectionControllerTest` / `Soht2ServiceTest` cases that currently assert the
  unmapped-exception behavior.

## Capabilities

### New Capabilities

(none)

### Modified Capabilities

- `tunnel-transport`: the "Target connect is bounded" requirement is reworded — target-connect
  failures on the open request (timeout or immediate connect failure) SHALL be answered with an
  explicit error status and message; the ambiguous "same error status it uses for other target
  connection failures" clause is removed. A scenario for an immediately-refused target is added.

## Impact

- **Code**: `soht2-server` — `Soht2Service.open` (explicit catch + mapped error), possibly
  `ConnectionController.open` (only if mapping is done there); no new dependencies expected.
- **Tests**: `ConnectionControllerTest.open_targetConnectFailure_propagatesSameWay` and
  `Soht2ServiceTest.testOpen_unreachableTargetFailsWithinConnectTimeout` must be updated to the
  new mapped behavior.
- **Client**: `soht2-client` behavior is unchanged; a mapped 5xx already makes the client's
  `RestClient.retrieve()` fail cleanly instead of on a null body. Client-side retry/backoff on
  open is **out of scope** (possible follow-up change).
- **API semantics**: error responses on `POST /api/connection` for target-connect failures become
  deterministic; the success path is untouched.

## Assumptions and Out of Scope

- Assumption: `spring.web.error.include-message: always` is already configured, so a
  `ResponseStatusException` with a message yields a readable error body.
- Assumption: target failures during data exchange keep their current behavior (410 Gone); only
  the open path changes.
- Out of scope: client-side retry/backoff logic, changes to the accept-backlog/OS limits, and any
  change to success-path behavior or transport modes.
