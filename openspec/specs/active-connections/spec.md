# active-connections Specification

## Purpose

Allow administrators and users to browse, filter, refresh, and close authorized active tunnel connections without downloading the entire active-connection dataset into the browser.

## Requirements

### Requirement: Active connection responses are paginated and bounded

The server SHALL provide `GET /api/connection/active` with zero-based `pg` and `sz` parameters, defaulting to page 0 and size 50. A successful response SHALL contain `paging`, `totalItems`, `totalPages`, and `data`, with at most `sz` connection records. Totals SHALL describe the authorized, filtered request-local dataset; `totalPages` SHALL equal the ceiling of `totalItems / sz`.

#### Scenario: Large active dataset
- **GIVEN** an administrator can see 10,000 active connections
- **WHEN** requesting `pg=2&sz=50` without a filter
- **THEN** the response contains 50 records from the third page, `totalItems=10000`, and `totalPages=200`
- **AND** `paging.pageNumber=2` and `paging.pageSize=50`
- **AND** records outside that page are not included in the response

#### Scenario: Default page
- **GIVEN** 120 authorized connections match
- **WHEN** pagination parameters are omitted
- **THEN** the response contains the first 50 records, page number 0, and 3 total pages

#### Scenario: Empty and out-of-range pages
- **GIVEN** 23 authorized connections match
- **WHEN** requesting `pg=4&sz=20`
- **THEN** the server returns HTTP 200 with empty `data`, `totalItems=23`, and `totalPages=2`
- **AND** when no connections match, both totals are zero and `data` is empty

### Requirement: Invalid active-list queries fail explicitly

The server SHALL reject negative or non-integer page numbers, page sizes outside 1 through 1000, and malformed sorting or filtering with HTTP 400. Unknown fields, unsupported field/operator combinations, and invalid or missing required filter values SHALL NOT silently become unfiltered successful queries.

#### Scenario: Invalid pagination
- **GIVEN** an authenticated caller
- **WHEN** requesting `pg=-1`, `pg=abc`, `sz=0`, `sz=-1`, or `sz=1001`
- **THEN** the server returns HTTP 400 rather than the full list or a silently adjusted page

#### Scenario: Invalid query operation
- **GIVEN** an authenticated caller
- **WHEN** requesting an unknown sort field, invalid direction, numeric operator on a text field, or a nonnumeric value for a byte-count filter
- **THEN** the server returns HTTP 400 with an error identifying the invalid query

### Requirement: Authorization precedes pagination and totals

The active-list endpoint SHALL require authentication. Administrators SHALL be able to query all active connections; regular users SHALL be restricted to their own connections, including in totals, regardless of filter or page parameters.

#### Scenario: Regular user cannot discover another user's records
- **GIVEN** Alice owns 23 active connections and Bob owns 100
- **WHEN** Alice requests page 1 with size 20
- **THEN** only Alice's remaining 3 records are returned and `totalItems=23`
- **AND** filtering for Bob's username returns zero records and zero totals

#### Scenario: Administrator visibility
- **GIVEN** the same connections owned by Alice and Bob
- **WHEN** an administrator requests size 20 without a filter
- **THEN** the response contains 20 records and `totalItems=123`

#### Scenario: Anonymous access
- **GIVEN** a caller has no authentication
- **WHEN** requesting the active-list endpoint
- **THEN** the server returns HTTP 401 without connection records or totals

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

### Requirement: Filtering applies before paging without losing existing controls

The Connections screen SHALL retain its existing text, numeric, and opened-date filter operations. The server SHALL apply the selected filter to all authorized connections before computing totals or selecting a page. Text matching SHALL remain case-insensitive, numeric comparisons SHALL use numeric values, and opened-date comparisons SHALL retain the screen's displayed local date/time meaning.

#### Scenario: Match outside the previously loaded page
- **GIVEN** a target host matching a contains filter occurs only beyond the previously displayed page
- **WHEN** the user applies that filter
- **THEN** the matching connection appears on the first filtered page and totals count all matches

#### Scenario: Numeric and multi-value operations remain available
- **GIVEN** connections have different target ports and byte counts
- **WHEN** filtering target ports with `isAnyOf`, or filtering `bytesWritten` with `>=`
- **THEN** results and totals include only connections satisfying the selected operation across the complete authorized dataset

#### Scenario: Text and date operations retain their meaning
- **GIVEN** target hosts with mixed case and connections opened before, during, and after a selected minute
- **WHEN** applying a text negative-match operation or an opened-date equality, before, or after operation
- **THEN** matching follows the existing Connections control's case-insensitive text or minute-level local date/time semantics, including for records outside the previous page

### Requirement: Connections uses History-style server paging

Both admin and regular-user Connections screens SHALL show page navigation and total row count, default to 50 rows, and offer sizes 20, 50, and 100. They SHALL fetch only the selected page, never download the legacy full list or prefetch all pages, and retain pagination alongside existing table settings while switching tabs.

