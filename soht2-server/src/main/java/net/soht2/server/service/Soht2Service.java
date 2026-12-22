/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.server.service;

import static java.util.Optional.ofNullable;
import static java.util.stream.Collectors.toMap;
import static java.util.stream.Collectors.toSet;
import static net.soht2.common.compress.Compressor.compressorCache;
import static net.soht2.common.util.AuxUtil.peek;
import static net.soht2.common.util.AuxUtil.readAvailable;
import static net.soht2.server.service.ExceptionHelper.badGateway;
import static net.soht2.server.service.ExceptionHelper.conflict;
import static net.soht2.server.service.ExceptionHelper.contentTooLarge;
import static net.soht2.server.service.ExceptionHelper.gone;
import static net.soht2.server.service.Soht2UserService.EMPTY_CU;
import static net.soht2.server.service.Soht2UserService.getCurrentUser;
import static org.springframework.util.ObjectUtils.isEmpty;

import io.vavr.control.Try;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.common.compress.DecompressedSizeExceededException;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2Protocol.TransportType;
import net.soht2.common.dto.Soht2User;
import net.soht2.server.config.Soht2ServerConfig;
import net.soht2.server.dto.ActivePage;
import net.soht2.server.dto.ActiveQuery;
import net.soht2.server.entity.UserEntity;
import net.soht2.server.service.Soht2UserService.CurrentUser;
import org.jspecify.annotations.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Service responsible for managing connections, providing functionality such as adding, retrieving,
 * reading from, writing to, and removing connections.
 */
@Slf4j
@RequiredArgsConstructor
@Service("soht2Service")
public class Soht2Service {

  private static final byte[] EMPTY = new byte[0];

  private final Map<UUID, ServerConnection> connections = new ConcurrentHashMap<>();
  private final Soht2ServerConfig soht2ServerConfig;
  private final Soht2UserService soht2UserService;
  private final Soht2HistoryWriter soht2HistoryWriter;
  private final ConnectionChangeNotifier connectionChangeNotifier;

  /**
   * Opens a new SOHT2 connection and adds it to the connection pool.
   *
   * @param soht2 A {@link Soht2Connection} object containing the SOHT2 connection details to be
   *     opened
   * @param authentication the authentication object representing the current user
   * @return the same {@link Soht2Connection} object that was provided as input
   */
  public ServerConnection open(Soht2Connection soht2, Authentication authentication) {
    log.debug("open: soht2={}", soht2);
    final ServerConnection connection;
    try {
      connection =
          ServerConnection.builder()
              .soht2(soht2)
              .socketTimeout((int) soht2ServerConfig.getSocketReadTimeout().toMillis())
              .connectTimeout((int) soht2ServerConfig.getTargetConnectTimeout().toMillis())
              .readBufferSize((int) soht2ServerConfig.getReadBufferSize().toBytes())
              .postCloseAction(this::postCloseAction)
              .build();
    } catch (Exception e) {
      // the builder sneak-throws checked IOExceptions from vavr's Try.get(); map them to a
      // clean 502 so a failed open is never answered with an unmapped exception
      log.atWarn()
          .setMessage("open: target connect failed - {}, answering 502")
          .addArgument(e::toString)
          .log();
      throw badGateway(
          "Failed to connect to target "
              + soht2.targetHost()
              + ":"
              + soht2.targetPort()
              + ": "
              + e.getMessage());
    }
    connections.put(soht2.id(), connection);
    connectionChangeNotifier.notifyConnectionsChanged(getOwnerUsername(soht2));
    connection
        .transferNotification()
        .initialize(connection.bytesRead(), connection.bytesWritten(), System.nanoTime());
    return updateConnectionWithUser(connection, authentication);
  }

  /**
   * Closes the connection associated with the specified unique identifier. If a connection exists,
   * it is first closed before being removed from the connection pool.
   *
   * @param id the unique identifier of the connection to remove
   */
  public void close(UUID id) {
    ofNullable(connections.get(id))
        .map(peek(sc -> log.debug("close: soht2={}", sc.soht2())))
        .ifPresent(ServerConnection::close);
  }

  /**
   * Retrieves the {@link Soht2Connection} associated with the specified unique identifier.
   *
   * @param id the unique identifier of the connection to retrieve
   * @param authentication the authentication object representing the current user
   * @return the {@link Soht2Connection} associated with the given identifier, or {@code null} if no
   *     connection is found
   */
  public Optional<Soht2Connection> get(UUID id, Authentication authentication) {
    log.debug("get: id={}, authentication={}", id, authentication);
    return ofNullable(connections.get(id))
        .map(sc -> updateConnectionWithUser(sc, authentication))
        .map(ServerConnection::soht2);
  }

