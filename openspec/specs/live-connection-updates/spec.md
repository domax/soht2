# live-connection-updates Specification

## Purpose

Provide server-pushed WebSocket change signals so the Connections screen can update pro-actively
when the authorized set of active connections changes, instead of relying solely on polling.

## Requirements

### Requirement: Change-signal WebSocket endpoint

The server SHALL expose a WebSocket endpoint that authenticated browsers can subscribe to in
order to receive active-connection change signals. Each signal SHALL be a lightweight
notification that the authorized connection set or its displayed transfer totals changed;
signals SHALL NOT contain connection records, credentials, or other sensitive data. The endpoint
SHALL be usable from the UI's origin and SHALL integrate with the existing authentication model.

#### Scenario: Subscriber receives a signal
- **GIVEN** an authenticated browser subscribed to the change-signal endpoint
- **WHEN** a connection is opened or closed within the subscriber's authorized scope
- **THEN** the subscriber receives a change signal over the open WebSocket
- **AND** the signal contains no connection records or credentials

#### Scenario: Unauthenticated subscription is rejected
- **GIVEN** a caller without a valid ticket
- **WHEN** attempting to open the change-signal WebSocket
- **THEN** the server rejects the handshake without delivering any signals

#### Scenario: Transfer signals retain the existing wire format
- **GIVEN** an authenticated subscriber and an eligible visible transfer change
- **WHEN** the transfer signal is emitted
- **THEN** its payload is `{"type":"connections-changed"}`
- **AND** it contains no connection identifier, owner, or byte counters

### Requirement: Handshake authentication uses short-lived single-use tickets

The server SHALL provide an authenticated endpoint that issues a short-lived, single-use ticket
for WebSocket handshake authentication. A ticket SHALL be consumable at most once, SHALL expire
after a short time-to-live, and SHALL NOT expose the user's Basic credentials. The WebSocket
handshake SHALL be accepted only with a valid, unexpired, unconsumed ticket belonging to the
requesting principal.

#### Scenario: Ticket issue and consumption
- **GIVEN** an authenticated user
- **WHEN** the user requests a ticket and then opens the WebSocket with that ticket
- **THEN** the handshake succeeds and the ticket is consumed

#### Scenario: Ticket reuse is rejected
- **GIVEN** a ticket that has already been consumed or has expired
- **WHEN** a WebSocket handshake presents it
- **THEN** the server rejects the handshake

#### Scenario: Ticket issue requires authentication
- **GIVEN** a caller without authentication
- **WHEN** requesting a ticket
- **THEN** the server returns an authentication error without issuing a ticket

### Requirement: Change signals are scoped to the subscriber's authorization

The server SHALL deliver change signals only for connections within the subscriber's authorized
scope: administrators SHALL receive signals for any connection change, and regular users SHALL
receive signals only for changes to their own connections. This scope SHALL apply equally to
opening, closing, and transfer signals.

#### Scenario: Regular user is not notified of another user's changes
- **GIVEN** a regular user subscribed to change signals
- **WHEN** a different user opens or closes a connection
- **THEN** the subscribed user receives no signal

#### Scenario: Administrator is notified of any change
- **GIVEN** an administrator subscribed to change signals
- **WHEN** any user opens or closes a connection
- **THEN** the administrator receives a signal

#### Scenario: Transfer notifications are scoped
- **GIVEN** subscribers for connection owner Alice, unrelated regular user Bob, and an administrator
- **WHEN** Alice's connection emits an eligible transfer signal
- **THEN** Alice and the administrator receive the signal
- **AND** Bob does not

### Requirement: Connections screen offers a live refresh mode

The Connections screen SHALL offer three refresh modes: manual, automatic, and live. Live mode
SHALL refresh the connections table in response to WebSocket change signals. When a WebSocket
connection can be established, live mode SHALL be engaged as the default. When the WebSocket
cannot be established or fails, the live option SHALL be disabled, the screen SHALL fall back to
manual mode, and existing manual and automatic refresh SHALL remain available.

#### Scenario: Live mode is the default when available
- **GIVEN** the Connections screen loads and a WebSocket connection can be established
- **WHEN** the screen finishes initializing
- **THEN** live mode is selected and the table updates from change signals

