# Tasks

## 1. Async history writer

- [x] 1.1 Create the async history writer component (bounded `ArrayBlockingQueue` + single writer thread) with configurable capacity, offer-with-timeout enqueue (drop + warn on overflow), and drain-on-`@PreDestroy` with a bounded drain timeout; verify with unit tests that a produced record is eventually persisted and that overflow drops with a warning without blocking the caller
- [x] 1.2 Wire `Soht2Service.postCloseAction` to enqueue into the writer instead of calling `addHistory` synchronously (skip enqueue when `enable-history: false`); verify with a test that close returns without awaiting persistence and the record lands in the repository
- [x] 1.3 Verify shutdown drain behavior with a test: queued records are persisted before the writer stops, and records remaining after the drain timeout are dropped with a warning

## 2. Log levels and ordering

- [x] 2.1 Demote `Soht2Service.open/get/list/close` per-request logs from INFO to DEBUG and the `addHistory` entity payload log to DEBUG; verify by running the server and confirming no INFO log per request at default levels
- [x] 2.2 Fix `Soht2Service.exchange` so the error log fires only after `SocketException` recovery fails (expected resets log at DEBUG); verify with a test or manual run that an expected reset does not log ERROR
- [x] 2.3 Demote the blanket warning in `Soht2Service.upload` for expected client disconnects to DEBUG (parity with `download`); verify an expected disconnect logs DEBUG, not WARN

## 3. Client identity

- [x] 3.1 Replace `request.getRemoteHost()` with `request.getRemoteAddr()` in `ConnectionController.open` history recording; verify with a test that the history record's client field contains the client IP

## 4. Compression config

- [x] 4.1 Remove `application/octet-stream` from `server.compression.mime-types` in `soht2-server/src/main/resources/application.yaml`; verify the file parses and the server starts, and that tunnel responses still carry the tunnel-negotiated `Content-Encoding`

## 5. Integration and measurement

- [x] 5.1 Run the full server test suite and confirm all tests pass
- [x] 5.2 Measure with `enable-history` on vs off under many concurrent sessions (e.g. wrk/ab-style load through the tunnel) and record the throughput/latency difference
- [x] 5.3 Measure with a larger `read-buffer-size` (e.g. 3.5MB with `max-request-size: 8MB`) for bulk-transfer throughput and record the result
- [x] 5.4 Capture a JFR recording under many concurrent sessions and confirm no blocking hot spots remain in the close path (e.g. no DB or DNS frames on close threads)

## Workflow follow-up

- Decide whether the larger architectural change (per-session read-ahead pump) is needed based on the measurements from group 5.
- Archive the change once implementation and measurements are accepted.