  /**
   * Retrieves a collection of all active {@link Soht2Connection} instances. The method filters the
   * connections based on the current user's permissions, allowing only those connections that
   * belong to the user or if the user has admin privileges.
   *
   * @param authentication the authentication object representing the current user
   * @return a collection of {@link Soht2Connection} objects representing all active connections
   */
  public Collection<Soht2Connection> list(Authentication authentication) {
    log.debug("list: authentication={}", authentication);
    val cu = getCurrentUser(authentication).orElse(EMPTY_CU);

    val usernames =
        connections.values().stream()
            .map(ServerConnection::soht2)
            .map(Soht2Connection::user)
            .map(Soht2User::username)
            .map(String::toLowerCase)
            .filter(un -> cu.isAdmin() || un.equals(cu.name()))
            .collect(toSet());
    val users =
        soht2UserService.listUsers(usernames).stream()
            .collect(toMap(Soht2User::username, Function.identity()));

    return connections.values().stream()
        .filter(sc -> usernames.contains(sc.soht2().user().username().toLowerCase()))
        .map(sc -> updateConnectionWithUser(sc, users::get))
        .map(sc ->
            sc.soht2()
                .withBytesExchanged(sc.bytesRead(), sc.bytesWritten())
                .withTransport(sc.transportName()))
        .toList();
  }

  /**
   * Retrieves one page of active {@link Soht2Connection} instances visible to the current user. The
   * same owner/admin scope as {@link #list(Authentication)} is applied before filtering and
   * counting. Connections are captured once per request with sampled byte counters, without taking
   * socket locks; user details are enriched only for the selected page.
   *
   * @param query the validated active connections query
   * @param authentication the authentication object representing the current user
   * @return the selected page with totals derived from the same captured view
   */
  public ActivePage listActive(ActiveQuery query, Authentication authentication) {
    log.debug("listActive: query={}, authentication={}", query, authentication);
    val cu = getCurrentUser(authentication).orElse(EMPTY_CU);

    val captured =
        connections.values().stream()
            .filter(sc -> isVisible(sc.soht2(), cu))
            .map(sc ->
                sc.soht2()
                    .withBytesExchanged(sc.bytesRead(), sc.bytesWritten())
                    .withTransport(sc.transportName()))
            .toList();

    val selection = query.select(captured);
    return ActivePage.builder()
        .paging(query.paging())
        .totalItems(selection.totalItems())
        .data(enrichUsers(selection.data()))
        .build();
  }

  private static boolean isVisible(@Nullable Soht2Connection soht2, CurrentUser cu) {
    if (soht2 == null) return false;
    if (cu.isAdmin()) return true;
    return ofNullable(soht2.user())
        .map(Soht2User::username)
        .map(String::toLowerCase)
        .filter(un -> un.equals(cu.name()))
        .isPresent();
  }

  @SuppressWarnings("NullableProblems")
  private List<Soht2Connection> enrichUsers(List<Soht2Connection> page) {
    val usernames =
        page.stream()
            .map(Soht2Connection::user)
            .filter(Objects::nonNull)
            .map(Soht2User::username)
            .filter(Objects::nonNull)
            .map(String::toLowerCase)
            .collect(toSet());
    if (usernames.isEmpty()) return page;
    val users =
        soht2UserService.listUsers(usernames).stream()
            .collect(toMap(u -> u.username().toLowerCase(), Function.identity(), (a, b) -> a));
    return page.stream()
        .map(c ->
            ofNullable(c.user())
                .map(Soht2User::username)
                .map(un -> users.get(un.toLowerCase()))
                .map(c::withUser)
                .orElse(c))
        .toList();
  }

