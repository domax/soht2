/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.server.service;

import static java.util.Optional.ofNullable;

import io.vavr.control.Try;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.Value;
import lombok.experimental.Accessors;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2Protocol.TransportType;
import org.jspecify.annotations.Nullable;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

/**
 * Represents a connection to a SOHT2 server, encapsulating the socket and streams for
 * communication. Implements {@link Closeable} to allow for resource management.
 */
@Slf4j
@Accessors(fluent = true)
@Value
public class ServerConnection implements Closeable {

  @Getter(AccessLevel.NONE)
  AtomicReference<Soht2Connection> soht2;

  @Getter(AccessLevel.NONE)
  Socket socket;

  InputStream inputStream;
  OutputStream outputStream;
  byte[] readBuffer;
  Consumer<ServerConnection> postCloseAction;

  /** Serializes writes to the target: duplex uploads and the write half of simple exchanges. */
  ReentrantLock writeLock = new ReentrantLock();

  /** Serializes reads from the target: duplex downloads and the read half of simple exchanges. */
  ReentrantLock readLock = new ReentrantLock();

  /** The sequence number of the last applied duplex upload request; {@code 0} before the first. */
  AtomicLong lastUploadSeq = new AtomicLong(0);

  /**
   * The sequence number of the last answered duplex download request; {@code 0} before the first.
   */
  AtomicLong lastDownloadSeq = new AtomicLong(0);

  /** The result produced for {@link #lastDownloadSeq}, replayed when that request is retried. */
  AtomicReference<DownloadResult> lastDownloadResult = new AtomicReference<>(DownloadResult.EMPTY);

  /** Whether the target has closed its side of the connection (end-of-stream was read). */
  AtomicBoolean targetEof = new AtomicBoolean();

  /** Whether a duplex download is currently held on the target read. */
  AtomicBoolean downloadInFlight = new AtomicBoolean();

  /** The transport family a connection is bound to by its first data request or upgrade. */
  public enum Binding {
    /** No data request or upgrade yet. */
    NONE,
    /** Simple exchange, duplex upload, or duplex download requests (they may mix). */
    HTTP,
    /** A stream WebSocket. */
    STREAM
  }

  @Getter(AccessLevel.NONE)
  AtomicReference<Binding> binding = new AtomicReference<>(Binding.NONE);

  /** The transport that first carried data on this connection; set once, never changed. */
  @Getter(AccessLevel.NONE)
  AtomicReference<@Nullable TransportType> transport = new AtomicReference<>();

  /** The stream WebSocket attached to this connection, if any. */
  @Getter(AccessLevel.NONE)
  AtomicReference<@Nullable WebSocketSession> stream = new AtomicReference<>();

  /** The stream receive window granted by the client and not yet used, in bytes. */
  @Getter(AccessLevel.NONE)
  AtomicLong credits = new AtomicLong();

  @Getter(AccessLevel.NONE)
  ReentrantLock creditLock = new ReentrantLock();

  @Getter(AccessLevel.NONE)
  Condition creditChanged = creditLock.newCondition();

  @Getter(AccessLevel.NONE)
  AtomicReference<LocalDateTime> lastActivity =
      new AtomicReference<>(LocalDateTime.now(ZoneId.systemDefault()));

  @Getter(AccessLevel.NONE)
  AtomicBoolean isOpened = new AtomicBoolean();

  @Getter(AccessLevel.NONE)
  AtomicLong bytesRead = new AtomicLong(0);

  @Getter(AccessLevel.NONE)
  AtomicLong bytesWritten = new AtomicLong(0);

  /** The baseline of live transfer change signals; never touched by transports. */
  @Getter(AccessLevel.PACKAGE)
  TransferNotificationState transferNotification = new TransferNotificationState();

  @Builder
  private ServerConnection(
      Soht2Connection soht2,
      int socketTimeout,
      int connectTimeout,
      int readBufferSize,
      Consumer<ServerConnection> postCloseAction) {
    log.debug("new: connection={}", soht2);
    this.soht2 = new AtomicReference<>(soht2);
    socket =
        Try.of(() -> InetAddress.getByName(soht2.targetHost()))
            .mapTry(
                inet -> connect(new InetSocketAddress(inet, soht2.targetPort()), connectTimeout))
            .andThenTry(s -> s.setSoTimeout(socketTimeout))
            .andThenTry(s -> s.setKeepAlive(true))
            .andThenTry(s -> s.setTcpNoDelay(true))
            .get();
    log.debug("new: socket={}", socket);
    inputStream = Try.of(socket::getInputStream).get();
    outputStream = Try.of(socket::getOutputStream).get();
    readBuffer = new byte[readBufferSize];
    this.postCloseAction = postCloseAction;
    isOpened.set(true);
  }

