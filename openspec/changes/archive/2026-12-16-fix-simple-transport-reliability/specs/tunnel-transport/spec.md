# Spec Delta

## MODIFIED Requirements

### Requirement: Simple exchange remains supported
The server SHALL continue to accept the simple single-request exchange with unchanged request
and successful byte-response formats. Target EOF and target I/O failures SHALL terminate the
connection rather than produce an empty successful exchange; an ordinary target-read timeout
SHALL remain an empty successful exchange.

#### Scenario: Earlier client version
- **GIVEN** a client that only uses the simple exchange request
- **WHEN** it opens a connection and exchanges data with the new server
- **THEN** successful data is relayed with the existing request and response formats
- **AND** target EOF or target I/O failure produces HTTP 410, which ends the client's session

#### Scenario: New client with an older server
- **GIVEN** a new client and an older server that supports only the simple exchange
- **WHEN** the client falls back to simple and transfers compressed or uncompressed data
- **THEN** the transfer succeeds without new required headers, fields, or endpoints
- **AND** the older server's missing EOF signaling remains a documented limitation

### Requirement: Byte order is preserved per direction
The transport SHALL deliver bytes in each direction in the order they were produced, without
loss or duplication, while the session is open.

#### Scenario: Large bidirectional transfer
- **GIVEN** a duplex session
- **WHEN** the local application and the target each send several megabytes concurrently
- **THEN** each side receives exactly the bytes the other side sent, in the same order

#### Scenario: Concurrent simple sessions
- **GIVEN** 16 simple sessions on one local listening port, sufficient HTTP pool capacity, and
  distinct deterministic payloads for each session
- **WHEN** each session transfers at least 2 MB in each direction in irregular chunks while
  some sessions are delayed
- **THEN** every session receives exactly its peer's payload in order without loss or duplication
- **AND** no session receives another session's bytes
- **AND** an idle session does not prevent an active session from transferring data

#### Scenario: Simple exchanges remain serial within a session
- **GIVEN** a simple session with an exchange whose HTTP response has not completed
- **WHEN** more local bytes arrive
- **THEN** the client does not start another exchange for that session before the response completes
- **AND** this restriction does not serialize exchanges belonging to other sessions

### Requirement: Transport is selectable on the client
The client SHALL use the duplex transport by default and SHALL use the simple single-request
exchange when `soht2.client.transport` is set to `simple`. Simple polling settings SHALL govern
idle waiting, without imposing the idle backoff on active downloads or on newly available local
input while no HTTP exchange is in flight.

#### Scenario: Simple transport forced
- **GIVEN** `soht2.client.transport` is `simple`
- **WHEN** a local connection is tunneled
- **THEN** all data is exchanged through the simple exchange request
- **AND** the configured poll strategy governs waiting while both directions are idle

#### Scenario: Invalid transport value
- **WHEN** the client starts with `soht2.client.transport` set to an unsupported value
- **THEN** the client fails to start with a configuration error naming the property

## ADDED Requirements

### Requirement: Simple target EOF is terminal after final bytes
On graceful target EOF, the server SHALL return all bytes read before EOF in successful simple
responses, then answer the next exchange that observes EOF with HTTP 410 and close the target
connection. The client SHALL close the local socket when it receives that terminal response.

#### Scenario: Final response spans several exchange buffers
- **GIVEN** a simple session whose target sends a deterministic payload larger than three
  configured read buffers and then closes gracefully
- **WHEN** the client continues exchanging until the target's EOF is observed
- **THEN** the local application receives the complete payload in order before local EOF
- **AND** the server removes the closed connection from its active connections

#### Scenario: Target closes without sending data
- **GIVEN** a simple session with idle disconnection disabled
- **WHEN** the target closes gracefully without sending bytes
- **THEN** the exchange that observes EOF returns HTTP 410 rather than an empty success
- **AND** the local application observes closure instead of waiting indefinitely

#### Scenario: Close-delimited proxy response
- **GIVEN** a simple session to a target sending an HTTP response with neither Content-Length
  nor chunked transfer encoding
- **WHEN** the target writes the response body and closes its connection
- **THEN** the local application receives the whole response and the EOF delimiting its body

### Requirement: Simple target I/O failures terminate the session
A target socket read or write failure other than an ordinary read timeout SHALL close the
server connection and fail the simple exchange with HTTP 410. Failed or partially written
payloads SHALL NOT be reported as successful exchanges or retried by the application transport.

