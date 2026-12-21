# Spec Delta

## ADDED Requirements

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