  private static Socket connect(InetSocketAddress address, int connectTimeout) {
    val socket = new Socket();
    return Try.run(() -> socket.connect(address, connectTimeout))
        .mapTo(socket)
        .onFailure(IOException.class, e -> Try.run(socket::close))
        .get();
  }

  /**
   * Checks whether Nagle's algorithm is disabled on the target socket.
   *
   * @return {@code true} if {@code TCP_NODELAY} is enabled on the target socket
   */
  public boolean isTcpNoDelay() {
    return Try.of(socket::getTcpNoDelay).getOrElse(false);
  }

  /**
   * Sets the read timeout of the target socket. Callers must hold {@link #readLock()}.
   *
   * @param timeoutMillis the read timeout in milliseconds; must be positive
   * @throws java.net.SocketException if the socket is closed
   */
  public void soTimeout(int timeoutMillis) throws java.net.SocketException {
    socket.setSoTimeout(timeoutMillis);
  }

  public Soht2Connection soht2() {
    return soht2.get();
  }

  public void soht2(Soht2Connection soht2) {
    log.debug("soht2: connection={}", soht2);
    this.soht2.set(soht2);
  }

  /**
   * Checks if the connection is currently opened.
   *
   * @return true if the connection is opened, false otherwise
   */
  public boolean isOpened() {
    return isOpened.get();
  }

  /** Updates the last activity timestamp to the current time. */
  public void lastActivity(LocalDateTime dateTime) {
    lastActivity.set(dateTime);
  }

  /**
   * Returns the duration since the last activity on this connection.
   *
   * @return the duration since the last activity
   */
  public Duration activityAge() {
    return Duration.between(
        lastActivity.get().atZone(ZoneId.systemDefault()),
        ZonedDateTime.now(ZoneId.systemDefault()));
  }

  /**
   * Returns the age of the connection, calculated as the duration between when the connection was
   * opened and the last activity.
   *
   * @return the duration since the connection was opened
   */
  public Duration connectionAge() {
    return Duration.between(
        soht2.get().openedAt().atZone(ZoneId.systemDefault()),
        lastActivity.get().atZone(ZoneId.systemDefault()));
  }

  /**
   * Adds the specified number of bytes to the total number of bytes read from the connection.
   *
   * @param bytes the number of bytes to add
   */
  public void addBytesRead(long bytes) {
    bytesRead.getAndAdd(bytes);
  }

  /**
   * Adds the specified number of bytes to the total number of bytes written to the connection.
   *
   * @param bytes the number of bytes to add
   */
  public void addBytesWritten(long bytes) {
    bytesWritten.getAndAdd(bytes);
  }

  /** Returns the total number of bytes read from the connection. */
  public long bytesRead() {
    return bytesRead.get();
  }

  /** Returns the total number of bytes written to the connection. */
  public long bytesWritten() {
    return bytesWritten.get();
  }

  /** Returns the transport family this connection is bound to. */
  public Binding binding() {
    return binding.get();
  }

  /** Returns the transport that first carried data on this connection, if any yet. */
  public @Nullable TransportType transport() {
    return transport.get();
  }

  /** Returns the wire name of {@link #transport()}, or {@code null} when it is not known yet. */
  public @Nullable String transportName() {
    return ofNullable(transport.get()).map(TransportType::wireName).orElse(null);
  }

  /**
   * Records the transport that carries data on this connection unless one is already recorded.
   *
   * @param type the observed transport
   * @return {@code true} if this call recorded the transport
   */
  public boolean recordTransport(TransportType type) {
    return transport.compareAndSet(null, type);
  }

  /**
   * Binds the connection to HTTP requests (simple or duplex) unless it is bound to a stream.
   *
   * @return {@code true} if the connection is (now) bound to HTTP requests
   */
  public boolean bindHttp() {
    return binding.compareAndSet(Binding.NONE, Binding.HTTP) || binding.get() == Binding.HTTP;
  }