#### Scenario: Target resets during a read
- **GIVEN** a simple session whose target resets its socket
- **WHEN** the server encounters the reset while reading
- **THEN** the exchange returns HTTP 410 and the connection is removed
- **AND** the client closes the local connection

#### Scenario: Target write fails
- **GIVEN** a simple exchange carrying local bytes
- **WHEN** writing or flushing those bytes to the target fails
- **THEN** the exchange fails with HTTP 410 rather than an empty success
- **AND** the session terminates without replaying the payload

#### Scenario: Healthy target has no data
- **GIVEN** a simple session with a healthy target that sends nothing
- **WHEN** the configured target-read timeout elapses
- **THEN** the server returns a successful empty response
- **AND** the session remains available for a later transfer

### Requirement: Simple client failures close locally before remote cleanup
On local EOF, local I/O failure, idle expiration, or a failed simple exchange, the client SHALL
remove the session and close its local socket before waiting for remote cleanup. Failure handling
SHALL NOT depend on exception message text. Once removed, the session SHALL issue no new exchanges
and initiate at most one remote cleanup request.

#### Scenario: Local output fails with a different message
- **GIVEN** a simple session whose local output fails with a socket error other than the
  literal message "Connection reset"
- **WHEN** the client attempts to deliver received bytes
- **THEN** the session terminates instead of continuing exchanges or spinning
- **AND** the failure is reported with its connection identifier and reason

#### Scenario: Remote cleanup is slow
- **GIVEN** a failed simple exchange and a server cleanup request whose response is held
- **WHEN** the client handles the exchange failure
- **THEN** the local application observes socket closure before cleanup completes

#### Scenario: Server already terminated the connection
- **GIVEN** a simple exchange that returns HTTP 410
- **WHEN** the client processes the response
- **THEN** it removes the session and closes the local socket without issuing a redundant DELETE

#### Scenario: Local EOF remains a full session close
- **GIVEN** an open simple session
- **WHEN** the local application closes its sending side
- **THEN** the client closes the session without waiting for the idle timeout
- **AND** independent TCP half-close semantics are not introduced

### Requirement: Active simple downloads avoid the normal local-read delay
After receiving a nonempty simple response, the client SHALL promptly request further data even
when the local application sends nothing, without waiting for the normal configured local-read
timeout or idle poll backoff. Local input and EOF SHALL still be observed during active downloads.

#### Scenario: Consecutive immediate download chunks
- **GIVEN** a loopback HTTP fixture returning 20 consecutive nonempty 8 KB responses immediately,
  a client local-read timeout of 100 ms, sufficient pool capacity, and no local upload data
- **WHEN** the client drains the responses
- **THEN** delivery from the first response through the twentieth completes in less than 1 second
- **AND** all response bytes are delivered in order

#### Scenario: Local input during an active download
- **GIVEN** a simple session receiving consecutive nonempty responses
- **WHEN** local input becomes available between exchanges
- **THEN** the next exchange carries that input without waiting for the download to become idle

#### Scenario: Local EOF during an active download
- **GIVEN** a simple session receiving consecutive nonempty responses
- **WHEN** the local application closes its sending side
- **THEN** the client observes EOF and terminates the session rather than polling indefinitely

### Requirement: Simple idle waiting wakes on local input
When no exchange is in flight, simple idle waiting SHALL end when local input or local EOF
arrives. With neither direction active, the configured poll strategy SHALL continue to limit
polling rather than produce a busy loop.

#### Scenario: Local input arrives at maximum backoff
- **GIVEN** a loopback session waiting at a configured 1 second maximum poll delay, with a
  100 ms local-read timeout and free HTTP pool capacity
- **WHEN** the local application sends bytes during that wait
- **THEN** the next exchange starts within 200 ms of the write instead of waiting out the backoff

#### Scenario: Fully idle session
- **GIVEN** a loopback session using a constant 1 second poll delay with neither peer sending data
- **WHEN** the initial exchange completes and the following 3 seconds elapse
- **THEN** no more than four additional exchanges start

#### Scenario: Idle timeout is shorter than the poll delay
- **GIVEN** an idle simple session with a 200 ms disconnect-on-idle timeout, a 1 second poll
  delay, and immediately completing loopback HTTP responses
- **WHEN** the idle timeout expires
- **THEN** the client closes locally within 200 ms after expiration rather than waiting a full
  poll interval

#### Scenario: One-way data is not idle
- **GIVEN** a simple session with idle disconnection enabled
- **WHEN** either direction continues transferring bytes more frequently than the idle timeout
- **THEN** the client keeps the session open
- **AND** empty successful responses alone do not reset the idle timeout
