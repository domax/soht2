# Proposal

## Why

When many concurrent tunnel sessions run against the server, the connection close path performs synchronous history persistence (database write) plus multiple INFO-level log writes, and `request.getRemoteHost()` can trigger a reverse DNS lookup. This couples request/sweeper completion to database and I/O latency, and hot-path logging adds noise on every open/get/list/close and upload event. These are low-risk, high-value throughput improvements that can be measured before any architectural change (e.g. per-session read-ahead pumping) is considered.

## What Changes

- Make history recording asynchronous: connection close enqueues the history record to a bounded queue and a single writer thread persists it; on shutdown the queue is drained before the writer stops. On overflow the record is dropped with a warning (history is best-effort).
- Demote hot-path log statements in `Soht2Service` from INFO to DEBUG/TRACE, and fix the log ordering in `exchange` so the error log fires only after recovery fails (expected resets no longer log ERROR).
- Use the client's network address (`getRemoteAddr()`) instead of `getRemoteHost()` when recording connection history, avoiding a potential blocking reverse DNS lookup; history rows will store the client IP.
- Remove `application/octet-stream` from `server.compression.mime-types` so Tomcat compression does not interact with the tunnel's own `Accept-Encoding`/`Content-Encoding` negotiation.

Out of scope: protocol changes, client-side changes, history retention/cleanup jobs, and the larger per-session read-ahead pump (to be evaluated after measuring this change).

## Capabilities

### New Capabilities

- `connection-history`: durable recording of tunnel connection history — how it is persisted (asynchronously, without blocking the close path) and what it identifies about the client (IP address).

### Modified Capabilities

None. The log-level adjustments, the log-order fix, and the compression mime-type removal are implementation/configuration details with no spec-level behavior change. The new `connection-history` capability covers the durable behavior changes in this proposal.

## Impact

- `soht2-server/src/main/java/.../service/Soht2Service.java` — `postCloseAction` becomes non-blocking enqueue; log level and order fixes in `open`/`get`/`list`/`close`/`exchange`/`upload`.
- `soht2-server/src/main/java/.../service/Soht2HistoryService.java` — `addHistory` entity log demoted; called from the new writer thread.
- New component: bounded async history writer (queue + single writer thread + drain-on-shutdown).
- `soht2-server/src/main/java/.../controller/ConnectionController.java` — `getRemoteHost()` replaced with `getRemoteAddr()` for history rows.
- `soht2-server/src/main/resources/application.yaml` — compression mime-types adjustment.
- Tests covering the async history scenarios.
- No API or protocol changes; no client changes; existing history rows keep host names while new rows store IPs.