#### Scenario: Fallback when WebSocket is unavailable
- **GIVEN** the WebSocket cannot be established (for example, the server rejects the handshake
  or the connection fails)
- **WHEN** the screen initializes or the connection fails
- **THEN** the live option is disabled, manual mode is selected, and manual and automatic
  refresh continue to work as before

#### Scenario: Mode selection persists across tab switches
- **GIVEN** the user has selected a refresh mode
- **WHEN** the user switches to another tab and back to Connections in the same page session
- **THEN** the selected refresh mode is restored, subject to availability

### Requirement: Established live WebSocket is re-established after a server-initiated close

Once a live WebSocket has been established and is subsequently closed by the server side or the
network (for example, a reverse-proxy idle timeout), the UI SHALL attempt to re-establish it
immediately with a fresh ticket, and if that attempt fails, SHALL retry once after a 5-second
delay before the final fallback to manual mode. An intentional client-side close SHALL NOT
trigger reconnection.

#### Scenario: Server-side close is reconnected immediately
- **GIVEN** live mode is active over an established WebSocket
- **WHEN** the server side (or an intermediate proxy) closes the WebSocket
- **THEN** the UI immediately attempts to re-establish the connection with a fresh ticket
- **AND** if the reconnection succeeds, live mode continues and signal delivery resumes

#### Scenario: Failed immediate reconnection is retried once after 5 seconds
- **GIVEN** live mode was active and the established WebSocket was closed
- **WHEN** the immediate reconnection attempt fails
- **THEN** the UI makes one further reconnection attempt after a 5-second delay

#### Scenario: Final failure falls back to manual
- **GIVEN** an established WebSocket was closed and both the immediate reconnection attempt
  and the delayed retry have failed
- **WHEN** the retry fails
- **THEN** the live option is disabled, manual mode is selected, and manual and automatic
  refresh continue to work as before

#### Scenario: Intentional close does not reconnect
- **GIVEN** an established WebSocket is closed intentionally by the client
  (for example, the screen is unmounted)
- **WHEN** the close completes
- **THEN** no reconnection attempt is made

#### Scenario: Connection that never opened does not retry
- **GIVEN** the initial WebSocket connection fails before ever opening
- **WHEN** the failure is reported
- **THEN** the screen falls back to manual mode without any reconnection attempts

### Requirement: Live updates pause while the screen or controls are in use

The Connections screen SHALL pause live updates while the Connections screen is inactive (its
tab is not shown), while the user interacts with grid controls (open menus, filter editing,
sorting, or paging), and SHALL resume updates when those conditions clear. Pausing SHALL NOT
close the WebSocket or disable the live mode. Signals received during a pause SHALL leave one
pending refresh that runs after resumption without requiring a new signal.

#### Scenario: Inactive tab pauses updates
- **GIVEN** live mode is active and the user switches to another tab
- **WHEN** a change signal arrives while the Connections screen is inactive
- **THEN** no table refresh occurs until the Connections screen becomes active again

#### Scenario: Control interaction pauses updates
- **GIVEN** live mode is active and the user opens a grid menu or begins editing a filter
- **WHEN** a change signal arrives during the interaction
- **THEN** the table is not refreshed until the interaction completes

#### Scenario: Last transfer signal arrives while paused
- **GIVEN** live mode is paused for a grid interaction
- **WHEN** a transfer signal arrives, traffic stops, and the interaction then finishes
- **THEN** one coalesced refresh runs with the current query without needing another signal

### Requirement: Live refreshes are coalesced to a reasonable frequency

The Connections screen SHALL coalesce bursts of change signals so the connections table is not
refreshed on every individual signal. Consecutive signals arriving within a short coalescing
window SHALL result in at most one table refresh, and the refresh SHALL use the screen's current
query and page. Later signals SHALL NOT postpone an already scheduled refresh. Signals received
while a request is in flight SHALL retain one coalesced follow-up refresh, not be discarded.

#### Scenario: Burst of changes produces one refresh
- **GIVEN** live mode is active and the screen is not paused
- **WHEN** several change signals arrive within the coalescing window
- **THEN** the table refreshes at most once for the burst, using the current query and page

