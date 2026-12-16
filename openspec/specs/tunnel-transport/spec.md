# tunnel-transport Specification

## Purpose

Defines how tunneled bytes travel between the SOHT2 client and server over HTTP: independent
upload and download lanes, prompt server-driven delivery, retry safety, end-of-stream signaling,
and compatibility with the simple single-request exchange.

## Requirements

### Requirement: Upload does not wait for download
In the duplex transport, the client SHALL send bytes read from a local connection to the server
without waiting for a pending download request of the same session to complete.

#### Scenario: Upload while a download is held
- **GIVEN** a duplex session whose download request is being held by the server because the
  target has sent nothing
- **WHEN** the local application writes data to the local connection
- **THEN** the data reaches the target before the held download request completes

### Requirement: Target data is delivered without client polling delay
In the duplex transport, the server SHALL respond to a pending download request as soon as target
data is available, rather than waiting for a client poll interval.

#### Scenario: Server-initiated data after an idle period
- **GIVEN** a duplex session that has been idle for longer than the client's maximum poll delay
- **WHEN** the target sends data
- **THEN** the data is written to the local connection within 100 ms plus one network round trip,
  independent of the poll strategy settings

### Requirement: Idle download requests are bounded
The server SHALL complete a held download request with an empty successful response once
`soht2.server.download-hold-timeout` (default 25 s) elapses without target data, and the client
SHALL then issue the next download request.

#### Scenario: Hold timeout with no data
- **GIVEN** a duplex session whose target sends nothing
- **WHEN** a download request has been held for `download-hold-timeout`
- **THEN** the server responds successfully with an empty body
- **AND** the session stays open and the client issues a new download request

#### Scenario: Custom hold timeout
- **GIVEN** `soht2.server.download-hold-timeout` is set to 5 s
- **WHEN** a download request is held with no target data
- **THEN** the server responds with an empty body after about 5 s

### Requirement: Hold timeout is validated
The server SHALL fail to start when `soht2.server.download-hold-timeout` is zero or negative.

#### Scenario: Non-positive hold timeout
- **WHEN** the server starts with `soht2.server.download-hold-timeout` set to `PT0S`
- **THEN** startup fails with a configuration error naming the property

### Requirement: Idle timeout counts traffic in both lanes
In the duplex transport, the client SHALL apply `disconnect-on-idle-timeout` to a session only
when neither its upload lane nor its download lane has carried data for that duration; empty
download responses SHALL NOT count as traffic.

#### Scenario: One-way download keeps the session alive
- **GIVEN** `disconnect-on-idle-timeout` is 1 minute
- **WHEN** the target streams data to the client for 5 minutes while the local application sends
  nothing
- **THEN** the session stays open

#### Scenario: No traffic in either lane
- **GIVEN** `disconnect-on-idle-timeout` is 1 minute
- **WHEN** neither side sends any data for 1 minute, while download requests keep returning empty
- **THEN** the client closes the session and the local connection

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

### Requirement: Retried requests are idempotent
The server SHALL treat a repeated upload or download request carrying the same sequence number as
the previous request of that lane as a retry: an upload retry SHALL NOT write data to the target
again, and a download retry SHALL replay the original result exactly (the same bytes, or an empty
response if the original was empty) without reading new data from the target. The client SHALL
use the next sequence number for every new download request, including after an empty response.

#### Scenario: Download response lost in transit
- **GIVEN** the server answered download request number N with some bytes
- **WHEN** the client does not receive the response and repeats download request number N
- **THEN** the server returns the same bytes again
- **AND** no target bytes are lost or duplicated

#### Scenario: Empty download retried after new data arrives
- **GIVEN** the server answered download request number N with an empty response
- **AND** the target has since sent new bytes
- **WHEN** the client repeats download request number N
- **THEN** the server returns an empty response again
- **AND** the new bytes are returned only for download request number N+1

#### Scenario: Next long poll after an empty response
- **GIVEN** the client received an empty response for download request number N
- **WHEN** the client issues its next download request
- **THEN** that request carries sequence number N+1

#### Scenario: Upload retried after a timeout
- **GIVEN** the server applied upload request number N
- **WHEN** the client repeats upload request number N with the same body
- **THEN** the server acknowledges it without writing the bytes to the target a second time

#### Scenario: Out-of-order sequence
- **WHEN** a request arrives whose sequence number is neither the previous nor the next expected
  number for its lane
- **THEN** the server rejects it with HTTP 409 and the session is closed

### Requirement: Target end-of-stream is signaled
When the target closes its connection, the server SHALL deliver any remaining target bytes and
then answer the next download request with an end-of-stream response, and the client SHALL close
the local connection on receiving it.

#### Scenario: Target closes after sending data
- **GIVEN** a duplex session
- **WHEN** the target sends final data and closes its connection
- **THEN** the local application receives all final data
- **AND** the local connection is then closed by the client

### Requirement: Duplex endpoints enforce connection ownership
The server SHALL apply to the upload and download requests the same authentication and
connection-owner authorization as the simple exchange request.

#### Scenario: Another user's connection
- **GIVEN** a duplex session opened by user A
- **WHEN** user B sends an upload or download request for that session
- **THEN** the server responds with HTTP 403 and no data is read from or written to the target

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

### Requirement: Client falls back to simple for older servers
When the duplex transport is selected and the server does not support the duplex requests, the
client SHALL tunnel the session with the simple exchange instead, without losing data or closing
the local connection.

#### Scenario: Server without duplex support
- **GIVEN** the client uses the default duplex transport
- **AND** the server only supports the simple exchange request
- **WHEN** a local connection is tunneled
- **THEN** data is exchanged successfully through the simple exchange request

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

