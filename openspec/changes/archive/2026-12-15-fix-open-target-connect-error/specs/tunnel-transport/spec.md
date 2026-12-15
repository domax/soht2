# Spec Delta

## MODIFIED Requirements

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
