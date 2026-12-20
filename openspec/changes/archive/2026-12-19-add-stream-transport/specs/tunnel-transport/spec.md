# Spec Delta

## ADDED Requirements

### Requirement: Stream transport carries both directions over one WebSocket
In the stream transport, after opening a connection the client SHALL upgrade to a single WebSocket
for that connection and SHALL exchange all tunnel bytes in both directions as binary messages over
it, sending each direction as soon as data is available without waiting for the other direction.

#### Scenario: Concurrent bidirectional transfer
- **GIVEN** a stream session
- **WHEN** the local application and the target each send several megabytes concurrently
- **THEN** each side receives exactly the bytes the other side sent, in the same order, without
  loss or duplication

#### Scenario: Server-initiated data after an idle period
- **GIVEN** a stream session that has been idle for longer than `download-hold-timeout`
- **WHEN** the target sends data
- **THEN** the data is written to the local connection within 100 ms plus one network round trip
- **AND** no HTTP request other than the initial open and WebSocket upgrade was issued for the
  session

#### Scenario: One connection per session
- **GIVEN** a stream session that is transferring data in both directions
- **WHEN** the client's connections to the server are inspected
- **THEN** the session uses exactly one network connection to the server

### Requirement: Stream upgrade enforces authentication and connection ownership
The server SHALL accept a stream WebSocket upgrade only with valid tunnel client credentials and
only from the owner of the connection, using the same non-browser client contract as other tunnel
requests, and SHALL reject any other upgrade without reading from or writing to the target.

#### Scenario: Missing credentials
- **WHEN** a WebSocket upgrade for an open connection is sent without credentials
- **THEN** the server responds with HTTP 401 and does not switch protocols

#### Scenario: Another user's connection
- **GIVEN** a connection opened by user A
- **WHEN** user B requests a stream upgrade for that connection
- **THEN** the server responds with HTTP 403 and no data is read from or written to the target

#### Scenario: Unknown or closed connection
- **WHEN** a stream upgrade is requested for a connection that does not exist or is closed
- **THEN** the server rejects the upgrade without switching protocols

### Requirement: A connection uses one transport
Once a stream WebSocket is attached to a connection, the server SHALL reject further stream
upgrades and any simple exchange, upload, or download request for that connection with HTTP 409.
The server SHALL reject a stream upgrade with HTTP 409 for a connection that has already carried a
simple exchange, upload, or download request.

#### Scenario: Duplex request on a stream connection
- **GIVEN** a connection with an attached stream WebSocket
- **WHEN** an upload or download request is sent for it
- **THEN** the server responds with HTTP 409 and the stream session continues unaffected

#### Scenario: Second upgrade
- **GIVEN** a connection with an attached stream WebSocket
- **WHEN** another stream upgrade is requested for it
- **THEN** the server rejects the upgrade with HTTP 409

#### Scenario: Upgrade after duplex use
- **GIVEN** a connection that has already answered a download request
- **WHEN** a stream upgrade is requested for it
- **THEN** the server rejects the upgrade with HTTP 409

### Requirement: Stream target end-of-stream is signaled
When the target closes its connection, the server SHALL deliver all remaining target bytes over
the WebSocket, then close the WebSocket with a normal close signaling end-of-stream and close the
connection. The client SHALL then close the local connection.

#### Scenario: Target closes after sending data
- **GIVEN** a stream session
- **WHEN** the target sends final data and closes its connection
- **THEN** the local application receives all final data
- **AND** the local connection is then closed by the client
- **AND** the server no longer lists the connection as active

### Requirement: Local end-of-stream closes the stream session
When the local application closes its connection, the client SHALL close the WebSocket normally
after sending any bytes read before EOF, and the server SHALL write those bytes to the target and
then close the target connection.

#### Scenario: Local application closes after sending data
- **GIVEN** a stream session
- **WHEN** the local application sends final data and closes its connection
- **THEN** the target receives all final data
- **AND** the server closes the target connection and no longer lists the connection as active

### Requirement: Stream failures end the session without resume
A target I/O failure, a local I/O failure, or a lost WebSocket SHALL end the stream session: the
server SHALL close the target connection and the client SHALL close the local connection. Neither
side SHALL resume the session or replay bytes on a new WebSocket.

#### Scenario: Target resets
- **GIVEN** a stream session whose target resets its socket
- **WHEN** the server encounters the reset
- **THEN** the server closes the WebSocket with an error close and removes the connection
- **AND** the client closes the local connection

#### Scenario: WebSocket lost in transit
- **GIVEN** a stream session
- **WHEN** the network connection carrying its WebSocket is dropped without a close handshake
- **THEN** the client closes the local connection
- **AND** the server closes the target connection no later than its abandoned-connection timeout

