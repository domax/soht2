# Spec Delta

## ADDED Requirements

### Requirement: Stream WebSocket honors client connectivity settings
The client SHALL open stream WebSockets with the same connectivity settings as its tunnel HTTP
requests: through `soht2.client.proxy` when configured, with Basic proxy authentication when
`soht2.client.proxy.username` is set, and accepting any server certificate when
`soht2.client.disable-ssl-verification` is `true`.

#### Scenario: Stream through an authenticating proxy
- **GIVEN** `soht2.client.transport` is `stream`
- **AND** a proxy that requires Basic authentication and allows WebSocket tunneling
- **AND** proxy username and password are set
- **WHEN** a local connection is tunneled
- **THEN** the WebSocket is established through the proxy and data is exchanged over it

#### Scenario: Stream with a self-signed server certificate
- **GIVEN** `soht2.client.transport` is `stream`
- **AND** the server uses a self-signed certificate for a host name not in the certificate
- **AND** `soht2.client.disable-ssl-verification` is `true`
- **WHEN** a local connection is tunneled
- **THEN** the secure WebSocket is established and data is exchanged over it

#### Scenario: Verification enabled with an untrusted certificate
- **GIVEN** `soht2.client.transport` is `stream`
- **AND** the server uses a certificate the client does not trust
- **AND** `soht2.client.disable-ssl-verification` is `false`
- **WHEN** a local connection is tunneled
- **THEN** the client does not establish a connection to the server and closes the local
  connection

### Requirement: Stream WebSocket uses the non-browser contract
The client SHALL send its configured Basic credentials and the non-browser client identification
on every stream WebSocket upgrade request, without browser cookies or CSRF tokens.

#### Scenario: Upgrade request identification
- **GIVEN** the client is configured with a server URL and valid credentials
- **WHEN** it upgrades a connection to a stream WebSocket
- **THEN** the upgrade request carries the configured Basic credentials and the non-browser client
  identification
- **AND** the upgrade succeeds without a CSRF cookie or token

### Requirement: Stream sessions do not consume the HTTP connection limit
A stream session's WebSocket SHALL NOT occupy a connection counted against
`soht2.client.max-http-connections` after the upgrade completes.

#### Scenario: More stream sessions than the HTTP limit
- **GIVEN** `soht2.client.max-http-connections` is 4
- **AND** `soht2.client.transport` is `stream`
- **WHEN** 10 stream sessions are open and transfer data at the same time
- **THEN** all 10 sessions transfer data concurrently
- **AND** new sessions can still be opened
