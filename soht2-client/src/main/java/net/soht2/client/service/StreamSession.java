/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.client.service;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static net.soht2.common.compress.Compressor.compressorCache;
import static net.soht2.common.dto.Soht2Protocol.CLOSE_REASON_EOS;
import static net.soht2.common.dto.Soht2Protocol.MSG_DATA;
import static net.soht2.common.util.AuxUtil.readAvailable;

import io.vavr.control.Try;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import lombok.Builder;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.client.service.ConnectionService.ServerClosedException;
import net.soht2.client.service.ConnectionService.SessionState;
import net.soht2.common.compress.CompressionType;
import net.soht2.common.dto.StreamMessage;
import net.soht2.common.dto.StreamMessage.StreamProtocolException;
import org.jspecify.annotations.Nullable;

/**
 * The client side of one stream-transport session: both directions of a tunneled connection over
 * one WebSocket.
 *
 * <ul>
 *   <li>The listener assembles each binary message from its fragments, queues its data for the
 *       local socket, and only then requests the next message.
 *   <li>The writer task writes queued data to the local socket and grants {@code WINDOW} credits
 *       back to the server: {@code receive-window} right after the upgrade, then in batches of at
 *       least half the window. The server never sends more than granted, so the queue never holds
 *       more than the window; a server exceeding it is a protocol violation ({@code 1002}).
 *   <li>The session thread reads the local socket and sends {@code DATA} (or {@code
 *       DATA_COMPRESSED}) messages. Every send holds the send lock and waits for its completion,
 *       because the JDK client allows only one outstanding binary send.
 *   <li>A ping is sent when nothing was sent for {@code ping-interval}; the session fails when no
 *       message arrives from the server for twice that interval.
 * </ul>
 *
 * <p>The session ends once: the target end-of-stream ({@code 1000 eos}) closes the local socket
 * after the queued data is written; a local end-of-stream, idle timeout, or client stop closes the
 * WebSocket with {@code 1000}; any other close or error fails the session without resume.
 */
@Slf4j
final class StreamSession implements WebSocket.Listener {

  private static final byte[] EOS = new byte[0];
  private static final ByteBuffer EMPTY = ByteBuffer.allocate(0);
  private static final Duration CLOSE_LINGER = Duration.ofSeconds(5);

  private final SessionState state;
  private final int bufferSize;
  private final long window;
  private final long grantThreshold;
  private final long pingIntervalNanos;
  private final int wakeMillis;
  private final BooleanSupplier active;
  private final Consumer<Throwable> closeLocal;
  private final Runnable checkIdle;
  private final Executor executor;

  private final BlockingQueue<byte[]> inbound = new LinkedBlockingQueue<>();
  private final AtomicLong queuedBytes = new AtomicLong();
  private final AtomicLong unacknowledgedBytes = new AtomicLong();
  private final ByteArrayOutputStream assembling = new ByteArrayOutputStream();
  private final ReentrantLock sendLock = new ReentrantLock();
  private final AtomicLong lastSentNanos = new AtomicLong(System.nanoTime());
  private final AtomicLong lastReceivedNanos = new AtomicLong(System.nanoTime());
  private final AtomicBoolean finished = new AtomicBoolean();
  private final CompletableFuture<WebSocket> opened = new CompletableFuture<>();

  /**
   * Creates a stream session.
   *
   * @param state the session state with the local socket and streams
   * @param bufferSize the maximum size of a local read sent as one message
   * @param window the receive window in bytes
   * @param pingInterval the keepalive ping interval
   * @param wakeMillis the maximum time the session thread blocks on a local read
   * @param active whether the session is still registered
   * @param closeLocal unregisters the session and closes the local socket with the given cause
   * @param checkIdle throws when the data idle timeout has elapsed
   * @param executor runs the writer task
   */
  @Builder
  StreamSession(
      SessionState state,
      int bufferSize,
      long window,
      Duration pingInterval,
      int wakeMillis,
      BooleanSupplier active,
      Consumer<Throwable> closeLocal,
      Runnable checkIdle,
      Executor executor) {
    this.state = state;
    this.bufferSize = bufferSize;
    this.window = window;
    this.grantThreshold = Math.max(1, window / 2);
    this.pingIntervalNanos = pingInterval.toNanos();
    this.wakeMillis = Math.max(1, wakeMillis);
    this.active = active;
    this.closeLocal = closeLocal;
    this.checkIdle = checkIdle;
    this.executor = executor;
  }