  /**
   * Sends data to a connection identified by the unique identifier and retrieves the response data.
   * The method writes the provided data to the connection's output stream and reads the response
   * data from its input stream. Handles socket timeout exceptions by returning an empty byte array.
   *
   * @param id the unique identifier of the connection to communicate with
   * @param data the byte array containing the data to be sent to the connection
   * @return a {@link Try} containing the byte array received from the connection's input stream if
   *     the operation is successful, or an empty byte array in case of a timeout
   */
  @SuppressWarnings("java:S3776")
  public Try<byte[]> exchange(UUID id, byte @Nullable [] data, @Nullable String encoding) {
    if (log.isTraceEnabled())
      ofNullable(data)
          .map(v -> v.length)
          .filter(v -> v > 0)
          .ifPresent(v -> log.trace("exchange: id={}, in.length={}, encoding={}", id, v, encoding));
    return findOpenedHttp(id, TransportType.SIMPLE)
        .mapTry(sc -> {
          sc.lockBoth();
          try {
            if (!sc.isOpened()) throw gone(connectionIdMsg(id));
            sc.lastActivity(LocalDateTime.now(ZoneId.systemDefault()));
            if (ofNullable(data).filter(v -> v.length > 0).isPresent()) {
              val dataOut = decompress(sc, data, encoding);
              try {
                sc.outputStream().write(dataOut);
                sc.outputStream().flush();
              } catch (IOException e) {
                throw exchangeFailure(sc, e);
              }
              sc.addBytesWritten(dataOut.length);
            }
            // a held download may have left a longer timeout; the read lock is held here
            val buffer = sc.readBuffer();
            final int bufferLen;
            try {
              sc.soTimeout((int) soht2ServerConfig.getSocketReadTimeout().toMillis());
              bufferLen = readAvailable(sc.inputStream(), buffer, sc.inputStream().read(buffer));
            } catch (SocketTimeoutException e) {
              return EMPTY;
            } catch (IOException e) {
              throw exchangeFailure(sc, e);
            }
            if (bufferLen < 0) {
              sc.close();
              throw gone(connectionIdMsg(id, "target end-of-stream"));
            }
            if (bufferLen == 0) return EMPTY;
            sc.addBytesRead(bufferLen);
            // the buffer is reused by the connection, so always return a copy
            return Arrays.copyOf(buffer, bufferLen);
          } finally {
            sc.unlockBoth();
          }
        })
        .onFailure(e -> {
          if (e instanceof ResponseStatusException rse && rse.getStatusCode().value() == 410)
            log.debug("exchange: id={} - {}", id, e.toString());
          else log.error("exchange: id={} - {}", id, e.toString());
        })
        .andThenTry(bytes ->
            Optional.of(bytes)
                .filter(v -> log.isTraceEnabled())
                .map(v -> v.length)
                .filter(v -> v > 0)
                .ifPresent(v -> log.trace("exchange: id={}, out.length={}", id, v)));
  }

  private ResponseStatusException exchangeFailure(ServerConnection sc, IOException e) {
    if (e instanceof SocketException)
      log.debug("exchangeFailure: id={} - {}", sc.soht2().id(), e.toString());
    else log.warn("exchangeFailure: id={} - target I/O failed: {}", sc.soht2().id(), e.toString());
    sc.close();
    return gone(connectionIdMsg(sc.soht2().id(), "failed:", e.getMessage()));
  }

  /**
   * Applies a duplex upload request: writes the data to the target of the connection identified by
   * the unique identifier, unless the request is a retry of the last applied upload.
   *
   * <p>A request with the next sequence number ({@code lastUploadSeq + 1}) is written to the
   * target. A request repeating the last sequence number is acknowledged without writing. Any other
   * sequence number closes the connection and fails with {@code 409 Conflict}.
   *
   * @param id the unique identifier of the connection
   * @param seq the sequence number of the upload request
   * @param data the (optionally compressed) data to write to the target
   * @param encoding the content encoding of the data (optional)
   * @return a successful {@link Try} when the request is applied or acknowledged as a retry, or a
   *     failure with {@code 410 Gone} or {@code 409 Conflict}
   */
  @SuppressWarnings("java:S1905")
  public Try<Void> upload(UUID id, long seq, byte @Nullable [] data, @Nullable String encoding) {
    log.atTrace()
        .setMessage("upload: id={}, seq={}, in.length={}, encoding={}")
        .addArgument(id)
        .addArgument(seq)
        .addArgument(() -> data == null ? 0 : data.length)
        .addArgument(encoding)
        .log();
    return findOpenedHttp(id, TransportType.DUPLEX)
        .andThenTry(sc -> {
          sc.writeLock().lock();
          Try.run(() -> applyUpload(sc, seq, data, encoding))
              .andFinallyTry(() -> ServerConnection.unlock(sc.writeLock()))
              .get();
        })
        .map(sc -> (Void) null)
        .onFailure(e -> {
          // a closed connection or a target failure is expected; only warn on the unexpected
          (e instanceof ResponseStatusException rse && rse.getStatusCode().value() == 410
                  ? log.atDebug()
                  : log.atWarn())
              .setMessage("upload: id={}, seq={} - {}")
              .addArgument(id)
              .addArgument(seq)
              .addArgument(e::toString)
              .log();
        });
  }