#### Scenario: Refresh respects the current query
- **GIVEN** live mode is active with a filter and a later page selected
- **WHEN** a coalesced refresh occurs
- **THEN** the table reloads the current page with the same filter and sort, following the
  existing page-correction behavior when the page no longer exists

#### Scenario: Sustained signals do not starve refreshes
- **GIVEN** live mode is active, unpaused, and requests complete within the coalescing window
- **WHEN** signals arrive every 100 milliseconds for several seconds
- **THEN** refreshes occur during that stream rather than waiting for it to stop
- **AND** signal-driven refreshes start at most once per coalescing window

#### Scenario: A slow request does not lose the last signal
- **GIVEN** a table request is in flight in live mode
- **WHEN** multiple transfer signals arrive and then stop before that request finishes
- **THEN** one follow-up refresh runs after the request completes and pause conditions clear
- **AND** signals do not create overlapping requests for the same query

### Requirement: Transfer signals compare displayed byte totals

For each active connection, the server SHALL emit a transfer change signal only when the current
formatted `bytesRead` or `bytesWritten` differs from the corresponding baseline at its previous
signal. Formatting SHALL match the Connections table: base 1024 units, two decimal places rounded
as in the UI, no insignificant trailing zeros, and `0 Bytes` for zero. Opening SHALL establish
the initial baseline; each transfer signal SHALL advance both baseline values to its sample.

#### Scenario: Read-only or write-only visible change
- **GIVEN** an open connection whose baseline is `0 Bytes` in both directions
- **WHEN** either counter alone reaches 1 byte and the connection is eligible for notification
- **THEN** the server emits one transfer change signal
- **AND** the other counter need not change

#### Scenario: Raw changes with identical display strings are suppressed
- **GIVEN** the previous signal sampled 1024 bytes read, displayed as `1 KiB`
- **WHEN** bytes read reaches 1029, still displayed as `1 KiB`, and bytes written is unchanged
- **THEN** no transfer change signal is emitted
- **AND** the previous signal's baseline is retained

#### Scenario: Rounded display change triggers a signal
- **GIVEN** the previous signal sampled 1024 bytes read, displayed as `1 KiB`
- **WHEN** bytes read reaches 1030, displayed as `1.01 KiB`, and the cooldown has expired
- **THEN** the next comparison emits one transfer change signal

#### Scenario: Unit transitions follow the table
- **GIVEN** the previous signal sampled 1048575 bytes read, displayed as `1024 KiB`
- **WHEN** bytes read reaches 1048576, displayed as `1 MiB`, and the cooldown has expired
- **THEN** the next comparison emits one transfer change signal

#### Scenario: Both counters change in one sample
- **GIVEN** both displayed counters differ from their previous signal's baseline
- **WHEN** the server samples the eligible connection
- **THEN** it emits one signal, not one per direction
- **AND** unchanged subsequent samples produce no additional signal

#### Scenario: All transports use the same displayed totals
- **GIVEN** a connection using simple, duplex, or stream transport
- **WHEN** its target byte counters change enough to change either displayed total
- **THEN** it is eligible for the same transfer signaling behavior
- **AND** compression does not change which existing byte counters are compared

### Requirement: Transfer notification interval is configurable

The server SHALL support `soht2.server.live-transfer-update-interval`, defaulting to `PT1S`,
as a server-wide minimum transfer notification interval applied per connection. Startup SHALL
reject null, zero, negative, or sub-millisecond values with a configuration error identifying
the setting rather than silently replacing or disabling it.

#### Scenario: Default and override
- **GIVEN** no transfer notification interval override
- **WHEN** the server starts
- **THEN** it uses a one-second minimum interval
- **AND** configuring `PT2S` instead applies a two-second minimum interval

#### Scenario: Invalid interval fails startup
- **GIVEN** the setting is null, `PT0S`, `-PT1S`, or `PT0.0005S`
- **WHEN** the server validates its configuration
- **THEN** startup fails with an error naming `soht2.server.live-transfer-update-interval`

### Requirement: Transfer notifications are throttled independently per connection

The server SHALL wait at least the configured interval after a connection's opening signal or
previous transfer signal before emitting another transfer signal for that connection. Traffic
and suppressed comparisons SHALL NOT restart the cooldown. Opening and closing signals SHALL be
queued for delivery without waiting for transfer cooldowns. One connection's cooldown SHALL NOT
suppress another connection's eligible transfer signal.