  /** The number of received bytes waiting to be written to the local socket. */
  long queuedBytes() {
    return queuedBytes.get();
  }

  /** The number of received bytes not yet granted back to the server. */
  long unacknowledgedBytes() {
    return unacknowledgedBytes.get();
  }

  /**
   * Runs the session on the current thread until it ends: starts the writer task, grants the
   * initial window, and then reads the local socket.
   *
   * @param webSocket the upgraded WebSocket
   */
  void run(WebSocket webSocket) {
    opened.complete(webSocket);
    try {
      executor.execute(this::writeLoop);
      send(StreamMessage.encodeWindow(window));
      if (state.socket != null) state.socket.setSoTimeout(wakeMillis);
      readLoop();
    } catch (Exception e) {
      finish(e);
    }
    if (!finished.get()) finish(new IOException("Client stopped"));
  }

  private void readLoop() throws IOException {
    val buffer = new byte[bufferSize];
    while (isRunning()) {
      final int size;
      try {
        size = readAvailable(state.in, buffer, state.in.read(buffer));
      } catch (SocketTimeoutException e) {
        tick();
        checkIdle.run();
        continue;
      } catch (IOException e) {
        if (!isRunning()) return;
        throw e;
      }
      if (size < 0) {
        finish(new EOFException("Local end-of-stream"));
        return;
      }
      if (size > 0) {
        sendData(buffer, size);
        state.lastTrafficNanos.set(System.nanoTime());
      }
      tick();
      checkIdle.run();
    }
  }

  private void writeLoop() {
    long delivered = 0;
    try {
      while (isRunning()) {
        val data = inbound.poll(wakeMillis, MILLISECONDS);
        if (data == null) {
          tick();
          continue;
        }
        if (data == EOS) {
          finish(new ServerClosedException("Target end-of-stream"));
          return;
        }
        state.out.write(data);
        state.out.flush();
        queuedBytes.addAndGet(-data.length);
        state.lastTrafficNanos.set(System.nanoTime());
        delivered += data.length;
        if (delivered >= grantThreshold) {
          unacknowledgedBytes.addAndGet(-delivered);
          send(StreamMessage.encodeWindow(delivered));
          delivered = 0;
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      finish(e);
    } catch (Exception e) {
      finish(e);
    }
  }

  private boolean isRunning() {
    return !finished.get() && active.getAsBoolean();
  }

  private void sendData(byte[] buffer, int size) throws IOException {
    val compression = state.host.getCompression();
    if (compression.getType() != CompressionType.NONE
        && size >= compression.getMinRequestSize().toBytes()) {
      val compressed =
          compressorCache.apply(compression.getType().name()).compress(Arrays.copyOf(buffer, size));
      send(StreamMessage.encodeData(true, compressed, 0, compressed.length));
    } else send(StreamMessage.encodeData(false, buffer, 0, size));
  }

  private void send(ByteBuffer message) throws IOException {
    val webSocket = opened.join();
    val timeoutNanos = 2 * pingIntervalNanos;
    try {
      if (!sendLock.tryLock(timeoutNanos, NANOSECONDS))
        throw new StreamBrokenException("Stream send timed out");
      try {
        webSocket.sendBinary(message, true).get(timeoutNanos, NANOSECONDS);
        lastSentNanos.set(System.nanoTime());
      } finally {
        sendLock.unlock();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new StreamBrokenException("Stream send interrupted", e);
    } catch (TimeoutException e) {
      throw new StreamBrokenException("Stream send timed out", e);
    } catch (ExecutionException e) {
      throw new StreamBrokenException("Stream send failed", e.getCause());
    }
  }

  /**
   * Fails the session when the server sent nothing for two ping intervals, and sends a ping when
   * nothing was sent for one interval and no other send is in progress.
   */
  private void tick() throws IOException {
    val now = System.nanoTime();
    if (now - lastReceivedNanos.get() >= 2 * pingIntervalNanos)
      throw new StreamBrokenException("Stream server unresponsive");
    if (now - lastSentNanos.get() < pingIntervalNanos || !sendLock.tryLock()) return;
    try {
      opened.join().sendPing(EMPTY.duplicate()).get(2 * pingIntervalNanos, NANOSECONDS);
      lastSentNanos.set(System.nanoTime());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new StreamBrokenException("Stream ping interrupted", e);
    } catch (TimeoutException | ExecutionException e) {
      throw new StreamBrokenException("Stream ping failed", e);
    } finally {
      sendLock.unlock();
    }
  }

  @Override
  @Nullable public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
    lastReceivedNanos.set(System.nanoTime());
    if (finished.get()) return null;
    try {
      receive(data, last);
    } catch (StreamProtocolException e) {
      finish(e);
      return null;
    }
    webSocket.request(1);
    return null;
  }

  private void receive(ByteBuffer data, boolean last) {
    val bytes = new byte[data.remaining()];
    data.get(bytes);
    assembling.write(bytes, 0, bytes.length);
    if (unacknowledgedBytes.get() + Math.max(0, assembling.size() - 1) > window)
      throw new StreamProtocolException("Stream receive window exceeded");
    if (!last) return;
    val message = StreamMessage.decode(ByteBuffer.wrap(assembling.toByteArray()));
    assembling.reset();
    if (message.type() != MSG_DATA)
      throw new StreamProtocolException("Unexpected stream message type: " + message.type());
    val payload = message.payloadBytes();
    if (payload.length == 0) return;
    unacknowledgedBytes.addAndGet(payload.length);
    queuedBytes.addAndGet(payload.length);
    inbound.add(payload);
  }

  @Override
  @Nullable public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
    lastReceivedNanos.set(System.nanoTime());
    finish(new StreamProtocolException("Unexpected text message"));
    return null;
  }

  @Override
  @Nullable public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
    lastReceivedNanos.set(System.nanoTime());
    webSocket.request(1);
    return null;
  }

