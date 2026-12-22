Tips & Tricks for SOHT2 Server
==============================

<!-- TOC -->
* [Tips & Tricks for SOHT2 Server](#tips--tricks-for-soht2-server)
  * [Create a Systemd Service](#create-a-systemd-service)
  * [SOHT2 Server Port](#soht2-server-port)
  * [Change Context Path](#change-context-path)
  * [Fast Reset](#fast-reset)
  * [Alternative Database](#alternative-database)
  * [Web Consoles](#web-consoles)
    * [Active Connections Paging](#active-connections-paging)
    * [Connection History Query](#connection-history-query)
  * [Authentication Cache](#authentication-cache)
  * [Duplex Transport](#duplex-transport)
  * [Stream Transport](#stream-transport)
  * [WebSocket Connection Signals](#websocket-connection-signals)
  * [Actuator Endpoints](#actuator-endpoints)
  * [CORS for UI Development](#cors-for-ui-development)
  * [Tunnel Request Size](#tunnel-request-size)
  * [See Also](#see-also)
<!-- TOC -->

Create a Systemd Service
------------------------

In case if you start the SOHT2 server on a Linux (e.g., EC2 instance), you can create a systemd
service to manage it. Suppose you put the `soht2-server-X.X.X.jar` file in the `/opt/soht2`
directory.

I'd recommend making a symlink to the JAR file, so you can update it later without changing the
service configuration:

```shell
cd /opt/soht2
ln -sf soht2-server-X.X.X.jar soht2-server.jar
```

Create an environment file `/opt/soht2/soht2-server.env` with the following content,
where you need to replace the `SOHT2_SERVER_*` variables with your actual values:

```shell
JAVA_OPTS="-Xmx1g -server -Djava.awt.headless=true"       # Java options for the SOHT2 server
SOHT2_SERVER_DATABASEPATH="/opt/soht2/soht2"              # Path to the database file
SOHT2_SERVER_OPENAPISERVERURL="https://soht2.example.com" # Public URL of the SOHT2 server
SOHT2_SERVER_ADMINUSERNAME="admin"                        # Username for the admin user
SOHT2_SERVER_DEFAULTADMINPASSWORD="password"              # Password for the admin user
```

Make sure the environment file is available to the service user only (e.g., `ec2-user`):

```shell
chown ec2-user:ec2-user /opt/soht2/soht2-server.env
chmod 600 /opt/soht2/soht2-server.env
```

Then login as a root and create the file `/etc/systemd/system/soht2-server.service` with the
following content:

```properties
[Unit]
Description=SOHT2 Server Service
After=syslog.target network.target

[Service]
EnvironmentFile=/opt/soht2/soht2-server.env
User=ec2-user
WorkingDirectory=/opt/soht2
ExecStart=/usr/bin/java $JAVA_OPTS -jar /opt/soht2/soht2-server.jar
SuccessExitStatus=143
TimeoutStopSec=10
Restart=on-failure
RestartSec=5
SyslogIdentifier=soht2-server

[Install]
WantedBy=multi-user.target
```

Then enable and run the service:

```shell
sudo systemctl enable soht2-server.service
sudo systemctl start soht2-server.service
sudo systemctl daemon-reload
```

To get the service logs, you can use the following command:

```shell
journalctl -u soht2-server -f
```

SOHT2 Server Port
-----------------

By default, the SOHT2 server listens on port `8080`. If you need to change this port, you can add
the following lines to the `application-server.yaml` file:

```yaml
server:
  port: 8080 # Change this to your desired port number
```

Or, as an alternative, you can set the `SERVER_PORT` environment variable in the
`/opt/soht2/soht2-server.env` file for systemd service:

```shell
SERVER_PORT=8080 # Change this to your desired port number
```

Change Context Path
-------------------

In case if you want to access to your SOHT2 server from a different context path (e.g., `/soht2`) to
make it publicly accessible by URL like `https://example.com/soht2`, you may do two things:

1. Change the context path in the `application-server.yaml` file:
   ```yaml
   server:
     servlet:
       context-path: /soht2
   ```
   or, as an alternative, set the `SERVER_SERVLET_CONTEXTPATH` environment variable:
   ```shell
   SERVER_SERVLET_CONTEXTPATH="/soht2"
   ```
2. If you are using a reverse proxy (like Nginx or Apache), you can configure it to forward requests
   from the desired context path to the SOHT2 server.

   E.g., for Nginx add the following configuration:
    ```nginx configuration
    location /soht2/ {
      proxy_pass http://localhost:8080/soht2/;

      # Required for WebSocket support
      proxy_http_version 1.1;
      proxy_set_header Upgrade $http_upgrade;
      proxy_set_header Connection "upgrade";
      proxy_read_timeout 3600s;
      proxy_send_timeout 3600s;
  
      # Standard proxy headers
      proxy_set_header X-Real-IP $remote_addr;
      proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
      proxy_set_header Host $host;
      proxy_set_header X-Forwarded-Proto "https";
    }
    ```
   or, for Apache Httpd:
    ```apache configuration
    <Location "/soht2/">
      # Proxy HTTP and WebSocket traffic (Apache 2.4.47+)
      ProxyPass "http://localhost:8080/soht2/" upgrade=websocket timeout=3600
      ProxyPassReverse "http://localhost:8080/soht2/"
  
      # Forwarded headers
      ProxyPreserveHost On
      RequestHeader set X-Forwarded-Proto "https"
      RequestHeader set X-Real-IP "%{REMOTE_ADDR}s"
      # Note: Apache automatically sets X-Forwarded-For, X-Forwarded-Host, and X-Forwarded-Server
    </Location>
    ```

That way, you can access the SOHT2 server at `https://example.com/soht2/api/connection`, and it
allows all the UI components to work correctly.

Fast Reset
----------

If you need to reset the SOHT2 server quickly, you can delete the database file specified in the
`soht2.server.database-path` property in the `application-server.yaml` file (it has the `.mv.db`
extension - e.g. `soht2.mv.db`) and restart service. This will remove all users and connection
history, allowing you to start fresh.

_However, be cautious as this action is irreversible and will delete all stored data._

Alternative Database
--------------------

If you want to use a different database instead of the default H2DB, you can configure it like that:

1. Make sure your database has a JDBC driver, and a database is available from the SOHT2 server.
2. Download the corresponding JDBC driver and put it into the directory where SOHT2 running user can
   reach it — e.g., to the same folder as the SOHT2 server JAR file.
3. Update the `application-server.yaml` file with the following content:
    ```yaml
    spring:
      datasource:
        url: ${MY_DATABASE_URL} # e.g., jdbc:mysql://localhost:3306/my_db
        username: "my_user"
        password: "my_password"
    ```
   or define the corresponding environment variables:
    ```shell
    SPRING_DATASOURCE_URL="jdbc:mysql://localhost:3306/my_db"
    SPRING_DATASOURCE_USERNAME="my_user"
    SPRING_DATASOURCE_PASSWORD="my_password"
    ```
4. Create a `loader.properties` file in the same directory where SOHT2 server JAR is placed and put
   there the following content:
    ```properties
    loader.path=/path/to/your/jdbc/jars/
    ```
   The `/path/to/your/jdbc/jars/` may be a relative path in case if you're sure that you run the
   SOHT2 server from the correct working folder.
5. Run the SOHT2 server as usual.

Web Consoles
------------

In addition to the API, SOHT2 server provides the web consoles for managing users and connections:

1. SOHT2 UI
    - URL: `https://${SOHT2_SERVER}/`
    - This console allows you to manage users and connections and view connection history.
2. Swagger UI
    - URL: `https://${SOHT2_SERVER}/swagger-ui`
    - This console provides an interactive interface for the SOHT2 server API, allowing you to test
      endpoints and view API documentation.

Both UIs are available only for authenticated users. Features like user management, connection
management, and viewing connection history are accessible through the SOHT2 UI, while the Swagger UI
is primarily for API exploration and testing. The set of available actions and exposed data depends 
on the user's role.

### Active Connections Paging

A client used as a proxy (e.g. forwarding a remote Squid port) can hold thousands of simultaneous
connections, so the **Connections** screen pages active connections on the server, like
**History** does:

* The table shows page navigation and the total row count; it defaults to 50 rows per page, with
  20, 50, and 100 available. Only the selected page is downloaded.
* Sorting (newest opened first by default) and the existing text, numeric, and opened-date filters
  apply to all of the user's visible connections before a page is selected. Changing the sort,
  filter, or page size returns to the first page; filter edits are applied after a short pause.
* Manual refresh, automatic refresh (every 5 seconds), and connection close keep the current page
  and query. Active connections churn constantly, so rows can shift between pages between
  refreshes; if the current page no longer exists, the table moves to the last valid page, or shows
  an empty first page when nothing matches.
* Page, size, sort, filter, column visibility, and auto-refresh are kept while switching tabs.

The UI uses `GET /api/connection/active`. Administrators see all connections; other users see only
their own, including in totals. Parameters:

| Parameter                                      | Meaning                                                                                                                                                         |
|------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `pg`                                           | Zero-based page number (default `0`).                                                                                                                           |
| `sz`                                           | Page size, `1`..`1000` (default `50`).                                                                                                                          |
| `sort`                                         | One `field[:asc\|desc]` (default `openedAt:desc`); fields: `id`, `username`, `clientHost`, `targetHost`, `targetPort`, `openedAt`, `bytesRead`, `bytesWritten`, `transport`. |
| `filterField`, `filterOperator`, `filterValue` | Optional single filter; repeat `filterValue` for `isAnyOf`. Dates are local `yyyy-MM-ddTHH:mm`.                                                                 |

`transport` is the mode the server observed for the connection: `simple`, `duplex`, or `stream`.
It is missing until the first data request or stream attach, and the UI shows such rows as `—`.
Filter it as text, e.g. `filterField=transport&filterOperator=isAnyOf&filterValue=simple&filterValue=stream`.

Invalid paging, sorting, or filtering returns HTTP 400 instead of an unfiltered list. The
response is a page object:

```json
{
  "data": [ { "id": "…", "user": { "username": "alice" }, "targetHost": "squid", "targetPort": 3128, "transport": "duplex" } ],
  "paging": { "pageNumber": 0, "pageSize": 50, "sorting": [ { "field": "openedAt", "direction": "DESC" } ] },
  "totalItems": 1234,
  "totalPages": 25
}
```

**Deprecated:** `GET /api/connection` still returns the full, unpaged array of active connections
and keeps working unchanged for compatibility; no removal date is set. It is marked deprecated in
the OpenAPI document. To migrate, call `GET /api/connection/active?pg=0&sz=100`, read the
connections from `data`, and request further pages (`pg=1`, `pg=2`, …) while `pg + 1 < totalPages`
if you really need all of them.

### Connection History Query

The **History** screen uses `GET /api/connection/history`. Besides the text (`un`, `id`, `ch`,
`th`), target port (`tp`), and date (`oa`, `ob`, `ca`, `cb`) filters, it accepts `tr` to keep only
connections that used the given transport modes. Repeat `tr` for several modes; values are
case-insensitive (`simple`, `duplex`, `stream`), and any other value returns HTTP 400. History
recorded before the server started tracking modes has no mode and never matches `tr`.

Authentication Cache
--------------------

The SOHT2 client authenticates every tunnel request with HTTP Basic credentials, and verifying a
BCrypt password hash on each request is expensive. To avoid that, the server remembers
successfully verified credentials for `soht2.server.user-cache-ttl` (default `PT10M`, at most
1000 users) - the same TTL as the user cache.

* Only an HMAC fingerprint of the password is kept in memory, keyed with a random per-process
  secret; plaintext passwords are never stored.
* Failed logins are never cached, so a wrong password always goes through the full check.
* Updating, deleting a user, or changing a password evicts the cached entry immediately; role
  changes apply on the next request.
* A shorter `user-cache-ttl` limits how long verified credentials are reused, at the cost of more
  password hash checks.

Duplex Transport
----------------

The server supports the duplex transport used by default by the SOHT2 client (see
[README](../README.md#transport)) along with the original simple one. With duplex, every active
session has an upload request and a download request; the server holds the download until the
remote host sends data, closes its connection, or `soht2.server.download-hold-timeout` (default
`PT25S`) elapses.

* **Proxies.** A reverse proxy in front of the server must allow requests to last longer than the
  hold timeout - e.g. Nginx `proxy_read_timeout` (default `60s`) or Apache `ProxyTimeout`. If you
  have to use a shorter proxy timeout, lower `download-hold-timeout` below it.
* **Capacity.** Each active duplex session has up to two concurrent requests on the server, one of
  them waiting for data. The server handles requests on virtual threads, so a held download is
  cheap, but count two HTTP connections per session when sizing proxies and load balancers.
* **Rollback.** Clients can switch back to the original transport with
  `soht2.client.transport: simple`; no server change is needed.
* **Target connections.** Opening a tunnel waits up to `soht2.server.target-connect-timeout`
  (default `PT10S`) for the target host to accept the connection. Lower it to fail fast on
  unreachable targets; raise it for slow networks.
* **Buffer size.** `read-buffer-size` (default `1MB` on server and client) caps the data per
  request. Bursts already waiting on the socket are combined into one request, up to this size.

Stream Transport
----------------

The server also supports the opt-in `stream` transport (`soht2.client.transport: stream`), which
carries both directions of a session over one WebSocket. The client opens the connection with the
usual `POST /api/connection` (whose response lists `X-SOHT2-Transports: simple, duplex, stream`)
and then upgrades at `/api/connection/{id}/stream`.

* **Handshake.** The upgrade is a `GET` under `/api/**`, so it requires the tunnel user's HTTP
  Basic credentials and the `X-SOHT2-Client: soht2-client` header. It is rejected without switching
  protocols with `401` (no credentials), `403` (missing client header or another user's
  connection), `400` (unsupported `X-SOHT2-Stream-Encoding`), `410` (unknown or closed connection),
  or `409` (the connection already carried simple/duplex requests or a stream). Once a stream is
  attached, simple and duplex requests for that connection are answered with `409`.
* **Close codes.** `1000` with reason `eos` after the final target bytes when the target closes;
  `1001` when the connection is closed on the server (e.g. by an administrator) or the client sent
  nothing, not even pings, for `soht2.server.abandoned-connections.timeout`; `1002` on a protocol
  violation; `1009` when a message, or its decompressed content, exceeds
  `soht2.server.max-request-size` (none of its bytes reach the target); `1011` on a target I/O
  failure. A session is never resumed; the client closes its local connection.
* **Flow control.** The server sends target data only within the receive window granted by the
  client (`soht2.client.stream.receive-window`), in messages of at most `read-buffer-size`.
* **Reverse proxies.** Allow WebSocket upgrades on `/api/connection/*/stream` (e.g. Nginx
  `proxy_http_version 1.1` with `proxy_set_header Upgrade $http_upgrade` and
  `proxy_set_header Connection "upgrade"`), and keep the proxy's idle timeout (e.g. Nginx
  `proxy_read_timeout`) above the client's `soht2.client.stream.ping-interval` (default `PT20S`).
  If upgrades are blocked, clients fall back to duplex on the same connection.
* **Capacity.** Each stream session holds one network connection and one virtual thread on the
  server, instead of up to two HTTP requests with duplex.

WebSocket Connection Signals
----------------------------

The UI receives connection change signals over WebSocket so open, close, and data transfer
events refresh the connections table without polling. The client requests a single-use ticket from
`POST /api/ws-ticket` and opens the WebSocket at `/ws/connections?ticket=...`.

* Tickets are single-use and expire after `soht2.server.ws-ticket-ttl` (default `PT30S`). Expired
  or reused tickets are rejected during the handshake.
* The handshake requires an authenticated user; anonymous ticket requests and handshakes are
  rejected.
* Handshakes from a different origin than the server (e.g. the UI in dev mode) require the origin
  in `soht2.server.cors.allowed-origins`; same-origin handshakes are always allowed.
* Reverse proxies in front of the server must allow WebSocket upgrades; keep proxy timeouts and
  upgrade headers enabled (e.g. Nginx `proxy_read_timeout` and `proxy_set_header Upgrade ...`).
  Proxies may still close an established WebSocket when their idle timeout elapses; the UI then
  re-establishes it immediately, retrying once after 5 seconds before falling back to manual
  refresh, so a page reload is not required.
* Signals carry no connection data (`{"type":"connections-changed"}`); the UI reloads the table
  instead. Administrators receive signals for every connection, other users only for their own.
* Besides opening and closing, an active connection signals a transfer change when its displayed
  `bytesRead` or `bytesWritten` total changes, compared after formatting both values the way the
  UI does (e.g. `1.13 KiB`). Byte changes that do not alter the displayed values send nothing.
* Transfer signals of one connection are spaced at least
  `soht2.server.live-transfer-update-interval` apart (default `PT1S`, at least 1 millisecond):
  ```yaml
  soht2.server.live-transfer-update-interval: PT5S
  ```
  The server samples active connections periodically at that interval, so a change can be reported
  up to about one more interval later. A change made during the cooldown is still reported after it
  ends, even if the traffic has stopped. Opening and closing signals never wait for this interval.
* Signaling is isolated from tunnel traffic: tunnel threads only queue a signal, while formatting,
  comparison, and WebSocket sends run on dedicated background threads. Signals are informational:
  they are coalesced per subscriber, may be delayed or dropped, and a slow or stuck browser is
  disconnected without affecting tunnels.
* The client coalesces signals into at most one table reload per 750ms window. The window is not
  reset by further signals, so a sustained signal stream still refreshes the table periodically.
  While the user interacts with filters or menus, or a reload is still in flight, refreshes are
  deferred rather than dropped: one pending refresh runs once that ends, without waiting for
  another signal and without dropping the socket. Any reload that starts after a signal (for
  example, one triggered by applying a filter) also satisfies it.

Actuator Endpoints
------------------

By default, only the actuator `health` endpoint is exposed. It is available without
authentication (e.g. for load balancer probes) and returns the overall status without details:

```shell
curl https://${SOHT2_SERVER}/actuator/health   # {"status":"UP"}
```

To expose more endpoints, list them in `application-server.yaml`. Every actuator endpoint other
than `health` requires a user with the `ADMIN` role:

```yaml
management.endpoints.web.exposure.include: health,info,metrics
```

```shell
curl -u "${SOHT2_USR}:${SOHT2_PWD}" https://${SOHT2_SERVER}/actuator/metrics
```

Avoid exposing sensitive endpoints such as `heapdump` or `env` on public servers.

CORS for UI Development
-----------------------

Cross-origin access is disabled by default. To run the UI in development mode (`npm run dev`)
against a remote server, allow the Vite dev server origin:

```yaml
soht2.server.cors.allowed-origins:
  - http://localhost:5173
```

Only listed origins get CORS access; credentials are not allowed for cross-origin requests. The
same list also governs the WebSocket handshake origin (see
[WebSocket Connection Signals](#websocket-connection-signals)).

Tunnel Request Size
-------------------

Tunnel upload and exchange request bodies are limited by `soht2.server.max-request-size`
(default `4MB`), both as received and after decompression. Larger requests are rejected with
`413` without writing anything to the remote host, and the session stays open. Keep the client's
`soht2.client.read-buffer-size` (default `1MB`) below this limit.

See Also
--------

- [README](../README.md)
- [SOHT2 Client Tips & Tricks](tips-client.md)
