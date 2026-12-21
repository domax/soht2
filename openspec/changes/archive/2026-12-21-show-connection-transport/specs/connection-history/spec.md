# Spec Delta

## ADDED Requirements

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