#### Scenario: First update waits after opening
- **GIVEN** a connection opens at time zero with the default interval
- **WHEN** a displayed counter changes at 100 milliseconds
- **THEN** no transfer signal for it is emitted before one second after opening

#### Scenario: Sustained traffic respects the minimum spacing
- **GIVEN** a transfer signal at time zero with the default interval
- **WHEN** both counters change visibly many times during the next second
- **THEN** no further transfer signal is emitted before one second
- **AND** the next eligible comparison emits one signal using the latest sampled counters

#### Scenario: Connections have independent cooldowns
- **GIVEN** connection A is cooling down and connection B is eligible
- **WHEN** both connections have visible changes
- **THEN** B's signal is not suppressed because of A's cooldown

#### Scenario: Closing does not wait
- **GIVEN** a connection with an unreported visible change during its cooldown
- **WHEN** the connection closes
- **THEN** the server queues its existing close signal without waiting for the cooldown
- **AND** closing completes without waiting for signal delivery
- **AND** later comparisons do not emit transfer signals for that closed connection

### Requirement: Deferred transfer changes survive idle periods

The server SHALL continue checking active connections independently of further traffic and SHALL
emit a deferred visible change at the first eligible comparison after the cooldown expires.
Unchanged connections SHALL produce no transfer signals. Delivery remains best-effort like
existing lifecycle signals and does not require browser acknowledgements. Transfer notifications
SHALL reuse the existing `connections-changed` type and payload.

#### Scenario: A short burst is eventually reported
- **GIVEN** the default interval and a transfer signal at time zero
- **WHEN** counters change visibly at 200 milliseconds and traffic stops with the connection open
- **THEN** the first comparison at or after one second emits the pending change
- **AND** no further traffic is required to trigger it

#### Scenario: Idle connections remain quiet
- **GIVEN** both current formatted counters equal the last signal's baseline
- **WHEN** multiple intervals elapse without a visible change
- **THEN** no transfer signal is emitted

### Requirement: Live signaling is isolated from tunnel data transfer

Tunnel data paths SHALL NOT format byte values, compare baselines, serialize signals, or send
WebSocket messages. Live signaling of any kind SHALL NOT block, delay, or fail tunnel data
transfer, connection opening, or connection closing. Because signals are informational, the
server MAY coalesce, delay, or drop them under load or failure.

#### Scenario: A blocked subscriber does not slow tunnels
- **GIVEN** a subscriber whose WebSocket send blocks indefinitely
- **WHEN** connections open, transfer data, and close within its authorized scope
- **THEN** opening, data transfer, and closing complete without waiting for that subscriber
- **AND** the stuck subscriber may be dropped without affecting other subscribers' eligibility

#### Scenario: Signaling failures do not affect tunnels
- **GIVEN** byte formatting, comparison, serialization, or sending fails for a signal
- **WHEN** the failure occurs
- **THEN** no tunnel request fails or is delayed because of it
- **AND** later sampling passes continue to run

#### Scenario: Bursts are coalesced per subscriber
- **GIVEN** a subscriber with a signal not yet delivered
- **WHEN** further signals for its authorized scope are raised before delivery
- **THEN** at most one pending signal is retained for that subscriber

### Requirement: Transport binding emits a change signal

When the server first records a connection's transport, it SHALL emit a change signal for that connection's owner. The signal SHALL use the existing payload and authorization scope. It SHALL be emitted at most once per connection for the binding, independent of transfer signals, so a connection that moves no bytes still updates its Mode on live screens.

#### Scenario: Idle stream connection updates live
- **GIVEN** an administrator viewing Connections in live mode
- **WHEN** a client attaches a stream WebSocket to a new connection without sending any data
- **THEN** the administrator receives a change signal
- **AND** after the screen refreshes, the connection's Mode shows `stream`

#### Scenario: Binding signal is scoped and emitted once
- **GIVEN** subscribers for connection owner Alice, unrelated regular user Bob, and an administrator
- **WHEN** Alice's connection receives its first and then a second exchange request
- **THEN** Alice and the administrator receive one binding signal, and Bob receives none
- **AND** the second exchange request does not emit another binding signal
