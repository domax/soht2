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