  /**
   * Answers a duplex download request for the connection identified by the unique identifier.
   *
   * <p>A request with the next sequence number ({@code lastDownloadSeq + 1}) reads the target until
   * data arrives, the target closes (end-of-stream), or {@code download-hold-timeout} elapses
   * (empty result); the result is stored for that sequence number. A request repeating the last
   * sequence number replays the stored result exactly, without reading the target. Any other
   * sequence number closes the connection and fails with {@code 409 Conflict}. After an
   * end-of-stream result is produced, the connection is closed.
   *
   * @param id the unique identifier of the connection
   * @param seq the sequence number of the download request
   * @return a {@link Try} with the {@link DownloadResult}, or a failure with {@code 410 Gone} or
   *     {@code 409 Conflict}
   */
  public Try<DownloadResult> download(UUID id, long seq) {
    log.trace("download: id={}, seq={}", id, seq);
    return findOpenedHttp(id, TransportType.DUPLEX)
        .mapTry(sc -> {
          sc.readLock().lock();
          return Try.of(() -> answerDownload(sc, seq))
              .andFinallyTry(() -> ServerConnection.unlock(sc.readLock()))
              .get();
        })
        .onSuccess(r ->
            log.atTrace()
                .setMessage("download: id={}, seq={}, out.length={}, eos={}")
                .addArgument(id)
                .addArgument(seq)
                .addArgument(() -> r.data().length)
                .addArgument(r::eos)
                .log())
        .onFailure(e -> {
          // A held download released by DELETE of its connection is expected
          if (e instanceof ResponseStatusException rse && rse.getStatusCode().value() == 410)
            log.debug("download: id={}, seq={} - {}", id, seq, e.toString());
          else log.warn("download: id={}, seq={} - {}", id, seq, e.toString());
        });
  }

  Try<ServerConnection> findOpened(UUID id) {
    return Try.of(() -> ofNullable(connections.get(id)))
        .filter(Optional::isPresent, () -> gone(connectionIdMsg(id, "not found")))
        .map(Optional::get)
        .filter(ServerConnection::isOpened, () -> gone(connectionIdMsg(id)));
  }

  /**
   * Finds an opened connection for a simple or duplex request, binds it to HTTP requests, and
   * records the transport of the request. Answers {@code 409 Conflict}, without closing the
   * connection, if a stream WebSocket owns it.
   */
  private Try<ServerConnection> findOpenedHttp(UUID id, TransportType type) {
    return findOpened(id)
        .filter(
            ServerConnection::bindHttp,
            () -> conflict(connectionIdMsg(id, "is bound to the stream transport")))
        .peek(sc -> recordTransport(sc, type));
  }

  /**
   * Records the transport that carries data on a connection. The first recording signals live
   * subscribers so that the connection mode is updated even before any byte is transferred.
   *
   * @param sc the connection
   * @param type the observed transport
   */
  void recordTransport(ServerConnection sc, TransportType type) {
    if (sc.recordTransport(type)) {
      log.debug("recordTransport: id={}, transport={}", sc.soht2().id(), type);
      connectionChangeNotifier.notifyConnectionsChanged(getOwnerUsername(sc.soht2()));
    }
  }

  private void applyUpload(
      ServerConnection sc, long seq, byte @Nullable [] data, @Nullable String encoding) {
    val id = sc.soht2().id();
    if (!sc.isOpened()) throw gone(connectionIdMsg(id));
    val lastSeq = sc.lastUploadSeq().get();
    if (seq > 0 && seq == lastSeq) {
      log.debug("upload: id={}, seq={} - duplicate, not written", id, seq);
      return;
    }
    if (seq != lastSeq + 1) throw sequenceConflict(sc, "upload", seq, lastSeq);

    sc.lastActivity(LocalDateTime.now(ZoneId.systemDefault()));
    if (data != null && data.length > 0) {
      val dataOut = decompress(sc, data, encoding);
      try {
        sc.outputStream().write(dataOut);
        sc.outputStream().flush();
      } catch (IOException e) {
        throw targetFailure(sc, e);
      }
      sc.addBytesWritten(dataOut.length);
    }
    sc.lastUploadSeq().set(seq);
    sc.lastActivity(LocalDateTime.now(ZoneId.systemDefault()));
  }