#### Scenario: Navigate and resize
- **GIVEN** the user is viewing Connections with more than 100 matching records
- **WHEN** navigating to the next page
- **THEN** the table requests and displays only that page using the selected size
- **AND** changing the size to 20 resets to page 0 and displays at most 20 records

#### Scenario: Query change resets the page
- **GIVEN** the user is on a later page
- **WHEN** changing sorting or applying a complete filter
- **THEN** the table requests page 0 with the updated query
- **AND** incomplete filter input does not produce a malformed API request

#### Scenario: Tab settings survive
- **GIVEN** a user has selected a page, size, sort, filter, column visibility, and auto-refresh preference
- **WHEN** switching to History and back to Connections in the same page session
- **THEN** those Connections settings are restored, subject to correcting a page that no longer exists

### Requirement: Refresh and close actions remain page-aware

Manual refresh, the existing five-second automatic refresh, the live WebSocket-driven refresh,
and connection-change notifications SHALL reload the current query and page. The Connections
screen SHALL offer manual, automatic, and live refresh modes; live mode SHALL be the default
when a WebSocket connection can be established, and the live option SHALL be disabled with a
fallback to manual mode when the WebSocket cannot be established or fails. Existing
menu-related auto-refresh pauses and close-connection confirmation SHALL remain available. If
the page no longer exists, the screen SHALL select and fetch the last valid page, or show page
0 empty when no matches remain.

#### Scenario: Refresh a later page
- **GIVEN** page 2 exists and a filter is applied
- **WHEN** a manual refresh, automatic refresh tick, live change-signal refresh, or
  connection-change notification occurs
- **THEN** the table reloads page 2 with the same filter, sort, and size

#### Scenario: Closing the final row on a last page
- **GIVEN** page 2 of size 20 contains the sole remaining record on that page
- **WHEN** the user closes it successfully and the refreshed total becomes 40
- **THEN** the screen selects and fetches page 1 with the same query
- **AND** if all matching connections close, the screen shows the existing empty-state message
  on page 0

#### Scenario: Live mode is default when the WebSocket is available
- **GIVEN** the Connections screen loads and a WebSocket connection can be established
- **WHEN** the screen finishes initializing
- **THEN** live mode is selected as the default refresh mode

#### Scenario: Fallback to manual when the WebSocket is unavailable
- **GIVEN** the WebSocket cannot be established or fails
- **WHEN** the screen initializes or the connection fails
- **THEN** the live option is disabled, manual mode is selected, and manual and automatic
  refresh remain available

### Requirement: Obsolete responses do not overwrite the current query

The Connections screen SHALL accept rows, totals, page corrections, loading completion, and errors only from the current request. Active-request failures SHALL use the existing application error notification and SHALL NOT be presented as a successful empty result.

#### Scenario: Responses arrive out of order
- **GIVEN** an older page request remains pending when a newer query is requested
- **WHEN** the newer request completes before the older request
- **THEN** the newer rows and totals remain displayed
- **AND** the older response cannot reset the page, finish the newer loading state, or emit an obsolete error

#### Scenario: Current request fails
- **GIVEN** the current page request is pending
- **WHEN** it fails
- **THEN** the application displays its error notification and finishes the current loading state without fabricating zero totals

### Requirement: Unpaginated listing is deprecated with migration guidance

The published API description SHALL mark only `GET /api/connection` as deprecated and identify `GET /api/connection/active` as its replacement. Developer documentation SHALL explain the replacement's page envelope and bounded paging parameters. This change SHALL NOT announce a removal date or deprecate other connection operations.

#### Scenario: API consumer discovers deprecation
- **GIVEN** the paginated API is deployed
- **WHEN** a consumer inspects the OpenAPI document or Swagger UI
- **THEN** the `GET /api/connection` operation is marked deprecated and names `GET /api/connection/active` as the replacement
- **AND** the paginated, History, and tunnel operations are not marked deprecated by this change

#### Scenario: Consumer follows migration guidance
- **GIVEN** a consumer currently expects the legacy array response
- **WHEN** reading the migration documentation
- **THEN** it explains how to request pages using `pg` and `sz` and read records from `data` with the returned paging metadata
- **AND** it states that the deprecated endpoint remains functional without a scheduled removal date

### Requirement: Existing API contracts remain compatible

The server SHALL preserve the array response and authorization behavior of `GET /api/connection`. History and tunnel open, exchange, upload, download, and close APIs SHALL retain their existing contracts.

#### Scenario: Legacy list consumer
- **GIVEN** an existing authenticated consumer uses `GET /api/connection`
- **WHEN** the paginated API is deployed
- **THEN** that consumer still receives the existing authorized array response
- **AND** the new Connections screen uses the paginated endpoint instead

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
