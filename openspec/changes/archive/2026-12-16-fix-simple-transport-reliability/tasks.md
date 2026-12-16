# Tasks

Follow these groups in order. The transport delta defines acceptance; design.md defines the
selected approach. All implementation tasks remain unchecked until applied and verified.

## 1. Correct server simple terminal states

- [x] 1.1 Update `Soht2Service.exchange` to distinguish positive data, ordinary read timeout, and
  EOF under the existing connection locks; return final copied data before terminal HTTP 410 and
  close the connection on EOF. Add service tests for final data spanning more than three buffers,
  empty FIN, a close-delimited HTTP response, and continued usability after a healthy timeout;
  verify them with `:soht2-server:test --tests '*Soht2ServiceTest'`.
- [x] 1.2 Terminate on target read/write/flush I/O failure, recover only ordinary target-read
  timeouts, and recheck open state after locking. Replace the reset-as-empty-success test and
  add deterministic write-failure and lock/close-race cases; verify 410, connection removal,
  low-noise expected-disconnect logging, and unchanged 413/session usability in service tests.
- [x] 1.3 Document simple EOF/failure 410 responses on `ConnectionController.exchange` and add
  controller assertions for 410 with an authorized owner. Run `:soht2-server:test --tests
  '*ConnectionControllerTest'` and verify normal byte/empty success, authorization, payload
  limits, and the non-browser request contract are preserved.
- [x] 1.4 Update README's transport section with terminal behavior, the intentional legacy
  behavior change, server-first rollout, and the old-server EOF limitation. Verify the text
  agrees with the tested endpoint outcomes and does not claim new headers or retry support.

## 2. Make client simple cleanup deterministic

- [x] 2.1 Replace message-dependent simple socket-error recovery with typed local-read timeout
  handling and reuse the close-once cleanup path. Add cases for local EOF, local read/write/flush
  failures with different messages, HTTP 410, and another failed exchange. Verify session removal,
  no subsequent exchanges, no DELETE after 410, and at most one DELETE otherwise with
  `:soht2-client:test --tests '*ConnectionServiceTest' --tests '*Soht2ClientTest'`.
- [x] 2.2 Route service shutdown through the same session-removal gate and close local sockets
  before waiting for remote cleanup. Add held-DELETE and shutdown/loop-race tests proving local
  closure occurs first, sockets unblock, and no duplicate cleanup is sent; run the client service
  tests including existing duplex and listener-restart cases.
- [x] 2.3 Document prompt local cleanup and full-close (not TCP half-close) semantics in
  `doc/tips-client.md`; verify that the documented failure behavior matches the new client tests
  and does not promise to repair EOF signaling on an old server.

## 3. Remove avoidable client polling waits

- [x] 3.1 Replace simple's post-exchange sleep with the adaptive local-read budget from design.md:
  configured initial wait, 1 ms after nonempty responses, and configured wait plus poll delay
  after empty exchanges. Add focused tests for budget transitions, input and EOF during draining,
  positive finite timeout conversion, and unchanged payload bounds; run the client service tests
  and existing poll-strategy tests.
- [x] 3.2 Preserve monotonic traffic-based idle expiry, cap waits by the remaining TTL, and
  reset backoff only on real traffic. Add tests for a TTL shorter than the poll delay, one-way
  traffic keeping a session alive, and empty responses not resetting TTL; verify these with
  the client service tests.
- [x] 3.3 Add a client `SimpleTransportTest` with an ephemeral loopback HTTP fixture exercising
  real `Soht2Client` and `ConnectionService`. Verify 20 immediate 8 KB responses drain in under
  1 second from the first response, local input starts an exchange within 200 ms during a
  1 second backoff, and local EOF interrupts that wait; use latches and bounded cleanup.
- [x] 3.4 Extend the loopback fixture tests to verify no more than four additional exchanges
  in three idle seconds at a constant 1 second poll delay, and local close within 200 ms after
  a 200 ms idle TTL expires with immediate HTTP responses. Run
  `:soht2-client:test --tests '*SimpleTransportTest'` and inspect request counts/timestamps,
  not just elapsed overall test time.
- [x] 3.5 Update README's client configuration comments and `doc/tips-client.md` to explain
  adaptive local-read waiting, input-wakeable idle backoff, remaining server-read/round-trip
  limits, and pool capacity. Verify all property names/defaults against configuration and make
  clear that duplex remains preferred and unchanged.

## 4. Verify concurrency and compatibility across changed paths

- [x] 4.1 Extend the client loopback HTTP fixture to run 16 sessions on one local port with
  sufficient pool capacity, distinct payloads of at least 2 MB per direction, small buffers,
  irregular chunks, and delayed peers. Assert exact byte arrays, isolation, one in-flight POST
  per ID, concurrency across IDs, and complete cleanup with identity and gzip cases.
- [x] 4.2 Add a bounded multi-accept target fixture to server transport tests without changing
  unrelated single-connection EchoServer users. Exercise 16 service connections with distinct
  payloads, delayed peers, and final graceful closes; verify byte order, copied buffers,
  independent progress, and removal of all closed sessions.
- [x] 4.3 Extend client HTTP-boundary tests with real 410 decoding, final response data before
  local EOF, a CONNECT-like opaque byte exchange, and an old-server response lacking duplex
  advertisement. Verify fallback and unchanged compressed/uncompressed wire formats, with
  no application replay after a failed exchange.
- [x] 4.4 Run the focused regression set in one Gradle invocation:
  `./gradlew --no-parallel :soht2-client:test --tests '*ConnectionServiceTest' --tests '*Soht2ClientTest'
  --tests '*SimpleTransportTest' --tests '*PollStrategyTest' :soht2-server:test
  --tests '*Soht2ServiceTest' --tests '*ConnectionControllerTest' --tests '*SimpleTransportTest'
  :soht2-client:spotlessCheck :soht2-server:spotlessCheck`.
  Disable module parallelism because the existing client/server suites both bind port 12345.
  Keep any additional server transport test class named `SimpleTransportTest` so it is selected.
  Verify all delta scenarios are covered and existing duplex tests pass; fix regressions before
  marking complete. Record observed timing/count results in the implementation handoff without
  claiming the deployed Squid issue was reproduced.
