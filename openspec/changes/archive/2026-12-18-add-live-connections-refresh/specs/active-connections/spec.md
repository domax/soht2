# Spec Delta: active-connections

## MODIFIED Requirements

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