# Design

## Context

See proposal.md — Why. The failure chain today (all verified in code):

1. `ServerConnection`'s builder connects to the target inside vavr `Try.of(...).get()`, which
   sneakily throws checked `IOException` subclasses (`ConnectException`,
   `SocketTimeoutException`, `UnknownHostException`, ...) because the constructor declares none.
2. `Soht2Service.open` calls the builder without catching anything.
3. `ConnectionController.open` is wrapped by a security CGLIB proxy, so the undeclared checked
   exception surfaces as `java.lang.reflect.UndeclaredThrowableException`.
4. No `@ControllerAdvice` / `@ExceptionHandler` exists, so the servlet container answers with an
   unmapped failure (observed as HTTP 200 with an empty body under backlog-overflow bursts; a
   plain 500 for single refused connections).

Constraint: `application.yaml` already sets `spring.web.error.include-message: always`, so a
`ResponseStatusException` with a message produces a readable error body.

## Goals / Non-Goals

- Goal: a failed target connect on the open path always yields a defined HTTP error (502) with a
  readable message; no unmapped exception type reaches MVC.
- Non-goal: changing target-failure behavior during data exchange (stays 410 Gone via
  `Soht2Service.targetFailure`).
- Non-goal: a global exception-handling layer for all endpoints; client-side retry/backoff.

## Decisions

### 1. Map open-path connect failures to 502 Bad Gateway

- **Why 502**: it is the standard status for "upstream connection failed" and matches the
  observable contract (the client's `RestClient.retrieve()` then throws a clean error instead of
  failing on a null body).
- Alternative — reuse 410 Gone like `targetFailure()`: rejected. 410 means "this connection
  existed and is gone"; on the open path the connection was never established, and the old spec
  clause was ambiguous enough that the implementation simply never honored it.
- Alternative — let it fall through to 500: rejected. 500 implies a server bug; a refused target
  is an expected, client-visible condition.

### 2. Catch at the service layer, scoped to the connect call

- Wrap the `ServerConnection.builder()...build()` call in `Soht2Service.open` with a try/catch
  that converts the failure into `ResponseStatusException(HttpStatus.BAD_GATEWAY, message)`.
- **Why a broad `catch (Exception e)`**: the thrown checked exceptions are sneak-thrown by vavr,
  so javac's "exception is never thrown" check does not allow `catch (IOException e)` around the
  builder call. Catching `Exception` compiles; the catch is deliberately narrowed to the single
  connect call (not the whole method) and logs the original exception at warn level, so unrelated
  bugs in the surrounding code are not masked.
- Alternatives considered:
  - Refactor `ServerConnection`'s constructor/builder to declare `throws IOException` and catch
    typed: cleaner typing, but a wider change touching the builder API and its other callers —
    out of proportion for this fix.
  - Global `@ControllerAdvice`: would change error semantics for every endpoint; broader blast
    radius than this change's scope.

### 3. Message content

- Include the target host:port and the underlying cause message, e.g.
  `Failed to connect to target <host>:<port>: <cause message>`. Delivered to the client thanks to
  `include-message: always`. No stack traces are exposed (existing
  `include-stacktrace: never` setting).

### 4. No connection is registered on failure

- The catch must run before `connections.put(...)`, so a failed open leaves the pool untouched
  (the spec's "no connection is registered for it" scenario).

## Risks / Trade-offs

- [Broad catch could mask a non-IO bug in the connect path] → catch is scoped to the single
  builder call and logs the full exception at warn level.
- [Root cause of failures under load (target accept-backlog overflow) is not fixed] → the error
  is now explicit and fast-failing; backlog/OS tuning and client retry remain possible follow-ups.
- [Clients that previously "worked" by retrying on the ambiguous response] → none observed; the
  client already fails on the empty body, and a clean 502 is strictly more informative.

## Migration Plan

None required — only failure-path responses change; the success path and stored data are
untouched. Rollback is a revert of the service-layer catch.
