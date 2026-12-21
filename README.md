SOHT2 - Socket Over HTTP Tunnel 2
=================================

[![Made with Java](https://img.shields.io/badge/Java-21-blue?logo=openjdk&logoColor=white)](https://openjdk.org "OpenJDK homepage")
[![Made with Spring Boot](https://img.shields.io/badge/SpringBoot-4-blue?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot "Spring Boot homepage")
[![Made with TypeScript](https://img.shields.io/badge/TypeScript-5-blue?logo=typescript&logoColor=white)](https://typescriptlang.org "TypeScript homepage")
[![Made with React](https://img.shields.io/badge/React-19-blue?logo=react&logoColor=white)](https://reactjs.org "React homepage")
[![Made with Node.js](https://img.shields.io/badge/Node.js-23-blue?logo=node.js&logoColor=white)](https://nodejs.org/en "Node.js homepage")\
[![GitHub License](https://img.shields.io/github/license/domax/soht2)](https://opensource.org/licenses/MIT "MIT License page")
[![CodeQL](https://github.com/domax/soht2/actions/workflows/github-code-scanning/codeql/badge.svg)](https://github.com/domax/soht2/actions/workflows/github-code-scanning/codeql)
[![Gradle Package](https://github.com/domax/soht2/actions/workflows/gradle-publish.yml/badge.svg)](https://github.com/domax/soht2/actions/workflows/gradle-publish.yml)

[![Buy me a coffee](https://img.buymeacoffee.com/button-api/?text=Buy+me+a+coffee&emoji=&slug=domax&button_colour=F9A154&font_colour=000000&font_family=Cookie&outline_colour=000000&coffee_colour=FFFFFF)](https://www.buymeacoffee.com/domax)

---

SOHT2 is a Java-based API that provides a secure and efficient way to tunnel socket connections over
HTTP. It is designed to work seamlessly with various applications that require socket communication,
such as web services, IoT devices, and more.

This project was inspired by the [original SOHT project](https://www.ericdaugherty.com/dev/soht/)
but has been rewritten using modern Java to improve performance, reliability, and maintainability.

SOHT2 leverages modern Java features and best practices to deliver a robust and flexible solution
for socket tunneling needs. It is built with a focus on simplicity and ease of use, making it
accessible for users of all skill levels.

It supports both client and server modes, allowing you to create a tunnel for outgoing connections
or to accept incoming connections through an optional HTTP proxy.

Disclaimer
----------

This project is not affiliated with or endorsed by the original SOHT project or its authors. It is
an independent implementation that aims to provide similar functionality with modern Java practices.

Also, this project is not a legal advice or a security solution. It is provided "as is" without any
warranties or guarantees. Use it at your own risk.

Please review the code and documentation carefully before using it in production environments.
For any legal or security concerns, consult with a qualified professional.

This project is intended for educational and informational purposes only.

By using this project, you agree to the terms of the [MIT License](LICENSE.txt) and then merge it
into the site-policy repo. This is to ensure that I can review and iterate on the changes before
they are made public. I appreciate your understanding and cooperation in this process.

How It Works
------------

SOHT2 establishes a tunnel between a client and a server over HTTP. The client sends socket
connection requests to the server, which then forwards these requests to the appropriate remote
hosts. The server acts as a bridge, allowing the client to communicate with remote hosts without
exposing them directly to the client.

![components.png](doc/components.png "Component Diagram for SOHT2 Client-Server Architecture")

SOHT2 supports three transport modes: `simple`, `duplex`, and the opt-in `stream`.

The `simple` mode uses a single HTTP request for each round trip, with the client polling for data:

![sequence-simple.png](doc/sequence-simple.png "Sequence Diagram for Client-Server SOHT2 Connection in Simple Mode")

The `duplex` (default) mode uses two independent HTTP lanes for upload and download, allowing for
simultaneous bidirectional communication:

![sequence-duplex.png](doc/sequence-duplex.png "Sequence Diagram for Client-Server SOHT2 Connection in Duplex Mode")

The `stream` mode upgrades the connection to a WebSocket, allowing for bidirectional communication
over a single socket:

![sequence-stream.png](doc/sequence-stream.png "Sequence Diagram for Client-Server SOHT2 Connection in Stream Mode")

The `duplex` mode is preferred for interactive traffic, while the `simple` mode is suitable for
scenarios where long-lived connections are not feasible. 

The `stream` mode carries both directions of a session over a single WebSocket, when every proxy on
the way allows WebSocket upgrades. But it is opt-in and falls back to `duplex` when the server does
not advertise it or the upgrade fails (see [Transport](#transport) for details).
However, the `stream` mode is more efficient than `duplex` when it is available, as it reduces the
number of concurrent HTTP requests and allows for better flow control and keepalive mechanisms.

The admin UI shows the mode each connection actually uses (after any fallback) in the **Mode**
column of the Connections and History screens.

How to Configure And Run
------------------------

Both the client and server components can be run using Java, so on both sides you need to have Java
21 or later installed.

### Server Side

1. Get the latest release, e.g. `soht2-server-X.X.X.jar`
   from [packages](https://github.com/domax/soht2/packages).
2. Create/Edit the `application-server.yaml` file to configure the server settings, and
   place it in the same directory as the JAR file. Here is an example configuration:
    ```yaml
    soht2.server:
      socket-read-timeout: PT0.1S                  # Timeout for socket read operations
      read-buffer-size: 1MB                        # Size of the read buffer for socket connections
      max-request-size: 4MB                        # Max request body (received and decompressed)
      user-cache-ttl: PT10M                        # TTL for user and verified-credential cache
      ws-ticket-ttl: PT30S                         # TTL for WebSocket connection-change tickets
      live-transfer-update-interval: PT1S          # Min spacing of per-connection transfer signals
      database-path: ./soht2                       # Path to the database file
      admin-username: "${SOHT2_USR}"               # Username for the admin user
      default-admin-password: "${SOHT2_PWD}"       # Default password for the admin user
      open-api-server-url: https://${SOHT2_SERVER} # Public URL of the OpenAPI server
      history:                                     # Settings for the asynchronous history writer
        enable: true                               # Enable gathering connection history
        queue-capacity: 1024                       # The max number of buffered history records
        drain-timeout: PT10S                       # Max time allowed to drain buffered history
      download-hold-timeout: PT25S                 # Max time a duplex download waits for data
      target-connect-timeout: PT10S                # Max time to connect to a target host
      abandoned-connections:                       # Settings for abandoned connections
        timeout: PT1M                              # Timeout for abandoned connections
        check-interval: PT5S                       # Interval for checking abandoned connections
      cors:                                        # Cross-origin access, disabled by default
        allowed-origins: []                        # e.g. [http://localhost:5173] for UI development
    ```
   All settings are optional, but you have to define `soht2.server.database-path`,
   `soht2.server.admin-username`, and `soht2.server.default-admin-password` to create database and
   admin user for the server.

   The server advertises the duplex transport (see [Transport](#transport)) and holds each download
   request for up to `soht2.server.download-hold-timeout`. Any reverse proxy in front of the server
   must allow requests to last longer than this hold time (e.g. Nginx `proxy_read_timeout`, 60s by
   default).

   The UI subscribes to connection change signals over WebSocket: it requests a single-use ticket
   from `POST /api/ws-ticket` and opens the socket at `/ws/connections?ticket=...`. Tickets expire
   after `soht2.server.ws-ticket-ttl` (default `PT30S`). Reverse proxies in front of the server must
   allow WebSocket upgrades. Handshakes from a different origin than the server (e.g. the UI in dev
   mode) require the origin in `soht2.server.cors.allowed-origins`.

   Besides opening and closing, a connection also signals a change while it transfers data, when
   its displayed `bytesRead` or `bytesWritten` total (as formatted by the UI) changes.
   `soht2.server.live-transfer-update-interval` (default `PT1S`, at least 1 millisecond) is the
   minimum spacing between transfer signals of one connection. It is not an exact delivery
   deadline and does not delay opening or closing signals.

   The opt-in `stream` transport (see [Transport](#transport)) upgrades each connection to a
   WebSocket at `/api/connection/{id}/stream`, authenticated with the tunnel user's credentials.
   Reverse proxies must allow WebSocket upgrades on that path and keep their idle timeout above the
   client's `soht2.client.stream.ping-interval`; otherwise clients fall back to duplex. A stream
   client that sends nothing, not even pings, for `soht2.server.abandoned-connections.timeout` is
   disconnected. See [server tips](doc/tips-server.md#stream-transport) for close codes and
   handshake errors.

   Opening a connection to a target host that does not answer fails after
   `soht2.server.target-connect-timeout` with the same error response as a refused connection.

   Tunnel upload and exchange requests larger than `soht2.server.max-request-size`, either as
   received or after decompression, are rejected with `413`. Keep the client's
   `soht2.client.read-buffer-size` below the server's `max-request-size`.

   __Breaking change:__ only the actuator `health` endpoint is exposed (anonymously, without
   details). Other actuator endpoints must be added to `management.endpoints.web.exposure.include`
   and are available to `ADMIN` users only. Cross-origin access is disabled unless
   `soht2.server.cors.allowed-origins` lists the origin. See [server tips](doc/tips-server.md).
3. Run the server with the following command:
    ```shell
    java -jar soht2-server-X.X.X.jar
    ```
   __IMPORTANT! Change your admin's password via UI or REST API right after the server starts.__

### Client Side

1. Get the latest release, e.g. `soht2-client-X.X.X.jar`
   from [packages](https://github.com/domax/soht2/packages).
2. Create/Edit the `application-client.yaml` file to configure the client settings, and
   place it in the same directory as the JAR file. Here is an example configuration
   _(precise values in this example represent the default values for the client, so you can omit
   them if they work for you)_:
    ```yaml
    soht2.client:
      url: https://${SOHT2_SERVER}/api/connection # URL of the SOHT2 server API endpoint
      transport: duplex               # Tunnel transport (duplex, simple, stream), see "Transport"
      socket-read-timeout: PT0.1S     # Base local-read wait in simple mode; 1ms on active draining
      read-buffer-size: 1MB           # Size of the read buffer; keep below server max-request-size
      username: "${SOHT2_USR}"        # Username for authentication on SOHT2 server
      password: "${SOHT2_PWD}"        # Password for authentication on SOHT2 server
      connections:                    # List of connections to establish - at least 1 item required
      - local-host: 127.0.0.1         # Local address to bind; 0.0.0.0 accepts other hosts
        local-port: ${LOCAL_PORT}     # Local port to listen on
        remote-host: ${REMOTE_HOST}   # Remote host to connect to
        remote-port: ${REMOTE_PORT}   # Port on a remote host to connect to
        compression:                  # Compression settings for this connection
          type: none                  # Compression type (none, gzip, deflate)
          min-request-size: 2KB       # Minimum request size to apply compression
      poll:                           # Polling settings - used by the simple transport only
        strategy: exponent            # Idle polling strategy (exponent, linear, constant)
        initial-delay: PT0.1S         # Initial idle backoff (not a failed-request retry)
        max-delay: PT1S               # Maximum idle backoff, added to the base local-read wait
        factor: 5                     # Factor for exponential backoff
      proxy:                          # HTTP proxy configuration
        host: ${PROXY_HOST}           # If defined, the client sets up an HTTP proxy to this host
        port: 3128                    # Port of the HTTP proxy host
        username: "${PROXY_USR}"      # Optional, enables Basic proxy authentication
        password: "${PROXY_PWD}"      # Optional, enables Basic proxy authentication
      stream:                         # WebSocket settings - used by the stream transport only
        ping-interval: PT20S          # Ping when nothing was sent; fail after 2x without a reply
        handshake-timeout: PT10S      # Max WebSocket upgrade time before falling back
        receive-window: 1MB           # Max server data buffered per session before local writes
      disable-ssl-verification: false # Disable SSL verification for the connections
      disconnect-on-idle-timeout: P0D # Timeout for closing idle connections; P0D means never
      max-http-connections: 100       # Max concurrent HTTP connections to the server (any mode)
    ```
   You have to define `soht2.client.url` and at least one connection in the
   `soht2.client.connections` list. All the rest of properties are optional.

   __Breaking change:__ each connection's local port is bound to `127.0.0.1` by default, so only
   applications on the same machine can use the tunnel. To share a tunnel with other hosts or
   containers, set `local-host: 0.0.0.0` (or `::`) on that connection. See
   [client tips](doc/tips-client.md#local-bind-address).

   __Breaking change:__ compression is configured per connection.
   `soht2.client.compression` moved to `soht2.client.connections[].compression`, and the old
   top-level key is ignored, so connections that do not set it run without compression. See
   [client tips](doc/tips-client.md#per-connection-compression).

   If you want to use an HTTP proxy, you can define the `soht2.client.proxy` section with
   appropriate values. When `username` is set, the client uses Basic proxy authentication.

   __Breaking change:__ NTLM proxy authentication and the `soht2.client.proxy.auth` and
   `soht2.client.proxy.domain` properties were removed; leftover keys are ignored. To pass through
   an NTLM proxy, run a local NTLM proxy such as [JNTLM](https://github.com/domax/jntlm) or
   [CNTLM](https://cntlm.sourceforge.net/) and point `soht2.client.proxy` to it. See
   [client tips](doc/tips-client.md#ntlm-proxies).

   The client always talks to the server through Apache HttpClient 5, so
   `soht2.client.max-http-connections` (pool size, total and per route) and
   `spring.http.clients.read-timeout` apply in every mode: direct, through an HTTP proxy, and with
   `disable-ssl-verification`.

   The client automatically sends `X-SOHT2-Client: soht2-client` on tunnel requests so it can
   operate with the server's browser CSRF protection. Do not remove or override this header when
   customizing the client's HTTP transport.

   If you want to use SOCKS5 proxy, just add `-DsocksProxyHost=localhost -DsocksProxyPort=1080` to
   the list of JVM options (see next step) - but set the correct host and port, of course.

   _Be aware that this implementation does not support authentication for SOCKS5 proxy._

   With the duplex transport, the client's HTTP read timeout (60s by default, see
   `spring.http.clients.read-timeout`) and any HTTP proxy between the client and the server must
   allow requests to last longer than the server's `soht2.server.download-hold-timeout` (25s by
   default).
3. Run the client with the following command:
    ```shell
    java -jar soht2-client-X.X.X.jar
    ```
   Or, with SOCKS5 proxy:
    ```shell
    java -DsocksProxyHost=localhost -DsocksProxyPort=1080 -jar soht2-client-X.X.X.jar
    ```
4. If you don't have errors, you should be able to connect to the remote host through the tunnel.
   You can test it by running `telnet localhost ${LOCAL_PORT}` (or whatever local port you defined
   in the configuration) and then trying to connect to the remote host, e.g. in case of SSH:
   `ssh -p ${LOCAL_PORT} user@localhost`.

### Transport

The client supports three tunnel transports, selected with `soht2.client.transport`:

* `duplex` (default) - each session uses two independent HTTP lanes: an upload lane
  (`POST /api/connection/{id}/upload`) that sends local data as soon as it is read, and a download
  lane (`GET /api/connection/{id}/download`) that the server holds open until the remote host sends
  data, closes its connection, or the hold timeout elapses. Both directions flow at the same time
  without client-side polling, so interactive traffic (e.g. SSH) responds within one round trip.
  Each active session uses up to two concurrent HTTP requests, so keep
  `soht2.client.max-http-connections` at least twice the number of expected concurrent sessions.
* `simple` - the original transport: one request per round trip carries both directions, and the
  client polls with the `soht2.client.poll` settings while the session is idle. Final target bytes
  are delivered before graceful EOF; EOF or a target I/O failure terminates the exchange with
  HTTP 410 and closes the session. A healthy target's read timeout still returns an empty success.
* `stream` (opt-in) - after opening the connection, the client upgrades it to a WebSocket at
  `/api/connection/{id}/stream` and both directions flow over that one socket for the whole
  session, with per-session flow control (`soht2.client.stream.receive-window`) and keepalive
  pings (`soht2.client.stream.ping-interval`). The WebSocket uses the JDK `java.net.http` client
  with the same `soht2.client.proxy`, credentials, and `disable-ssl-verification` settings; it
  does not use the Apache HttpClient pool or `spring.http.clients.read-timeout`. Every HTTP proxy
  on the way must support `CONNECT` (for `wss`) or WebSocket upgrades (for `ws`).

Simple mode no longer reports dead target connections as empty successful exchanges. Deploy the
server update first: older clients already terminate on failed exchanges, and successful payload
formats are unchanged. A new client falling back to an older server cannot repair that server's
missing EOF signal. Simple exchanges are not application-retried after failure; a partially
applied request cannot safely be replayed.

Simple mode uses a 1 ms local-read probe after nonempty responses to drain target data promptly.
When both directions are idle, it combines `socket-read-timeout` with the configured poll delay in
a local socket read; local input or EOF wakes that wait immediately. The wait is capped by any
remaining idle-disconnection timeout. No extra reader task or same-session HTTP concurrency is
introduced. Allow at least one HTTP pool slot per concurrently exchanging simple session, plus
headroom for opens and cleanup. Uploads still wait for the same HTTP round trip and the server's
short target-read timeout; remote data arriving during idle backoff still waits for a poll.
Duplex remains the preferred/default transport and its waiting behavior is unchanged.

The server lists its transports in the `X-SOHT2-Transports` header of the open response (e.g.
`simple, duplex, stream`), and the client uses duplex or stream only if it is listed there; a
response without that header means a simple-only server, so the client falls back to `simple`
automatically (logged once at INFO level). **Breaking change:** the former single-value
`X-SOHT2-Transport` header is no longer sent or read, so clients released before the stream
transport fall back to `simple` against a new server, and new clients do the same against an older
server. Upgrade the server and its clients together to keep duplex. To roll back to the
original behavior, for example when a proxy cannot hold long requests, set
`soht2.client.transport: simple`.

With `transport: stream`, the client upgrades only when the server advertises `stream` when the
connection is opened. If the server does not advertise it, or the upgrade fails or exceeds
`soht2.client.stream.handshake-timeout`, the same connection continues with duplex (or simple when
duplex is not advertised either); the first fallback is logged as a warning. See
[client tips](doc/tips-client.md#stream-transport).

Tips & Tricks
-------------

* [SOHT2 Server](doc/tips-server.md)
* [SOHT2 Client](doc/tips-client.md)