### Requirement: Stream downloads are flow-controlled by the client
In the stream transport, the server SHALL send target bytes only within a receive window granted
by the client, sized by `soht2.client.stream.receive-window`. The client SHALL grant more window
only after writing received bytes to the local connection.

#### Scenario: Slow local reader
- **GIVEN** `soht2.client.stream.receive-window` is 1 MB
- **AND** a local application that stops reading from its connection
- **WHEN** the target sends 50 MB
- **THEN** the client holds at most 1 MB of undelivered target data for that session
- **AND** when the local application resumes reading, it receives all 50 MB in order

#### Scenario: Other sessions unaffected
- **GIVEN** two stream sessions, one whose local application stops reading
- **WHEN** both targets send data
- **THEN** the other session keeps delivering data to its local application

### Requirement: Stream sessions are kept alive
The client SHALL send a WebSocket ping on an idle stream session at least every
`soht2.client.stream.ping-interval` (default 20 s). The client SHALL end the session when no pong
or other message arrives within two ping intervals.

#### Scenario: Idle session through a proxy with an idle limit
- **GIVEN** a stream session through a proxy that drops connections idle for 60 s
- **AND** the default ping interval
- **WHEN** neither side sends data for 5 minutes
- **THEN** the session stays open

#### Scenario: Unresponsive server
- **GIVEN** a stream session whose server stops answering without closing the network connection
- **WHEN** two ping intervals pass without any message from the server
- **THEN** the client closes the session and the local connection

### Requirement: Stream idle timeout counts data only
In the stream transport, the client SHALL apply `disconnect-on-idle-timeout` only when neither
direction has carried tunnel bytes for that duration; pings, pongs, and flow-control messages
SHALL NOT count as traffic.

#### Scenario: One-way download keeps the session alive
- **GIVEN** `disconnect-on-idle-timeout` is 1 minute
- **WHEN** the target streams data to the client for 5 minutes while the local application sends
  nothing
- **THEN** the session stays open

#### Scenario: Only keepalive traffic
- **GIVEN** `disconnect-on-idle-timeout` is 1 minute
- **WHEN** neither side sends tunnel bytes for 1 minute while pings continue
- **THEN** the client closes the session and the local connection

### Requirement: Stream messages are size-bounded
The server SHALL end a stream session with an error close, without writing that message's data to
the target, when a client message or its decompressed content exceeds
`soht2.server.max-request-size`. The client SHALL NOT send a message whose uncompressed content
exceeds `soht2.client.read-buffer-size`.

#### Scenario: Oversized message
- **GIVEN** `soht2.server.max-request-size` is 1 MB
- **WHEN** a client sends a 2 MB stream message
- **THEN** the server closes the WebSocket with an error close
- **AND** no bytes from that message are written to the target

#### Scenario: Compression bomb
- **GIVEN** the default `soht2.server.max-request-size`
- **WHEN** a client sends a 100 KB gzip-compressed stream message that would decompress to 100 MB
- **THEN** the server stops decompressing, closes the WebSocket with an error close
- **AND** no bytes from that message are written to the target

### Requirement: Stream uploads honor connection compression
In the stream transport, the client SHALL compress a message to the server with its connection
entry's `compression.type` when the message is at least `compression.min-request-size`, and SHALL
send smaller messages uncompressed. The server SHALL write the original bytes to the target.

#### Scenario: Message at or above the threshold
- **GIVEN** an entry with `compression.type: gzip` and `compression.min-request-size: 2KB`
- **WHEN** the local application sends 4 KB in one read
- **THEN** the stream message is gzip-compressed
- **AND** the target receives exactly the original 4 KB

#### Scenario: Message below the threshold
- **GIVEN** an entry with `compression.type: gzip` and `compression.min-request-size: 2KB`
- **WHEN** the local application sends 1 KB in one read
- **THEN** the stream message is sent uncompressed

### Requirement: Stream sessions are not abandoned while alive
The server SHALL NOT close a connection with an attached stream WebSocket as abandoned while it
receives any message, including pings, from the client within `abandoned-connections.timeout`.
It SHALL close the connection when no message arrives for that duration.

#### Scenario: Idle but alive stream
- **GIVEN** a stream session with no tunnel data for longer than the abandoned-connection timeout
- **AND** the client keeps sending pings
- **WHEN** the abandoned-connection check runs
- **THEN** the connection stays open

#### Scenario: Silent client
- **GIVEN** a stream session whose client stops sending any messages without closing
- **WHEN** the abandoned-connection timeout passes
- **THEN** the server closes the WebSocket and the target connection