  @Override
  @Nullable public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
    return onPing(webSocket, message);
  }

  @Override
  @Nullable public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
    lastReceivedNanos.set(System.nanoTime());
    if (statusCode == WebSocket.NORMAL_CLOSURE && CLOSE_REASON_EOS.equals(reason)) inbound.add(EOS);
    else
      finish(
          new ServerClosedException(
              "Stream closed by server: " + statusCode + (reason.isEmpty() ? "" : " " + reason)));
    return null;
  }

  @Override
  public void onError(WebSocket webSocket, Throwable error) {
    finish(new StreamBrokenException("Stream failed", error));
  }

  /**
   * Ends the session exactly once: unregisters it and closes the local socket, then closes the
   * WebSocket unless the server already closed it. A local end, idle timeout, or client stop is
   * sent as {@code 1000}, a protocol violation as {@code 1002}; a broken stream is aborted.
   */
  @SuppressWarnings({"DataFlowIssue", "ConstantValue"})
  private void finish(Throwable cause) {
    if (!finished.compareAndSet(false, true)) return;
    inbound.clear();
    closeLocal.accept(cause);
    val webSocket = opened.getNow(null);
    if (webSocket == null || webSocket.isInputClosed()) return;
    if (cause instanceof StreamBrokenException) {
      webSocket.abort();
      return;
    }
    val code = cause instanceof StreamProtocolException ? 1002 : WebSocket.NORMAL_CLOSURE;
    Try.of(() -> webSocket.sendClose(code, ""))
        .onFailure(e -> webSocket.abort())
        .forEach(f ->
            f.whenComplete((ws, e) -> {
              if (e != null) webSocket.abort();
            }));
    CompletableFuture.delayedExecutor(CLOSE_LINGER.toMillis(), MILLISECONDS)
        .execute(() -> {
          if (!webSocket.isInputClosed()) webSocket.abort();
        });
    log.debug("finish: id={}, code={} - {}", state.connection.id(), code, cause.toString());
  }

  /** Signals that the WebSocket itself failed, so it is aborted rather than closed. */
  static final class StreamBrokenException extends IOException {
    StreamBrokenException(String message) {
      super(message);
    }

    StreamBrokenException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