### Requirement: Tunnel payload size is bounded
The server SHALL reject an upload or simple exchange request with HTTP 413 when its body is larger
than `soht2.server.max-request-size` (default 4 MB), and SHALL NOT write any of its data to the
target.

#### Scenario: Oversized upload body
- **GIVEN** `soht2.server.max-request-size` is 1 MB
- **WHEN** a client sends an upload request with a 2 MB body
- **THEN** the server responds with HTTP 413
- **AND** no bytes from that request are written to the target

#### Scenario: Body within the limit
- **GIVEN** the default `soht2.server.max-request-size`
- **WHEN** a client sends an upload request with a 1 MB body
- **THEN** the data is written to the target as before

### Requirement: Decompressed payload size is bounded
The server SHALL reject an upload or simple exchange request with HTTP 413 when its compressed
body would decompress to more than `soht2.server.max-request-size`, and SHALL stop decompressing
once the limit is exceeded.

#### Scenario: Compression bomb
- **GIVEN** the default `soht2.server.max-request-size`
- **WHEN** a client sends a 100 KB gzip-encoded upload that would decompress to 100 MB
- **THEN** the server responds with HTTP 413
- **AND** no bytes from that request are written to the target

### Requirement: Rejected oversized requests keep the session usable
A request rejected for size SHALL NOT close the connection or advance the lane's sequence number,
so the client may send smaller data with the same sequence number.

#### Scenario: Retry after rejection
- **GIVEN** an upload request with sequence number N was rejected with HTTP 413
- **WHEN** the client sends an upload request with sequence number N and a body within the limit
- **THEN** the server writes the data to the target and acknowledges the request

### Requirement: Payload limit is validated
The server SHALL fail to start when `soht2.server.max-request-size` is zero or negative.

#### Scenario: Non-positive limit
- **WHEN** the server starts with `soht2.server.max-request-size` set to `0B`
- **THEN** startup fails with a configuration error naming the property

### Requirement: Target connect is bounded
The server SHALL abort a target connection attempt that does not complete within
`soht2.server.target-connect-timeout` (default `PT10S`). When a target connection attempt fails -
by timeout or by an immediate failure such as a refused or reset connection - the server SHALL
answer the open request with HTTP 502 (Bad Gateway) and a human-readable message, and SHALL NOT
answer a failed open with a success status or an empty body.

#### Scenario: Unreachable target
- **GIVEN** `soht2.server.target-connect-timeout` is `PT2S`
- **AND** an allowed target address that silently drops connection attempts
- **WHEN** a client opens a tunnel to that target
- **THEN** the server answers the open request with 502 within about 2 s
- **AND** no connection is registered for it

#### Scenario: Refused target
- **GIVEN** an allowed target address that actively refuses or resets connections
- **WHEN** a client opens a tunnel to that target
- **THEN** the server answers the open request with 502 and a message naming the failure
- **AND** no connection is registered for it

#### Scenario: Reachable target
- **GIVEN** the default target connect timeout
- **WHEN** a client opens a tunnel to a listening target
- **THEN** the connection opens as before

### Requirement: Held downloads keep the connection alive
The server SHALL NOT close a connection as abandoned while a download request for it is being
held. A held download SHALL still return within `soht2.server.download-hold-timeout` when the
target sends no data.

#### Scenario: Hold longer than the abandoned check interval
- **GIVEN** a duplex connection whose target sends nothing
- **AND** the client keeps re-issuing download requests as each hold expires
- **WHEN** more than the server's abandoned-connection timeout passes
- **THEN** the connection is still open

#### Scenario: Hold expires without data
- **GIVEN** `soht2.server.download-hold-timeout` is `PT2S`
- **WHEN** a download request is issued and the target sends nothing
- **THEN** the server answers with an empty payload after about 2 s

#### Scenario: Data arrives during a hold
- **GIVEN** a download request is being held
- **WHEN** the target sends bytes
- **THEN** the server answers the held request with those bytes without waiting for the hold to
  expire

### Requirement: Available bytes are coalesced
After reading at least one byte from a socket for a payload, server and client SHALL include in
the same payload any further bytes already available without blocking, up to `read-buffer-size`.

#### Scenario: Burst from target
- **GIVEN** the target writes 3 chunks of 10 KB in quick succession before the server reads
- **WHEN** the server answers a download request
- **THEN** the payload contains all 30 KB in order

#### Scenario: Buffer limit respected
- **GIVEN** `read-buffer-size` is 64 KB and 200 KB are available on the socket
- **WHEN** a payload is produced
- **THEN** it contains at most 64 KB and the rest follows in later payloads, in order

### Requirement: Tunnel sockets disable Nagle's algorithm
The server SHALL enable `TCP_NODELAY` on target sockets, and the client SHALL enable it on accepted
local sockets.

#### Scenario: Interactive keystroke
- **GIVEN** an open tunnel to an interactive service
- **WHEN** the local application writes a single byte
- **THEN** the socket carrying it has `TCP_NODELAY` enabled on both tunnel ends

### Requirement: Duplex upload idle waiting is cheap
The client duplex upload loop SHALL NOT wake more often than once per second while the local
application sends nothing. It SHALL still enforce the idle timeout and forward local data as soon
as it arrives.

#### Scenario: Idle duplex session
- **GIVEN** an open duplex session with no local traffic
- **WHEN** 5 s pass
- **THEN** the upload loop has woken at most about 5 times

#### Scenario: Local data during idle wait
- **GIVEN** the upload loop is waiting on an idle local socket
- **WHEN** the local application writes bytes
- **THEN** the bytes are uploaded without waiting for the wake interval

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