### Requirement: Supported transports are advertised in one header
The server SHALL list its supported transports in the `X-SOHT2-Transports` response header of a
successful open and SHALL NOT send the legacy `X-SOHT2-Transport` header.

#### Scenario: New server open response
- **WHEN** a client opens a connection on a server that supports `stream`
- **THEN** the open response carries `X-SOHT2-Transports` listing `simple`, `duplex`, and `stream`
- **AND** the open response carries no `X-SOHT2-Transport` header

#### Scenario: Earlier client
- **GIVEN** a client version that detects duplex only through `X-SOHT2-Transport`
- **WHEN** it opens a connection on the new server
- **THEN** it tunnels the session with the simple exchange

### Requirement: Client falls back from stream on the same connection
When `stream` is selected and the server does not advertise it, or the WebSocket upgrade fails or
does not complete within `soht2.client.stream.handshake-timeout`, the client SHALL tunnel the same
opened connection with duplex, or with simple when duplex is not advertised, without reconnecting
to the target or closing the local connection. It SHALL log the first fallback as a warning.

#### Scenario: Server without stream support
- **GIVEN** `soht2.client.transport` is `stream`
- **AND** a server that advertises only duplex
- **WHEN** a local connection is tunneled
- **THEN** data is exchanged through duplex requests on the connection opened for that session

#### Scenario: Proxy blocks the upgrade
- **GIVEN** `soht2.client.transport` is `stream`
- **AND** a proxy that rejects WebSocket upgrades
- **WHEN** a local connection is tunneled
- **THEN** the session continues with duplex on the same connection
- **AND** the target observes a single connection for the session

#### Scenario: Upgrade hangs
- **GIVEN** `soht2.client.stream.handshake-timeout` is 2 s
- **AND** an upgrade request that receives no response
- **WHEN** 2 s pass
- **THEN** the client abandons the upgrade and continues the session with duplex

### Requirement: Stream settings are validated
The client SHALL fail to start with a configuration error naming the property when
`soht2.client.stream.ping-interval`, `soht2.client.stream.handshake-timeout`, or
`soht2.client.stream.receive-window` is zero or negative.

#### Scenario: Non-positive ping interval
- **WHEN** the client starts with `soht2.client.stream.ping-interval` set to `PT0S`
- **THEN** startup fails with a configuration error naming the property

## MODIFIED Requirements

### Requirement: Transport is selectable on the client
The client SHALL use the duplex transport by default, SHALL use the simple single-request
exchange when `soht2.client.transport` is set to `simple`, and SHALL use the stream transport
when it is set to `stream`. Simple polling settings SHALL govern idle waiting, without imposing
the idle backoff on active downloads or on newly available local input while no HTTP exchange is
in flight.

#### Scenario: Simple transport forced
- **GIVEN** `soht2.client.transport` is `simple`
- **WHEN** a local connection is tunneled
- **THEN** all data is exchanged through the simple exchange request
- **AND** the configured poll strategy governs waiting while both directions are idle

#### Scenario: Stream transport selected
- **GIVEN** `soht2.client.transport` is `stream`
- **AND** a server that supports the stream transport
- **WHEN** a local connection is tunneled
- **THEN** all data is exchanged over the connection's WebSocket
- **AND** no simple exchange, upload, or download request is issued for the session

#### Scenario: Default transport unchanged
- **GIVEN** `soht2.client.transport` is not set
- **WHEN** a local connection is tunneled on a server that supports `stream`
- **THEN** the session uses the duplex transport

#### Scenario: Invalid transport value
- **WHEN** the client starts with `soht2.client.transport` set to an unsupported value
- **THEN** the client fails to start with a configuration error naming the property

### Requirement: Client falls back to simple for older servers
The client SHALL use the duplex transport only when the open response's `X-SOHT2-Transports`
header lists `duplex` (case-insensitive); otherwise it SHALL tunnel the session with the simple
exchange instead, without losing data or closing the local connection.

#### Scenario: Server without duplex support
- **GIVEN** the client uses the default duplex transport
- **AND** the server only supports the simple exchange request
- **WHEN** a local connection is tunneled
- **THEN** data is exchanged successfully through the simple exchange request

#### Scenario: Older server with only the legacy header
- **GIVEN** the client uses the default duplex transport
- **AND** an older server whose open response carries `X-SOHT2-Transport: duplex` but no
  `X-SOHT2-Transports`
- **WHEN** a local connection is tunneled
- **THEN** data is exchanged through the simple exchange request

#### Scenario: Mixed-case advertisement
- **GIVEN** an open response with `X-SOHT2-Transports: Simple, DUPLEX`
- **WHEN** the client opens a connection
- **THEN** it tunnels the session with duplex
