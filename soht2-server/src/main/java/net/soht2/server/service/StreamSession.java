/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static net.soht2.common.dto.Soht2Protocol.CLOSE_REASON_EOS;
import static net.soht2.common.dto.Soht2Protocol.MSG_DATA;
import static net.soht2.common.dto.Soht2Protocol.MSG_DATA_COMPRESSED;
import static net.soht2.common.dto.Soht2Protocol.MSG_WINDOW;
import static net.soht2.common.util.AuxUtil.readAvailable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.function.BiFunction;
import lombok.Builder;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.common.dto.StreamMessage;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

/**
 * A stream transport session: one WebSocket that carries both directions of a {@link
 * ServerConnection}.
 *
 * <p>Inbound messages are handled on the WebSocket container thread: each message is assembled from
 * its fragments (bounded by the configured maximum size), decoded, and written to the target
 * synchronously, so a slow target pushes back on the client. Outbound target bytes are sent by a
 * single pump on a virtual thread, only within the reception window granted by the client.
 */
@Slf4j
public class StreamSession {

  /** The close status sent after the final target bytes when the target closes its connection. */
  public static final CloseStatus EOS = CloseStatus.NORMAL.withReason(CLOSE_REASON_EOS);

  private static final Duration CREDIT_RECHECK = Duration.ofSeconds(1);

  private final ServerConnection sc;
  private final WebSocketSession session;
  private final @Nullable String encoding;
  private final BiFunction<byte[], @Nullable String, byte[]> decompressor;
  private final long maxMessageSize;
  private final int socketReadTimeoutMillis;

  // touched by the inbound container thread only
  private @Nullable ByteArrayOutputStream assembly;

  /**
   * Creates a stream session; call {@link #start()} to attach it and start the outbound pump.
   *
   * @param sc the connection carried by the stream
   * @param session the WebSocket session
   * @param encoding the compression encoding of {@code DATA_COMPRESSED} messages, or {@code null}
   * @param decompressor decompresses a payload with the given encoding, throwing a {@code 413}
   *     {@link ResponseStatusException} when the result would exceed the maximum request size
   * @param maxMessageSize the maximum size of one inbound message, including its type byte
   * @param socketReadTimeoutMillis the target read timeout used by the pump between checks
   */
  @Builder
  private StreamSession(
      ServerConnection sc,
      WebSocketSession session,
      @Nullable String encoding,
      BiFunction<byte[], @Nullable String, byte[]> decompressor,
      long maxMessageSize,
      int socketReadTimeoutMillis) {
    this.sc = sc;
    this.session = session;
    this.encoding = encoding;
    this.decompressor = decompressor;
    this.maxMessageSize = maxMessageSize;
    this.socketReadTimeoutMillis = socketReadTimeoutMillis;
  }

  /** Attaches the WebSocket to the connection and starts the outbound pump. */
  public void start() {
    sc.attachStream(session);
    Thread.ofVirtual().name("soht2-stream-" + sc.soht2().id()).start(this::pump);
  }

  /**
   * Handles one inbound message fragment.
   *
   * @param fragment the fragment payload; only valid during this call
   * @param last whether this fragment completes the message
   */
  public void receive(ByteBuffer fragment, boolean last) {
    if (!sc.isOpened()) return;
    val assembled = assembly == null ? 0 : assembly.size();
    if (assembled + (long) fragment.remaining() > maxMessageSize) {
      assembly = null;
      fail(CloseStatus.TOO_BIG_TO_PROCESS, "message exceeds " + maxMessageSize + " bytes");
      return;
    }
    if (assembly == null && last) {
      process(fragment);
      return;
    }
    if (assembly == null) assembly = new ByteArrayOutputStream(fragment.remaining() * 2);
    val bytes = new byte[fragment.remaining()];
    fragment.get(bytes);
    assembly.writeBytes(bytes);
    if (last) {
      val message = ByteBuffer.wrap(assembly.toByteArray());
      assembly = null;
      process(message);
    }
  }

  /**
   * Handles the end of the WebSocket: closes the connection, which closes the target.
   *
   * @param status the close status of the WebSocket
   */
  public void closed(CloseStatus status) {
    log.debug("closed: id={}, status={}", sc.soht2().id(), status);
    sc.close();
  }

