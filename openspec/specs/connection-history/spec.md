# connection-history Specification

## Purpose

Defines how the server records durable connection history for tunnel connections: when history is persisted, how failures and overload are handled, and what the record identifies about the connecting client.

## Requirements

### Requirement: History persistence does not block connection close
The server SHALL persist connection history asynchronously so that closing a connection (or running the periodic connection sweeper) never waits for a database write.

#### Scenario: Close returns without awaiting the history write
- **GIVEN** history recording is enabled
- **WHEN** a connection is closed and a history record is produced
- **THEN** the close path completes without waiting for the record to be stored
- **AND** the record is eventually persisted by the history writer

#### Scenario: Overflow drops the record with a warning
- **GIVEN** the history write queue is at capacity
- **WHEN** another history record is produced
- **THEN** the record is dropped
- **AND** a warning is logged
- **AND** the close path is still not blocked

### Requirement: History is drained on shutdown
The server SHALL flush any queued history records to the database during orderly shutdown, within a bounded drain period.

#### Scenario: Queued records are persisted before shutdown completes
- **GIVEN** one or more history records are queued and not yet persisted
- **WHEN** the server shuts down
- **THEN** the queued records are persisted before the history writer stops
- **AND** if the drain period elapses first, the remaining records are dropped and the shutdown proceeds

### Requirement: History records the client network address
The server SHALL record the connecting client's network (IP) address in each connection history record.

#### Scenario: History row stores the client IP
- **WHEN** a connection is closed and its history record is persisted
- **THEN** the record's client field contains the client's IP address as reported by the connection

### Requirement: History records the connection transport

The server SHALL record the transport the connection used (`simple`, `duplex`, or `stream`) in each history record. A connection closed before its transport was known, and any record created before this capability existed, SHALL have no transport. History query responses SHALL return it as the record's optional `transport` field.

#### Scenario: History row stores the transport
- **GIVEN** a connection that used the `duplex` transport
- **WHEN** the connection is closed and its history record is persisted
- **THEN** the record returned by the History query reports `transport` as `duplex`

#### Scenario: Connection closed before any data request
- **GIVEN** a connection that was opened and closed without any data request or attached stream WebSocket
- **WHEN** its history record is returned by the History query
- **THEN** the record has no `transport` value

#### Scenario: Records from before the upgrade
- **GIVEN** history records persisted before this capability was deployed
- **WHEN** they are returned by the History query
- **THEN** they have no `transport` value and are otherwise unchanged

### Requirement: History query sorts and filters by transport

`GET /api/connection/history` SHALL accept `transport` as a sort field in either direction. It SHALL accept a repeatable `tr` parameter that limits results to records whose transport is one of the given values, compared case-insensitively. An omitted `tr` SHALL NOT filter by transport. A value other than `simple`, `duplex`, or `stream` SHALL be rejected with HTTP 400. Authorization scoping and totals SHALL apply as for the other History filters.

#### Scenario: Filter by several transports
- **GIVEN** history records with transports `simple`, `duplex`, `stream`, and none
- **WHEN** requesting the History query with `tr=simple&tr=stream`
- **THEN** only the `simple` and `stream` records are returned, and `totalItems` counts only them

#### Scenario: Invalid transport value
- **GIVEN** an authenticated caller
- **WHEN** requesting the History query with `tr=udp`
- **THEN** the server returns HTTP 400 instead of an unfiltered result

#### Scenario: Sort by transport
- **GIVEN** history records with different transports
- **WHEN** requesting the History query with `transport` as the sort field
- **THEN** records with a transport are ordered by transport name in the requested direction

### Requirement: History screen shows a Mode column

The History screen SHALL show a sortable **Mode** column with each record's transport and a placeholder when it has none. The column's filter SHALL offer the values `simple`, `duplex`, and `stream`, select one or more of them, and send the selection as `tr` parameters. The column SHALL follow the screen's existing column-visibility and settings-retention behavior.

#### Scenario: Mode is displayed and filtered
- **GIVEN** history records with different transports and one without a transport
- **WHEN** the user opens History and selects `simple` in the Mode filter
- **THEN** before filtering, the Mode column shows each transport and a placeholder for the record without one
- **AND** after filtering, the request carries `tr=simple` and only `simple` records are shown
