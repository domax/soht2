# Spec Delta

## ADDED Requirements

### Requirement: Connections expose the transport the server observed

Each connection record SHALL include an optional `transport` field: `simple` after an exchange request, `duplex` after an upload or download request, `stream` after a stream WebSocket is attached. The server SHALL set it from the first such event and SHALL NOT change it afterwards. Before any data request or attached WebSocket, `transport` SHALL be absent or `null`.

#### Scenario: Newly opened connection has no transport
- **GIVEN** a client has opened a connection but sent no data request or stream upgrade
- **WHEN** an authorized caller requests the active list
- **THEN** that connection's record has no `transport` value

#### Scenario: Transport reflects the first data request
- **GIVEN** three open connections
- **WHEN** the first receives an exchange request, the second an upload or download request, and the third an attached stream WebSocket
- **THEN** their records report `transport` as `simple`, `duplex`, and `stream` respectively

#### Scenario: Failed stream upgrade falls back
- **GIVEN** a connection whose stream upgrade fails before a WebSocket is attached
- **WHEN** the client continues on the same connection with duplex requests
- **THEN** the connection's record reports `transport` as `duplex`

#### Scenario: Transport stays fixed
- **GIVEN** a connection whose transport is `simple`
- **WHEN** a later upload or download request arrives for it
- **THEN** its record still reports `transport` as `simple`

### Requirement: Active list filters by transport

The active-list query SHALL accept `transport` as a filter field with text semantics, including `equals`, `doesNotEqual`, `isAnyOf`, `isEmpty`, and `isNotEmpty`. Matching SHALL be case-insensitive and SHALL be applied to all authorized connections before totals and paging are computed. A connection without a transport SHALL match only `isEmpty` and negative operators.

#### Scenario: Filter by several transports
- **GIVEN** authorized connections using `simple`, `duplex`, and `stream`, and one without a transport
- **WHEN** requesting `filterField=transport&filterOperator=isAnyOf&filterValue=simple&filterValue=stream`
- **THEN** only the `simple` and `stream` connections are returned, and `totalItems` counts only them

#### Scenario: Filter for connections without a transport
- **GIVEN** the same connections
- **WHEN** filtering `transport` with `isEmpty`
- **THEN** only the connection without a transport is returned

### Requirement: Connections screen shows a Mode column

The Connections screen SHALL show a sortable **Mode** column with each connection's transport and a placeholder when it has none. The column's filter SHALL offer the values `simple`, `duplex`, and `stream`, select one or more of them, and send the selection as an `isAnyOf` filter on `transport`. The column SHALL follow the screen's existing column-visibility and settings-retention behavior.

#### Scenario: Mode is displayed
- **GIVEN** connections using different transports and one without a transport
- **WHEN** the Connections screen displays them
- **THEN** the Mode column shows `simple`, `duplex`, or `stream` for each, and a placeholder for the connection without a transport

#### Scenario: Mode filter and sort use the server query
- **GIVEN** the user selects `duplex` and `stream` in the Mode filter, or sorts by Mode
- **WHEN** the screen reloads the current page
- **THEN** the request carries `filterField=transport`, `filterOperator=isAnyOf`, and both values, or `sort=transport:<direction>`

## MODIFIED Requirements

### Requirement: Sorting applies to the complete authorized result

The server SHALL sort the full authorized, filtered dataset before selecting a page. Supported fields SHALL include `id`, `username`, `clientHost`, `targetHost`, `targetPort`, `transport`, `openedAt`, `bytesRead`, and `bytesWritten`, in either direction. The default SHALL be newest opened first. Equal primary values SHALL be ordered by ascending connection ID.

#### Scenario: Stable adjacent pages
- **GIVEN** an unchanged dataset with multiple connections sharing the same opening time
- **WHEN** requesting adjacent pages sorted by opening time
- **THEN** equal-time connections have deterministic ID order without duplicates or omissions between pages

#### Scenario: Numeric sorting is global
- **GIVEN** a connection outside the default first page has the largest byte count
- **WHEN** requesting the first page sorted by `bytesRead:desc`
- **THEN** that connection is the first returned record

#### Scenario: Sorting by transport
- **GIVEN** connections using `stream`, `simple`, and `duplex`, and one without a transport
- **WHEN** requesting `sort=transport:asc`
- **THEN** the records are ordered `duplex`, `simple`, `stream`, with the connection without a transport last