  /**
   * Decompresses request data, bounded by {@code soht2.server.max-request-size}.
   *
   * @throws ResponseStatusException with {@code 413 Payload Too Large} if the limit is exceeded
   */
  byte[] decompress(ServerConnection sc, byte[] data, @Nullable String encoding) {
    val maxBytes = soht2ServerConfig.getMaxRequestSize().toBytes();
    try {
      return compressorCache.apply(encoding).decompress(data, maxBytes);
    } catch (DecompressedSizeExceededException e) {
      throw contentTooLarge(
          connectionIdMsg(sc.soht2().id(), "request exceeds " + maxBytes + " bytes"));
    }
  }

  private DownloadResult answerDownload(ServerConnection sc, long seq) {
    val id = sc.soht2().id();
    val lastSeq = sc.lastDownloadSeq().get();
    if (seq > 0 && seq == lastSeq) {
      log.debug("download: id={}, seq={} - retry, replaying the stored result", id, seq);
      return sc.lastDownloadResult().get();
    }
    if (!sc.isOpened()) throw gone(connectionIdMsg(id));
    if (seq != lastSeq + 1) throw sequenceConflict(sc, "download", seq, lastSeq);

    sc.lastActivity(LocalDateTime.now(ZoneId.systemDefault()));

    sc.downloadInFlight().set(true);
    val result =
        Try.of(() -> readTarget(sc)).andFinallyTry(() -> sc.downloadInFlight().set(false)).get();

    sc.lastDownloadResult().set(result);
    sc.lastDownloadSeq().set(seq);
    sc.lastActivity(LocalDateTime.now(ZoneId.systemDefault()));
    if (result.eos()) {
      log.info("download: id={}, seq={} - target end-of-stream", id, seq);
      sc.close();
    }
    return result;
  }

  /**
   * Blocks on the target read for the remaining hold time until data is read, the target closes,
   * the hold timeout elapses, or the connection is closed by another thread (which releases the
   * blocked read with an exception).
   */
  @SuppressWarnings({"java:S3776"})
  private DownloadResult readTarget(ServerConnection sc) {
    if (sc.targetEof().get()) return DownloadResult.EOS;
    val id = sc.soht2().id();
    val deadline = System.nanoTime() + soht2ServerConfig.getDownloadHoldTimeout().toNanos();
    val buffer = sc.readBuffer();
    while (true) {
      if (!sc.isOpened()) throw gone(connectionIdMsg(id));

      val remainingNanos = deadline - System.nanoTime();
      if (remainingNanos <= 0) return DownloadResult.EMPTY;

      final int bufferLen;
      try {
        sc.soTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
        bufferLen = readAvailable(sc.inputStream(), buffer, sc.inputStream().read(buffer));
      } catch (SocketTimeoutException e) {
        sc.lastActivity(LocalDateTime.now(ZoneId.systemDefault()));
        continue;
      } catch (IOException e) {
        if (!sc.isOpened()) throw gone(connectionIdMsg(id));
        throw targetFailure(sc, e);
      }

      if (bufferLen < 0) {
        sc.targetEof().set(true);
        return DownloadResult.EOS;
      }
      if (bufferLen > 0) {
        sc.addBytesRead(bufferLen);
        // the buffer is reused by the connection, so always return a copy
        return DownloadResult.of(Arrays.copyOf(buffer, bufferLen));
      }
    }
  }

  private ResponseStatusException sequenceConflict(
      ServerConnection sc, String lane, long seq, long lastSeq) {
    log.atWarn()
        .setMessage("{}: id={}, seq={}, lastSeq={} - out-of-order sequence, closing")
        .addArgument(lane)
        .addArgument(sc.soht2()::id)
        .addArgument(seq)
        .addArgument(lastSeq)
        .log();
    sc.close();
    return conflict(
        "Out-of-order "
            + lane
            + " sequence "
            + seq
            + " for connection "
            + sc.soht2().id()
            + " (last "
            + lastSeq
            + ")");
  }

  private ResponseStatusException targetFailure(ServerConnection sc, IOException e) {
    log.atWarn()
        .setMessage("targetFailure: id={} - {}, closing")
        .addArgument(sc.soht2()::id)
        .addArgument(e::toString)
        .log();
    sc.close();
    return gone(connectionIdMsg(sc.soht2().id(), "failed:", e.getMessage()));
  }