  /**
   * Binds the connection to a stream WebSocket; succeeds only for a connection without any previous
   * data request or upgrade.
   *
   * @return {@code true} if this call bound the connection to the stream transport
   */
  public boolean bindStream() {
    return binding.compareAndSet(Binding.NONE, Binding.STREAM);
  }

  /**
   * Releases a stream binding that never got a WebSocket attached (a failed upgrade), so the
   * connection can still be tunneled with HTTP requests.
   */
  public void unbindStream() {
    if (stream.get() == null) binding.compareAndSet(Binding.STREAM, Binding.NONE);
  }

  /**
   * Attaches the stream WebSocket to this connection. A connection closed concurrently closes the
   * WebSocket as well.
   *
   * @param session the WebSocket session carrying the stream
   */
  public void attachStream(WebSocketSession session) {
    stream.set(session);
    if (!isOpened()) closeStream(CloseStatus.GOING_AWAY);
  }

  /** Checks whether a stream WebSocket is attached to this connection. */
  public boolean hasStream() {
    return stream.get() != null;
  }

  /**
   * Closes the attached stream WebSocket, if it is still open, with the given status.
   *
   * @param status the close status to send
   */
  public void closeStream(CloseStatus status) {
    val session = stream.get();
    if (session != null && session.isOpen())
      Try.run(() -> session.close(status))
          .onFailure(e -> log.debug("closeStream: id={} - {}", soht2().id(), e.toString()));
  }

  /**
   * Adds stream receive window credits granted by the client and wakes the waiting sender.
   *
   * @param bytes the number of bytes granted; {@code 0} only wakes the sender
   */
  public void addCredits(long bytes) {
    creditLock.lock();
    try {
      credits.accumulateAndGet(bytes, (a, b) -> a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b);
      creditChanged.signalAll();
    } finally {
      creditLock.unlock();
    }
  }

  /**
   * Waits until stream credits are available, the connection is closed, or the timeout elapses.
   *
   * @param timeout the maximum time to wait
   * @return the available credits; {@code 0} if none became available
   * @throws InterruptedException if the waiting thread is interrupted
   */
  public long awaitCredits(Duration timeout) throws InterruptedException {
    creditLock.lock();
    try {
      var nanos = timeout.toNanos();
      while (credits.get() == 0 && isOpened() && nanos > 0) nanos = creditChanged.awaitNanos(nanos);
      return credits.get();
    } finally {
      creditLock.unlock();
    }
  }

  /**
   * Consumes stream credits for bytes sent to the client.
   *
   * @param bytes the number of bytes sent
   */
  public void useCredits(long bytes) {
    credits.addAndGet(-bytes);
  }

  /** Returns the stream credits that are currently available. */
  @SuppressWarnings("unused")
  public long credits() {
    return credits.get();
  }

  /**
   * Acquires both locks in a fixed order (write, then read), so a simple exchange never interleaves
   * with a duplex request on the same connection.
   */
  public void lockBoth() {
    writeLock.lock();
    Try.run(readLock::lock)
        .recoverWith(RuntimeException.class, e -> Try.run(writeLock::unlock).orElse(Try.failure(e)))
        .get();
  }

  /** Releases the locks acquired by {@link #lockBoth()} that are held by the current thread. */
  public void unlockBoth() {
    unlock(readLock);
    unlock(writeLock);
  }

  /**
   * Releases the given lock if it is held by the current thread.
   *
   * @param lock the lock to release
   */
  public static void unlock(ReentrantLock lock) {
    if (lock.isHeldByCurrentThread()) lock.unlock();
  }

  /**
   * Closes the connection, releasing resources associated with the socket and streams. Closing an
   * already closed connection has no effect. Threads blocked in a read or write on the target
   * socket are released with an exception and keep responsibility for unlocking their own locks. An
   * attached stream WebSocket that is still open is closed with {@code 1001} (going away).
   */
  @Override
  public void close() {
    if (!isOpened.compareAndSet(true, false)) return;
    log.debug("close: connection={}", soht2.get());
    Try.run(inputStream::close);
    Try.run(outputStream::close);
    Try.run(socket::close);
    addCredits(0);
    closeStream(CloseStatus.GOING_AWAY);
    postCloseAction.accept(this);
  }
}
