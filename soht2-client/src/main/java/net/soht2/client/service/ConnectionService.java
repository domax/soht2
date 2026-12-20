/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.client.service;

import static java.util.Optional.ofNullable;
import static java.util.concurrent.CompletableFuture.runAsync;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static net.soht2.common.util.AuxUtil.readAvailable;

import io.vavr.control.Try;
import jakarta.annotation.PreDestroy;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.client.config.Soht2ClientProperties;
import net.soht2.client.config.Soht2ClientProperties.HostProperties;
import net.soht2.client.service.Soht2Client.OpenResult;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2Protocol.TransportType;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Service responsible for managing connections to SOHT2 servers. It handles starting and stopping
 * connections, as well as data exchange between client and server.
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class ConnectionService {

  private static final String ERR_CONN_RESET = "Connection reset";
  private static final Duration DUPLEX_WAKE_INTERVAL = Duration.ofSeconds(1);

  private final Soht2ClientProperties soht2ClientProperties;
  private final Soht2Client soht2Client;
  private final PollStrategy pollStrategy;
  private final ExecutorService threadExecutor;

  private final AtomicBoolean isRunning = new AtomicBoolean();
  private final AtomicBoolean isFallbackLogged = new AtomicBoolean();
  private final AtomicBoolean isStreamFallbackLogged = new AtomicBoolean();
  private final Map<UUID, SessionState> sessions = new ConcurrentHashMap<>();
  private final Set<ServerSocket> serverSockets = ConcurrentHashMap.newKeySet();
  private volatile CompletableFuture<Void> listeners = // NOSONAR java:S3077
      CompletableFuture.completedFuture(null);

  /**
   * Starts connections to the specified hosts defined in the client properties.
   *
   * @return a {@link CompletableFuture} that completes when all connections are started
   */
  public CompletableFuture<Void> startConnections() {
    return startConnections(null);
  }

  /**
   * Starts connections to the specified hosts defined in the client properties.
   *
   * @param socketOpenedCallback a callback that is invoked when a socket connection is opened
   * @return a {@link CompletableFuture} that completes when all connections are started
   */
  public CompletableFuture<Void> startConnections(
      @Nullable Consumer<HostProperties> socketOpenedCallback) {
    isRunning.set(true);
    listeners =
        CompletableFuture.allOf(
                soht2ClientProperties.getConnections().stream()
                    .map(
                        host -> runAsync(() -> connect(host, socketOpenedCallback), threadExecutor))
                    .toArray(CompletableFuture[]::new))
            .thenRun(() -> {
              isRunning.set(false);
              log.info("startConnections: terminated");
            });
    return listeners;
  }

  /**
   * Gratefully stops all active connections and releases the local ports. The shared thread
   * executor is left running so that connections can be started again; it is shut down together
   * with the application context.
   */
  @PreDestroy
  public void stopConnections() {
    isRunning.set(false);
    serverSockets.forEach(serverSocket -> Try.run(serverSocket::close));
    serverSockets.clear();
    Try.run(() -> listeners.get(5, TimeUnit.SECONDS))
        .onFailure(e ->
            log.atWarn()
                .setMessage("stopConnections: listeners not stopped - {}")
                .addArgument(e::toString)
                .log());
    sessions.values().stream()
        .filter(state -> closeLocalSession(state, "shutdown", new IOException("Client stopped")))
        .map(state -> state.connection.id())
        // All closeLocalSession should be done before closing the server connections,
        // so that the download lane is released and the server can close the connection.
        .toList()
        .forEach(soht2Client::close);
  }

  /**
   * Checks if a server connection is open for the given connection ID.
   *
   * @param connectionId the unique identifier of the connection
   * @return true if the server connection is open, false otherwise
   */
  public boolean isSessionClosed(UUID connectionId) {
    return !sessions.containsKey(connectionId);
  }

  /**
   * Binds a server socket on the local port of the specified host once and keeps accepting incoming
   * connections while the service is running. Each accepted connection is served on its own task.
   *
   * @param host the properties of the host to connect to
   * @param socketOpenedCallback an optional callback that is invoked when the server socket is
   *     bound
   */
  void connect(HostProperties host, @Nullable Consumer<HostProperties> socketOpenedCallback) {
    log.info("connect: host={}", host);

    try (val serverSocket = new ServerSocket()) {
      serverSocket.bind(
          new InetSocketAddress(InetAddress.getByName(host.getLocalHost()), host.getLocalPort()));
      log.info("connect: listening on {}", serverSocket.getLocalSocketAddress());
      if (serverSocket.getInetAddress().isAnyLocalAddress())
        log.warn(
            "connect: port {} accepts connections from other hosts (local-host={})",
            host.getLocalPort(),
            host.getLocalHost());
      serverSockets.add(serverSocket);
      log.debug("connect: serverSocket={}", serverSocket);
      ofNullable(socketOpenedCallback).ifPresent(cb -> cb.accept(host));

      while (isRunning.get()) if (!serveAsync(host, serverSocket)) break;
      serverSockets.remove(serverSocket);
    } catch (Exception e) {
      if (e instanceof BindException && "Address already in use".equals(e.getMessage())) {
        log.atWarn()
            .setMessage("connect: interrupted with exception: {}")
            .addArgument(e::toString)
            .log();
        isRunning.set(false);
      } else log.atError().setMessage("connect: {}").addArgument(e::toString).setCause(e).log();
    }
    log.info("connect: stopped host={}", host);
  }

  /**
   * Accepts an incoming connection on the server socket and serves it asynchronously. If the
   * service is no longer running, the connection is not accepted.
   *
   * @param host the properties of the host to connect to
   * @param serverSocket the server socket to accept connections on
   * @return {@code true} if the connection was accepted and served, {@code false} if the service is
   *     no longer running
   */
  boolean serveAsync(HostProperties host, ServerSocket serverSocket) {
    try {
      val socket = serverSocket.accept();
      log.debug("serveAsync: socket={}", socket);
      runAsync(() -> serve(host, socket), threadExecutor);
    } catch (Exception e) {
      if (!isRunning.get()
          || serverSocket.isClosed()
          || e instanceof RejectedExecutionException
          || e instanceof SocketException && "Closed by interrupt".equals(e.getMessage())) {
        log.atWarn()
            .setMessage("serveAsync: interrupted with exception: {}")
            .addArgument(e::toString)
            .log();
        return false;
      }
      log.atError().setMessage("serveAsync: {}").addArgument(e::toString).setCause(e).log();
    }
    return true;
  }

  /**
   * Opens a tunnel for the accepted local socket and exchanges data until the session ends. The
   * local socket is always closed afterward, including when the tunnel cannot be opened.
   *
   * @param host the properties of the host the socket was accepted for
   * @param socket the accepted local socket
   */
  void serve(HostProperties host, Socket socket) {
    try (socket) {
      socket.setSoTimeout(socketTimeoutMillis(soht2ClientProperties.getSocketReadTimeout()));
      socket.setKeepAlive(true);
      socket.setTcpNoDelay(true);

      val opened = soht2Client.open(host.getRemoteHost(), host.getRemotePort()).get();
      val state =
          SessionState.builder()
              .host(host)
              .connection(opened.connection())
              .socket(socket)
              .in(socket.getInputStream())
              .out(socket.getOutputStream())
              .build();
      sessions.put(state.connection.id(), state);
      log.debug("serve: connection={}", state.connection);

      if (!isRunning.get()) closeSession(state, "shutdown", new IOException("Client stopped"));
      else if (isStream(opened) && stream(state)) log.debug("serve: stream ended");
      else if (isDuplex(opened)) duplex(state);
      else exchange(state);
    } catch (Exception e) {
      log.atError().setMessage("serve: {}").addArgument(e::toString).setCause(e).log();
    }
  }

  /**
   * Exchanges data between the client and server for the given session state using the simple
   * transport: one request per round trip carries both directions, with client-side polling.
   *
   * @param state the session state containing connection and I/O streams
   */
  @SuppressWarnings({"java:S3776", "java:S1141"})
  void exchange(SessionState state) {
    val connectionId = state.connection.id();
    val bufferSize = (int) soht2ClientProperties.getReadBufferSize().toBytes();
    val buffer = new byte[bufferSize];
    var readTimeout = socketTimeoutMillis(soht2ClientProperties.getSocketReadTimeout());
    var appliedTimeout = -1;

    while (sessions.containsKey(connectionId)) {
      try {
        val waitMillis = simpleWaitMillis(state, readTimeout);
        if (state.socket != null && appliedTimeout != waitMillis) {
          state.socket.setSoTimeout(waitMillis);
          appliedTimeout = waitMillis;
        }

        final int readSize =
            Try.of(() -> readAvailable(state.in, buffer, state.in.read(buffer)))
                .recover(SocketTimeoutException.class, 0)
                .filter(size -> size >= 0, () -> new EOFException("Local end-of-stream"))
                .get();

        if (!sessions.containsKey(connectionId)) break;
        val response =
            soht2Client
                .exchange(
                    connectionId,
                    state.host.getCompression(),
                    readSize < bufferSize ? Arrays.copyOf(buffer, readSize) : buffer)
                .get();
        if (response.length > 0) {
          state.out.write(response);
          state.out.flush();
        }
        readTimeout = nextSimpleReadTimeout(state, readSize, response.length);
        checkIdleTimeout(state);
      } catch (Exception e) {
        closeSession(state, "exchange", e);
      }
    }
  }

  int nextSimpleReadTimeout(SessionState state, int uploaded, int downloaded) {
    val base = socketTimeoutMillis(soht2ClientProperties.getSocketReadTimeout());
    if (uploaded > 0 || downloaded > 0) {
      state.emptyExchangeCount.set(0);
      state.lastTrafficNanos.set(System.nanoTime());
      return downloaded > 0 ? 1 : base;
    }
    val delay = pollStrategy.getDelay(state.emptyExchangeCount.getAndIncrement());
    val delayMillis = delay.isZero() ? 0 : socketTimeoutMillis(delay);
    return (int) Math.min(Integer.MAX_VALUE, (long) base + delayMillis);
  }

  @SuppressWarnings("java:S3358")
  static int socketTimeoutMillis(Duration duration) {
    return duration.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) >= 0
        ? Integer.MAX_VALUE
        : (int) Math.max(1, duration.isNegative() ? 0 : duration.toMillis());
  }

  int simpleWaitMillis(SessionState state, int requestedMillis) {
    val idleTimeout = soht2ClientProperties.getDisconnectOnIdleTimeout();
    if (idleTimeout.isZero()) return requestedMillis;
    val elapsed = Duration.ofNanos(System.nanoTime() - state.lastTrafficNanos.get());
    return Math.min(requestedMillis, socketTimeoutMillis(idleTimeout.minus(elapsed)));
  }

  /**
   * Whether to try the stream transport: it is configured and the server advertised it on open. A
   * fallback because of a server without stream support is logged once as a warning.
   *
   * @param opened the result of opening the connection
   * @return {@code true} to try the stream upgrade
   */
  boolean isStream(OpenResult opened) {
    if (soht2ClientProperties.getTransport() != TransportType.STREAM) return false;
    if (opened.stream()) return true;
    logStreamFallback(opened.connection().id(), "the server does not support it");
    return false;
  }

  private void logStreamFallback(UUID connectionId, String reason) {
    val message = "stream: id={} - {}, falling back to duplex or simple";
    if (isStreamFallbackLogged.compareAndSet(false, true)) log.warn(message, connectionId, reason);
    else log.debug(message, connectionId, reason);
  }

  /**
   * Upgrades the session to a stream WebSocket within {@code soht2.client.stream.handshake-timeout}
   * and, when it succeeds, tunnels the session over it until the session ends.
   *
   * @param state the session state containing connection and I/O streams
   * @return {@code true} if the stream session ran; {@code false} if the upgrade failed or timed
   *     out, so the same connection continues with another transport
   */
  @SuppressWarnings("ConstantValue")
  boolean stream(SessionState state) {
    val connectionId = state.connection.id();
    val streamProperties = soht2ClientProperties.getStream();
    val pingInterval = streamProperties.getPingInterval();
    val session =
        StreamSession.builder()
            .state(state)
            .bufferSize((int) soht2ClientProperties.getReadBufferSize().toBytes())
            .window(streamProperties.getReceiveWindow().toBytes())
            .pingInterval(pingInterval)
            .wakeMillis(Math.clamp(pingInterval.toMillis() / 2, 1, duplexWakeMillis()))
            .active(() -> sessions.containsKey(connectionId))
            .closeLocal(e -> closeLocalSession(state, "stream", e))
            .checkIdle(() -> checkIdleTimeout(state))
            .executor(threadExecutor)
            .build();
    val upgrade = new AtomicReference<@Nullable CompletableFuture<WebSocket>>();
    val webSocket =
        Try.of(() ->
                soht2Client.stream(connectionId, state.host.getCompression().getType(), session))
            .andThenTry(upgrade::set)
            .mapTry(f -> f.get(streamProperties.getHandshakeTimeout().toMillis(), MILLISECONDS))
            .onFailure(e -> {
              ofNullable(upgrade.get()).ifPresent(f -> f.cancel(true));
              logStreamFallback(connectionId, "upgrade failed: " + e);
            })
            .getOrNull();
    if (webSocket == null) return false;
    log.debug("stream: id={} - upgraded", connectionId);
    state.stream.set(session);
    session.run(webSocket);
    return true;
  }

  /**
   * Chooses the transport of a session: duplex when it is configured and the server advertised it
   * on open, the simple exchange otherwise. A fallback because of an older server is logged once.
   *
   * @param opened the result of opening the connection
   * @return {@code true} to use the duplex transport, {@code false} to use the simple exchange
   */
  boolean isDuplex(OpenResult opened) {
    if (soht2ClientProperties.getTransport() == TransportType.SIMPLE) return false;
    if (opened.duplex()) return true;
    if (isFallbackLogged.compareAndSet(false, true))
      log.warn("isDuplex: the server does not support the duplex transport, using simple");
    return false;
  }

  /**
   * Tunnels a session with the duplex transport: the download loop runs on its own task, the upload
   * loop on the current one. The session is closed once when either loop ends.
   *
   * @param state the session state containing connection and I/O streams
   */
  void duplex(SessionState state) {
    // the upload loop only wakes up to check the idle timeout, not to poll the server
    Try.of(() -> ofNullable(state.socket).orElseThrow(() -> new SocketException("Socket is null")))
        .andThenTry(socket -> socket.setSoTimeout(duplexWakeMillis()))
        .onFailure(e -> log.debug("duplex: id={} - {}", state.connection.id(), e.toString()));
    Try.run(() -> runAsync(() -> download(state), threadExecutor))
        .onFailure(e -> closeSession(state, "duplex", e));
    upload(state);
  }

  /**
   * The socket read timeout of the duplex upload loop: {@code min(1s, disconnect-on-idle-timeout)},
   * or {@code 1s} when the idle timeout is disabled.
   */
  int duplexWakeMillis() {
    val idle = soht2ClientProperties.getDisconnectOnIdleTimeout();
    val wake =
        idle.isZero() || idle.compareTo(DUPLEX_WAKE_INTERVAL) > 0 ? DUPLEX_WAKE_INTERVAL : idle;
    return (int) Math.max(1, wake.toMillis());
  }

  /**
   * Duplex upload loop: sends bytes read from the local socket to the server as soon as they
   * arrive, without waiting for the download lane. Local EOF or a failed request ends the session.
   *
   * @param state the session state containing connection and I/O streams
   */
  @SuppressWarnings("java:S3358")
  void upload(SessionState state) {
    val connectionId = state.connection.id();
    val bufferSize = (int) soht2ClientProperties.getReadBufferSize().toBytes();
    val buffer = new byte[bufferSize];

    while (sessions.containsKey(connectionId))
      Try.of(() -> readAvailable(state.in, buffer, state.in.read(buffer)))
          .filter(bufferLen -> bufferLen >= 0, () -> new SocketException(ERR_CONN_RESET))
          .recover(SocketTimeoutException.class, 0)
          .flatMap(bufferLen ->
              bufferLen == 0
                  ? Try.success(0)
                  : soht2Client
                      .upload(
                          connectionId,
                          state.uploadSeq.incrementAndGet(),
                          state.host.getCompression(),
                          bufferLen < bufferSize ? Arrays.copyOf(buffer, bufferLen) : buffer)
                      .map(v -> bufferLen))
          .andThen(bufferLen -> {
            if (bufferLen > 0) state.lastTrafficNanos.set(System.nanoTime());
          })
          .andThenTry(() -> checkIdleTimeout(state))
          .onFailure(e -> closeSession(state, "upload", e));
  }

  /**
   * Duplex download loop: issues a held download request with the next sequence number right after
   * the previous one completes, and writes received bytes to the local socket. End-of-stream, a
   * gone connection, or a failed request ends the session.
   *
   * @param state the session state containing connection and I/O streams
   */
  void download(SessionState state) {
    val connectionId = state.connection.id();

    while (sessions.containsKey(connectionId))
      soht2Client
          .download(connectionId, state.downloadSeq.incrementAndGet(), state.host.getCompression())
          .andThenTry(d -> {
            switch (d.status()) {
              case DATA -> {
                state.out.write(d.data());
                state.out.flush();
                state.lastTrafficNanos.set(System.nanoTime());
              }
              case EMPTY ->
                  log.atTrace()
                      .setMessage("download: id={} - no data")
                      .addArgument(connectionId::toString)
                      .log();
              case EOS -> throw new ServerClosedException("Target end-of-stream");
              case GONE -> throw new ServerClosedException("Connection gone");
            }
          })
          .andThenTry(() -> checkIdleTimeout(state))
          .onFailure(e -> closeSession(state, "download", e));
  }

  /**
   * Closes a session exactly once: removes the session (which stops its loops), closes the local
   * socket (which unblocks a local read), and closes the server connection (which releases a held
   * download), unless the server has already closed it.
   */
  private void closeSession(SessionState state, String lane, Throwable cause) {
    if (closeLocalSession(state, lane, cause)
        && !(cause instanceof ServerClosedException
            || cause instanceof HttpClientErrorException.Gone))
      soht2Client.close(state.connection.id());
  }

  private boolean closeLocalSession(SessionState state, String lane, Throwable cause) {
    val connectionId = state.connection.id();
    if (sessions.remove(connectionId) == null) return false;
    log.atInfo()
        .setMessage("closeLocalSession: id={}, lane={} - {}")
        .addArgument(connectionId::toString)
        .addArgument(lane)
        .addArgument(() -> ofNullable(cause.getMessage()).orElseGet(cause::toString))
        .log();
    ofNullable(state.socket)
        .ifPresent(socket ->
            Try.run(socket::close)
                .onFailure(e ->
                    log.warn("closeLocalSession: id={} - local close failed", connectionId, e)));
    return true;
  }

  /**
   * Checks the per-connection idle TTL. If the timeout is enabled and no traffic has been exchanged
   * for longer than the configured duration, the exchange loop is interrupted.
   *
   * @param state the session state containing the last traffic timestamp
   */
  @SneakyThrows
  private void checkIdleTimeout(SessionState state) {
    val timeout = soht2ClientProperties.getDisconnectOnIdleTimeout();
    if (timeout.isZero()) return;

    val idle = Duration.ofNanos(System.nanoTime() - state.lastTrafficNanos.get());
    if (idle.compareTo(timeout) >= 0) {
      log.atInfo()
          .setMessage("checkIdleTimeout: id={} idle={} timeout={}")
          .addArgument(state.connection::id)
          .addArgument(idle::toString)
          .addArgument(timeout::toString)
          .log();
      throw new SocketException("Idle timeout");
    }
  }

  @Builder
  @RequiredArgsConstructor
  static class SessionState {
    final HostProperties host;
    final Soht2Connection connection;
    final @Nullable Socket socket;
    final InputStream in;
    final OutputStream out;

    /** The number of consecutive empty exchanges, used to calculate the polling delay. */
    final AtomicInteger emptyExchangeCount = new AtomicInteger(0);

    /** The timestamp of the last in/out traffic, used to track the idle TTL. */
    final AtomicLong lastTrafficNanos = new AtomicLong(System.nanoTime());

    /** The sequence number of the last duplex upload request. */
    final AtomicLong uploadSeq = new AtomicLong(0);

    /** The sequence number of the last duplex download request. */
    final AtomicLong downloadSeq = new AtomicLong(0);

    /** The stream session, once the connection is upgraded to the stream transport. */
    final AtomicReference<@Nullable StreamSession> stream = new AtomicReference<>();
  }

  /** Signals that the server has already closed the connection (end-of-stream or gone). */
  static final class ServerClosedException extends IOException {
    ServerClosedException(String message) {
      super(message);
    }
  }
}
