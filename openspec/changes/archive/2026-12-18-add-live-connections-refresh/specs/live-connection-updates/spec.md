# Spec Delta: live-connection-updates

## Purpose

Provide server-pushed WebSocket change signals so the Connections screen can update pro-actively
when the authorized set of active connections changes, instead of relying solely on polling.

## ADDED Requirements

### Requirement: Change-signal WebSocket endpoint

The server SHALL expose a WebSocket endpoint that authenticated browsers can subscribe to in
order to receive active-connection change signals. Each signal SHALL be a lightweight
notification that the authorized connection set changed; signals SHALL NOT contain connection
records, credentials, or other sensitive data. The endpoint SHALL be usable from the UI's
origin and SHALL integrate with the existing authentication model.

#### Scenario: Subscriber receives a signal
- **GIVEN** an authenticated browser subscribed to the change-signal endpoint
- **WHEN** a connection is opened or closed within the subscriber's authorized scope
- **THEN** the subscriber receives a change signal over the open WebSocket
- **AND** the signal contains no connection records or credentials

#### Scenario: Unauthenticated subscription is rejected
- **GIVEN** a caller without a valid ticket
- **WHEN** attempting to open the change-signal WebSocket
- **THEN** the server rejects the handshake without delivering any signals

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
receive signals only for changes to their own connections.

#### Scenario: Regular user is not notified of another user's changes
- **GIVEN** a regular user subscribed to change signals
- **WHEN** a different user opens or closes a connection
- **THEN** the subscribed user receives no signal

#### Scenario: Administrator is notified of any change
- **GIVEN** an administrator subscribed to change signals
- **WHEN** any user opens or closes a connection
- **THEN** the administrator receives a signal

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

### Requirement: Live updates pause while the screen or controls are in use

The Connections screen SHALL pause live updates while the Connections screen is inactive (its
tab is not shown), while the user interacts with grid controls (open menus, filter editing,
sorting, or paging), and SHALL resume updates when those conditions clear. Pausing SHALL NOT
close the WebSocket or disable the live mode.

#### Scenario: Inactive tab pauses updates
- **GIVEN** live mode is active and the user switches to another tab
- **WHEN** a change signal arrives while the Connections screen is inactive
- **THEN** no table refresh occurs until the Connections screen becomes active again

#### Scenario: Control interaction pauses updates
- **GIVEN** live mode is active and the user opens a grid menu or begins editing a filter
- **WHEN** a change signal arrives during the interaction
- **THEN** the table is not refreshed until the interaction completes

### Requirement: Live refreshes are coalesced to a reasonable frequency

The Connections screen SHALL coalesce bursts of change signals so the connections table is not
refreshed on every individual signal. Consecutive signals arriving within a short coalescing
window SHALL result in at most one table refresh, and the refresh SHALL use the screen's current
query and page.

#### Scenario: Burst of changes produces one refresh
- **GIVEN** live mode is active and the screen is not paused
- **WHEN** several change signals arrive within the coalescing window
- **THEN** the table refreshes at most once for the burst, using the current query and page

#### Scenario: Refresh respects the current query
- **GIVEN** live mode is active with a filter and a later page selected
- **WHEN** a coalesced refresh occurs
- **THEN** the table reloads the current page with the same filter and sort, following the
  existing page-correction behavior when the page no longer exists