  /**
   * Closes all connections that have been abandoned for a duration longer than the configured
   * timeout. This method is scheduled to run periodically to ensure that stale connections are
   * cleaned up.
   */
  @SuppressWarnings("java:S3864")
  @Scheduled(fixedRateString = "${soht2.server.abandoned-connections.check-interval}")
  public void closeAbandonedConnections() {
    val ttl = soht2ServerConfig.getAbandonedConnections().getTimeout();
    connections.values().stream()
        .filter(ServerConnection::isOpened)
        // a held download is live activity even if it has not touched the connection for a while
        .filter(sc -> !sc.downloadInFlight().get())
        // a stream is closed by the WebSocket read idle timeout instead (pings count as activity)
        .filter(sc -> !sc.hasStream())
        .peek(sc ->
            log.atDebug()
                .setMessage("closeAbandonedConnections: id={}, age={}/{}")
                .addArgument(sc.soht2()::id)
                .addArgument(sc::activityAge)
                .addArgument(sc::connectionAge)
                .log())
        .filter(sc -> sc.activityAge().compareTo(ttl) >= 0)
        .peek(sc ->
            log.atWarn()
                .setMessage("closeAbandonedConnections: soht2={}")
                .addArgument(sc.soht2())
                .log())
        .forEach(ServerConnection::close);
  }

  /**
   * Checks if the given authentication belongs to the owner of the connection identified by the
   * specified unique identifier.
   *
   * @param authentication the authentication object representing the user
   * @param connectionId the unique identifier of the connection to check ownership for
   * @return {@code true} if the user is the owner of the connection, {@code false} otherwise
   */
  public boolean isConnectionOwner(Authentication authentication, UUID connectionId) {
    return ofNullable(connections.get(connectionId))
        .map(ServerConnection::soht2)
        .filter(c -> c.id().equals(connectionId))
        .filter(c -> c.user().username().equals(authentication.getName()))
        .isPresent();
  }

  /**
   * Checks if the target host and port are allowed for the user associated with the given
   * authentication.
   *
   * @param authentication the authentication object representing the user
   * @param targetHost the target host to check
   * @param targetPort the target port to check
   * @return {@code true} if the target is allowed, {@code false} otherwise
   */
  public boolean isTargetAllowed(Authentication authentication, String targetHost, int targetPort) {
    return soht2UserService
        .getCachedUserEntity(authentication.getName())
        .map(UserEntity::toSoht2User)
        .filter(su -> su.isAllowedTarget(targetHost, targetPort))
        .isPresent();
  }

  private ServerConnection updateConnectionWithUser(
      ServerConnection connection, Authentication authentication) {
    soht2UserService
        .getCachedUserEntity(authentication.getName())
        .map(UserEntity::toSoht2User)
        .map(connection.soht2()::withUser)
        .ifPresent(connection::soht2);
    return connection;
  }

  private ServerConnection updateConnectionWithUser(
      ServerConnection connection, Function<String, Soht2User> userFunction) {
    Optional.of(connection.soht2().user().username())
        .map(userFunction)
        .map(connection.soht2()::withUser)
        .ifPresent(connection::soht2);
    return connection;
  }

  /**
   * Returns a read-only view of the active connections, used by the transfer change sampler.
   *
   * @return the active connections
   */
  Collection<ServerConnection> activeConnections() {
    return Collections.unmodifiableCollection(connections.values());
  }

  private void postCloseAction(ServerConnection connection) {
    val soht2 =
        connection
            .soht2()
            .withClosedAt(LocalDateTime.now(ZoneId.systemDefault()))
            .withBytesExchanged(connection.bytesRead(), connection.bytesWritten())
            .withTransport(connection.transportName());
    connections.remove(soht2.id());
    connectionChangeNotifier.notifyConnectionsChanged(getOwnerUsername(soht2));
    if (soht2ServerConfig.getHistory().isEnable()) soht2HistoryWriter.enqueue(soht2);
  }

  /**
   * Returns the owner username of a connection, or {@code null} when the connection has no user.
   *
   * @param soht2 the connection details
   * @return the owner username, possibly {@code null}
   */
  static @Nullable String getOwnerUsername(Soht2Connection soht2) {
    return ofNullable(soht2.user()).map(Soht2User::username).orElse(null);
  }

  private static String connectionIdMsg(UUID connectionId, String... msg) {
    val parts = isEmpty(msg) ? new String[] {"is closed"} : msg;
    return "Connection " + connectionId + " " + String.join(" ", parts);
  }
}
