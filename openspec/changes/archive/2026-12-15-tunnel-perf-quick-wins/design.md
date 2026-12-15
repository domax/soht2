# Design

## Context

See proposal.md - Why. The server (`soht2-server`) runs with virtual threads enabled (`spring.threads.virtual.enabled: true`), an H2 file database with a Hikari pool of 5, and Caffeine-based credential caching. On every connection close, `Soht2Service.postCloseAction` synchronously calls `Soht2HistoryService.addHistory` (a `@Transactional` write), and `ConnectionController.open` calls `request.getRemoteHost()` to fill the history client field. The sweeper task also closes idle connections and takes the same synchronous path.

## Goals / Non-Goals

**Goals:**
- Remove synchronous database I/O and hot-path logging from the connection close/sweeper path.
- Keep history best-effort: never let persistence failures or overload affect tunnel behavior.
- Preserve existing behavior when history is disabled (`enable-history: false` skips enqueue entirely).

**Non-Goals:**
- No protocol or client changes; no API contract changes.
- No history retention/cleanup policy.
- No read-ahead/pump redesign (separate future change after measurement).

## Decisions

### 1. Async history writer: bounded queue + single writer thread + drain-on-shutdown

`postCloseAction` will offer the history record to a bounded `ArrayBlockingQueue`; a dedicated writer thread polls the queue and calls `Soht2HistoryService.addHistory`. On `@PreDestroy`, the writer stops accepting work and drains the queue with a bounded timeout (remaining records are dropped and counted in a warning).

Alternatives considered:
- **Spring `@Async`** — rejected: default executors give no explicit shutdown/drain semantics, and ordering/backpressure control would require extra configuration anyway.
- **`@TransactionalEventListener`** — rejected: still couples publication to the close path unless combined with an async executor; same downsides as `@Async` with less control.
- **Unbounded queue** — rejected: a slow/dead database would grow memory without bound on a server with `-Xmx768m`.

Queue sizing is a configuration constant (suggest 1024, tunable via property). Offer-with-timeout semantics: the close path attempts a short bounded offer (e.g. a few milliseconds); if the queue is full or the offer times out, the record is dropped with a warning — the close path must never block indefinitely.

### 2. Log levels and ordering

- `open`/`get`/`list`/`close` per-request INFO logs → DEBUG; per-chunk/high-frequency details → TRACE.
- `addHistory` entity payload log → DEBUG.
- `Soht2Service.exchange`: currently logs ERROR on `onFailure` *before* the `SocketException` recovery path runs; move/condition the log so it fires only when recovery actually fails. Expected connection resets then log at DEBUG.
- `upload`: demote the blanket warning on all failures to DEBUG for expected client disconnects (parity with `download`, which already handles this).

### 3. Client identity: `getRemoteAddr()` over `getRemoteHost()`

`getRemoteHost()` can trigger a reverse DNS lookup. Tomcat's default `enableLookups=false` makes it return the IP anyway, so switching to `getRemoteAddr()` is behavior-neutral today and removes the latent blocking lookup if lookups are ever enabled. Effect: new history rows store the IP (old rows keep hostnames). Accepted per proposal.

### 4. Compression mime-types

Remove `application/octet-stream` from `server.compression.mime-types`. Tunnel payloads already carry their own `Content-Encoding` negotiated by the client/server `Accept-Encoding` logic; letting Tomcat re-compress adds CPU cost with no benefit and can interact badly with the tunnel's encoding headers.

## Risks / Trade-offs

- [Dropped history under overload] → Intentional: history is best-effort; drops are logged with a warning and counted.
- [Shutdown drain timeout loses recent records] → Bounded drain period keeps shutdown predictable; drops logged.
- [History rows change identity semantics (host → IP)] → Documented in proposal; low user impact, and IP is the more reliable identifier.
- [Async writer thread adds a small always-on resource] → One thread, negligible with 768m heap; writer idles on queue poll.

## Migration Plan

Single deployable; no data migration. Rollback = revert the deploy. When `enable-history: false`, the writer component should not consume resources (enqueue is skipped).

## Open Questions

None that affect specs, approach, or tasks. Queue capacity and drain timeout values will be chosen during implementation and exposed as configuration properties.