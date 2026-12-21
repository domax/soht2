# Spec Delta

## ADDED Requirements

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