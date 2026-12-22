Tips & Tricks for SOHT2 Client
==============================

<!-- TOC -->
* [Tips & Tricks for SOHT2 Client](#tips--tricks-for-soht2-client)
  * [Prerequisites](#prerequisites)
  * [Create a Client Launcher](#create-a-client-launcher)
  * [Duplex Transport](#duplex-transport)
  * [Simple Transport](#simple-transport)
  * [Stream Transport](#stream-transport)
  * [Local Bind Address](#local-bind-address)
  * [Per-Connection Compression](#per-connection-compression)
  * [NTLM Proxies](#ntlm-proxies)
  * [See Also](#see-also)
<!-- TOC -->

Prerequisites
-------------

All the instructions below assume that you have some of the POSIX-like terminal (Linux, macOS,
etc.). Or, in the case of Windows, you can use:

* [Git Bash](https://git-scm.com/downloads)
* [Cygwin](https://www.cygwin.com/install.html)
* [Windows Subsystem for Linux (WSL)](https://docs.microsoft.com/en-us/windows/wsl/install)

Create a Client Launcher
------------------------

To simplify the process of starting, stopping and status checking of the SOHT2 client, here you can
find the instructions on how to create a simple shell script that can be used as a launcher for the
SOHT2 client.

Suppose you put the `soht2-client-X.X.X.jar` file in the dedicated folder - e.g. `~/soht2-client/`
directory and created the `application-client.yaml` file in the same directory.

Since your `application-client.yaml` file contains credentials for the SOHT2 server, you should
make sure that this file is only accessible by you:

```shell
chmod 600 ~/soht2-client/application-client.yaml
```

I'd recommend making a symlink to the JAR file, so you can update it later without changing the
service script:

```shell
cd ~/soht2-client/
ln -sf soht2-client-X.X.X.jar soht2-client.jar
```

Then copy the script [soht2-client](soht2-client) into the `~/soht2-client/` folder and make it
executable:

```shell
chmod +x ~/soht2-client/soht2-client
```

Make this script available in your `PATH` by creating a symlink to it in your `~/bin/`
directory or any other directory that is in your `PATH`:

```shell
ln -s ~/soht2-client/soht2-client ~/bin/soht2-client
```

Now you can use the `soht2-client` command to start, stop or check the status of the SOHT2 client:

```shell
soht2-client        # Show the script help message
soht2-client start  # Start the SOHT2 client in background
soht2-client status # Show the status of the SOHT2 client
soht2-client stop   # Stop the running SOHT2 client
soht2-client log    # Show the last SOHT2 client log with less pager
```

Once the client is started, you can leave it running in the background. It doesn't produce any
traffic unless some connection is established through it.

Logs are stored in the `~/soht2-client/soht2-client*.log` files, and you can check them for any
issues. Script automatically removes old logs, keeping only files for the last 7 days.

Duplex Transport
----------------

By default, the client uses the duplex transport (`soht2.client.transport: duplex`, see
[README](../README.md#transport)): every tunneled session has its own upload and download HTTP
requests in flight, so data flows in both directions without polling delays.

* **Connection budget.** Each active session uses up to two concurrent HTTP requests to the server,
  one of them held open while the remote host is silent. Keep `soht2.client.max-http-connections`
  (default `100`) at least twice the number of sessions you expect at the same time. The limit
  applies in every mode: direct, through an HTTP proxy, and with SSL verification disabled.
* **Timeouts.** The server holds a download for up to `soht2.server.download-hold-timeout` (`25s` by
  default). The client's HTTP read timeout (`spring.http.clients.read-timeout`, `60s` by default)
  and any HTTP proxy on the way must allow requests to last longer than that. The read timeout
  applies with `soht2.client.proxy` too.
* **Rollback.** If a proxy drops long requests, or anything else goes wrong, set
  `soht2.client.transport: simple` in `application-client.yaml` to use the original
  request-per-round-trip transport. The client also falls back to `simple` automatically when the
  open response does not list `duplex` in `X-SOHT2-Transports` (older servers send no such header,
  so upgrade the server and clients together).

Simple Transport
----------------

In simple mode, target EOF or target I/O failure is terminal (HTTP 410). The server delivers final
bytes before graceful EOF. Upgrade the server first: updating only the client cannot fix an older
server that hides EOF in empty successful responses.

The client closes its local socket before waiting for remote cleanup after a failed exchange,
local I/O failure, idle expiration, or shutdown. A slow DELETE therefore does not keep that local
connection open. Local EOF also ends the entire tunnel; independent TCP half-close semantics are
not supported. Failed exchanges are not application-retried because their bytes may already have
been applied at the target.

During an active download, a 1 ms local-read probe replaces the normal 100 ms wait between
responses. When idle, the client waits for local input for up to `socket-read-timeout` plus the
current `soht2.client.poll` delay (default maximum backoff: 1 second). Input or EOF wakes the wait;
an enabled `disconnect-on-idle-timeout` caps it. Empty responses do not count as traffic.

Keep `max-http-connections` (default `100`) large enough for simultaneously exchanging sessions
and connection opens/cleanup: `simple` uses one in-flight exchange per session, not two lanes.
Increasing the pool cannot eliminate per-session round-trip waits. The server still waits up to
`soht2.server.socket-read-timeout` when the target is silent, and target data arriving during
client idle backoff waits for the next poll. 

Simple exchanges are not application-retried after failure; a partially applied request cannot
safely be replayed.

Prefer duplex when the intervening proxy supports it.

Stream Transport
----------------

The opt-in stream transport (`soht2.client.transport: stream`, see
[README](../README.md#transport)) carries both directions of a session over one WebSocket:

* **When to use.** Use it when the network path allows WebSockets and you want one long-lived
  socket per session instead of duplex's two HTTP lanes, e.g. for many concurrent interactive
  sessions. Stay with duplex when a proxy drops or buffers WebSocket traffic.
* **Proxy requirements.** The WebSocket is opened by the JDK `java.net.http` client, not Apache
  HttpClient. It uses `soht2.client.proxy` (Basic authentication only), the server credentials,
  and `disable-ssl-verification`, but not `max-http-connections`,
  `spring.http.clients.read-timeout`, or `-DsocksProxyHost`. For `https` server URLs the proxy must
  allow `CONNECT`; for `http` URLs it must pass WebSocket upgrades. Proxy idle timeouts must exceed
  `soht2.client.stream.ping-interval` (`20s` by default).
* **Keepalive.** The client pings after `ping-interval` without sending anything and closes the
  session when the server sends nothing for twice that interval. Pings do not count as traffic
  for `disconnect-on-idle-timeout`.
* **Memory.** Each session buffers at most `soht2.client.stream.receive-window` (`1MB` by default)
  of server data that the local application has not read yet, so the worst case is the number of
  concurrent sessions × `receive-window`. A slow local reader slows only its own session.
* **Compression.** With `gzip` or `deflate`, the client compresses its messages of at least
  `min-request-size`; the server sends data uncompressed.
* **Fallback.** If the server does not advertise `stream`, or the upgrade fails or takes longer
  than `soht2.client.stream.handshake-timeout` (`10s` by default), the same connection continues
  with duplex (or simple, if duplex is not available either). The first fallback is logged as a
  warning, later ones at DEBUG level. A stream that breaks after the upgrade is not resumed: the
  local connection is closed, and the application reconnects.
* **JVM-wide settings.** When a proxy username is set, the client enables Basic authentication for
  proxy tunneling (`jdk.http.auth.tunneling.disabledSchemes`); when `disable-ssl-verification` is
  set, it disables hostname verification for the JDK HTTP client
  (`jdk.internal.httpclient.disableHostnameVerification`). Both apply to the whole JVM.

Local Bind Address
------------------

Each connection's local port is bound to `127.0.0.1` by default
(`soht2.client.connections[].local-host`), so only applications on the same machine can use the
tunnel with your SOHT2 credentials.

* **Sharing a tunnel with other hosts or containers.** To let other machines, Docker containers,
  or WSL reach the tunnel, bind that connection to all interfaces:
  ```yaml
  soht2.client.connections:
  - local-host: 0.0.0.0             # or :: for both IPv4 and IPv6 on dual-stack systems
    local-port: 2222
    remote-host: ${REMOTE_HOST}
    remote-port: 22
  ```
  The client logs a warning for every port that accepts connections from other hosts. Anyone who
  can reach that port uses the tunnel with your credentials, so restrict it with a firewall.
* **IPv6-only `localhost`.** Some applications resolve `localhost` to `::1` only and then get
  "connection refused". Either connect to `127.0.0.1` explicitly, or set `local-host: ::1` for
  that connection.
* **Invalid address.** The client fails to start if `local-host` cannot be resolved.

Per-Connection Compression
--------------------------

Compression is configured separately for each connection
(`soht2.client.connections[].compression`), because its value depends on the traffic:

* **Encrypted or already compressed streams** (SSH, TLS/HTTPS, RDP, archives, media) gain nothing:
  their bytes look random, so gzip/deflate cannot shrink them and only cost CPU on both ends.
  Leave such connections without a `compression` block (the default is `type: none`).
* **Plain-text protocols** (HTTP, SQL, LDAP, SMTP, etc.) often compress well, so `gzip` may save
  bandwidth on slow links.

```yaml
soht2.client.connections:
- local-port: 2222                  # SSH: no compression (default)
  remote-host: ${SSH_HOST}
  remote-port: 22
- local-port: 8080                  # Plain HTTP: compress requests and responses
  remote-host: ${HTTP_HOST}
  remote-port: 80
  compression:
    type: gzip                      # none, gzip, deflate
    min-request-size: 2KB           # Smaller requests are sent uncompressed
```

With `deflate`, only client requests are compressed; with `gzip`, both client requests and server
responses are.

__Migration from older versions.__ The top-level `soht2.client.compression` block is no longer used
and is silently ignored. Move it under each connection that should use compression:

```yaml
# Before
soht2.client:
  compression:
    type: gzip
  connections:
  - local-port: 8080
    remote-host: ${HTTP_HOST}
    remote-port: 80

# After
soht2.client:
  connections:
  - local-port: 8080
    remote-host: ${HTTP_HOST}
    remote-port: 80
    compression:
      type: gzip
```

NTLM Proxies
------------
The client supports only Basic proxy authentication. When `soht2.client.proxy.username` is set,
the client sends Basic credentials to the proxy; otherwise, it uses the proxy without
authentication.

To go through a corporate proxy that requires NTLM, run a local NTLM proxy, such as
[JNTLM](https://github.com/domax/jntlm) or [CNTLM](https://cntlm.sourceforge.net/), on the
client machine. It authenticates to the upstream NTLM proxy on your behalf and exposes a plain
HTTP proxy on a local port:

1. Install JNTLM or CNTLM and configure it with the corporate proxy as its upstream, plus your
   domain, username, and password (see the project's documentation).
2. Start it so that it listens on a local port, for example `127.0.0.1:3128`.
3. Point the SOHT2 client to the local proxy in `application-client.yaml`:
   ```yaml
   soht2.client:
     proxy:
       host: 127.0.0.1
       port: 3128
       # username/password only if the local proxy itself requires Basic authentication
   ```
4. Remove the `auth: ntlm` and `domain` keys left over from older client versions; they are
   ignored.

See Also
--------

- [README](../README.md)
- [SOHT2 Server Tips & Tricks](tips-server.md)