  private void process(ByteBuffer buffer) {
    final StreamMessage message;
    try {
      message = StreamMessage.decode(buffer);
    } catch (StreamMessage.StreamProtocolException e) {
      fail(CloseStatus.PROTOCOL_ERROR, e.getMessage());
      return;
    }
    switch (message.type()) {
      case MSG_WINDOW -> sc.addCredits(message.window());
      case MSG_DATA -> write(message.payloadBytes());
      case MSG_DATA_COMPRESSED -> {
        if (encoding == null) fail(CloseStatus.PROTOCOL_ERROR, "compressed data without encoding");
        else decompress(message.payloadBytes());
      }
      default -> fail(CloseStatus.PROTOCOL_ERROR, "unexpected message type " + message.type());
    }
  }

  private void decompress(byte[] payload) {
    final byte[] data;
    try {
      data = decompressor.apply(payload, encoding);
    } catch (ResponseStatusException e) {
      if (e.getStatusCode().isSameCodeAs(HttpStatus.CONTENT_TOO_LARGE))
        fail(CloseStatus.TOO_BIG_TO_PROCESS, e.getReason());
      else fail(CloseStatus.SERVER_ERROR, e.getReason());
      return;
    } catch (RuntimeException e) {
      fail(CloseStatus.PROTOCOL_ERROR, "malformed compressed data: " + e);
      return;
    }
    write(data);
  }

  private void write(byte[] data) {
    if (data.length == 0) return;
    sc.writeLock().lock();
    try {
      if (!sc.isOpened()) return;
      sc.outputStream().write(data);
      sc.outputStream().flush();
      sc.addBytesWritten(data.length);
      sc.lastActivity(LocalDateTime.now(ZoneId.systemDefault()));
    } catch (IOException e) {
      if (sc.isOpened()) fail(CloseStatus.SERVER_ERROR, "target write failed: " + e);
    } finally {
      ServerConnection.unlock(sc.writeLock());
    }
  }

  @SuppressWarnings({"java:S3776", "java:S135", "java:S1141", "java:S3626"})
  private void pump() {
    val id = sc.soht2().id();
    val buffer = sc.readBuffer();
    log.debug("pump: id={} - started", id);
    try {
      sc.readLock().lock();
      try {
        sc.soTimeout(socketReadTimeoutMillis);
      } finally {
        ServerConnection.unlock(sc.readLock());
      }
      while (sc.isOpened()) {
        val credits = sc.awaitCredits(CREDIT_RECHECK);
        if (credits <= 0) continue;
        val limit = (int) Math.min(credits, buffer.length);

        final int length;
        sc.readLock().lock();
        try {
          length =
              readAvailable(
                  sc.inputStream(), buffer, sc.inputStream().read(buffer, 0, limit), limit);
        } catch (SocketTimeoutException e) {
          continue;
        } finally {
          ServerConnection.unlock(sc.readLock());
        }

        if (length < 0) {
          log.info("pump: id={} - target end-of-stream", id);
          sc.targetEof().set(true);
          sc.closeStream(EOS);
          sc.close();
          return;
        }
        if (length == 0) continue;

        sc.addBytesRead(length);
        sc.lastActivity(LocalDateTime.now(ZoneId.systemDefault()));
        if (!send(StreamMessage.encodeData(false, buffer, 0, length))) return;
        sc.useCredits(length);
      }
    } catch (IOException e) {
      if (sc.isOpened()) fail(CloseStatus.SERVER_ERROR, "target read failed: " + e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fail(CloseStatus.GOING_AWAY, "pump interrupted");
    } catch (RuntimeException e) {
      fail(CloseStatus.SERVER_ERROR, "pump failed: " + e);
    } finally {
      log.debug("pump: id={} - stopped", id);
    }
  }

  private boolean send(ByteBuffer message) {
    try {
      session.sendMessage(new BinaryMessage(message));
      return true;
    } catch (IOException | RuntimeException e) {
      if (sc.isOpened()) {
        log.warn("send: id={} - {}, closing", sc.soht2().id(), e.toString());
        sc.close();
      }
      return false;
    }
  }

  private void fail(CloseStatus status, @Nullable String reason) {
    log.warn("stream: id={} - {}, closing with {}", sc.soht2().id(), reason, status.getCode());
    sc.closeStream(status);
    sc.close();
  }
}
