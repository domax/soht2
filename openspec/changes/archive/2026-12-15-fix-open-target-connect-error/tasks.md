# Tasks

## 1. Service-layer error mapping

- [x] 1.1 In `Soht2Service.open`, wrap the `ServerConnection.builder()...build()` call in a
  try/catch (broad `catch (Exception e)` per design.md decision 2, scoped to the connect call)
  that logs the failure at warn level and throws
  `ResponseStatusException(HttpStatus.BAD_GATEWAY, "Failed to connect to target <host>:<port>: <cause message>")`
  before `connections.put(...)` runs. Verify: a unit test calling `open` with an unreachable
  target throws `ResponseStatusException` with status 502 and a message naming host:port.
- [x] 1.2 Update `Soht2ServiceTest.testOpen_unreachableTargetFailsWithinConnectTimeout` to expect
  the mapped `ResponseStatusException` (502) instead of the raw `IOException`, and add a case for
  an immediately-refused target (e.g. port 1 on loopback) expecting 502 with the cause message.
  Verify: `mvn -pl soht2-server test -Dtest=Soht2ServiceTest` passes.

## 2. Controller-level behavior

- [x] 2.1 Rewrite `ConnectionControllerTest.open_targetConnectFailure_propagatesSameWay` to assert
  the MockMvc response is 502 with a non-empty error body naming the target, and add a scenario
  for an immediately-refused target expecting the same. Verify:
  `mvn -pl soht2-server test -Dtest=ConnectionControllerTest` passes.

## 3. Integration verification

- [x] 3.1 Run the full `soht2-server` test suite (`mvn -pl soht2-server test`) and confirm it is
  green with no other test asserting the old unmapped behavior.
- [x] 3.2 Re-run the concurrency harness from the perf work (burst of 16 concurrent
  `POST /api/connection` opens against a target with a small accept backlog) and confirm every
  response is either a 200 with `X-SOHT2-Transport` or a 502 with a readable message — no empty
  200s.

## Workflow follow-up

- Archive the change after the project's review requirements are satisfied.
- Consider a follow-up change for client-side retry/backoff on open (out of scope here).
