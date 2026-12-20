/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.common.dto;

import static net.soht2.common.dto.Soht2Protocol.MSG_DATA;
import static net.soht2.common.dto.Soht2Protocol.MSG_DATA_COMPRESSED;
import static net.soht2.common.dto.Soht2Protocol.MSG_WINDOW;

import java.nio.ByteBuffer;
import lombok.val;

/**
 * A decoded stream transport message: a 1-byte type prefix ({@link Soht2Protocol#MSG_DATA}, {@link
 * Soht2Protocol#MSG_DATA_COMPRESSED}, or {@link Soht2Protocol#MSG_WINDOW}) followed by its payload.
 *
 * @param type the message type
 * @param payload the payload after the type byte; a read-only view of the decoded message
 */
public record StreamMessage(byte type, ByteBuffer payload) {

  /** Size of a {@link Soht2Protocol#MSG_WINDOW} payload: an 8-byte big-endian credit increment. */
  public static final int WINDOW_PAYLOAD_SIZE = Long.BYTES;

  /**
   * Encodes a data message.
   *
   * @param compressed {@code true} for {@link Soht2Protocol#MSG_DATA_COMPRESSED}
   * @param bytes the source array
   * @param offset the offset of the payload in {@code bytes}
   * @param length the payload length
   * @return a buffer ready for reading, holding the type byte and the payload
   */
  public static ByteBuffer encodeData(boolean compressed, byte[] bytes, int offset, int length) {
    return ByteBuffer.allocate(1 + length)
        .put(compressed ? MSG_DATA_COMPRESSED : MSG_DATA)
        .put(bytes, offset, length)
        .flip();
  }

  /**
   * Encodes a {@link Soht2Protocol#MSG_WINDOW} message.
   *
   * @param credit the credit increment in bytes; must not be negative
   * @return a buffer ready for reading
   */
  public static ByteBuffer encodeWindow(long credit) {
    if (credit < 0) throw new IllegalArgumentException("negative window credit: " + credit);
    return ByteBuffer.allocate(1 + WINDOW_PAYLOAD_SIZE).put(MSG_WINDOW).putLong(credit).flip();
  }

  /**
   * Decodes a message without copying its payload.
   *
   * @param message the whole binary message; its position is not changed
   * @return the decoded message
   * @throws StreamProtocolException on an empty message, an unknown type, or a malformed window
   */
  public static StreamMessage decode(ByteBuffer message) {
    if (!message.hasRemaining()) throw new StreamProtocolException("empty stream message");
    val type = message.get(message.position());
    val payload = message.slice(message.position() + 1, message.remaining() - 1).asReadOnlyBuffer();
    return switch (type) {
      case MSG_DATA, MSG_DATA_COMPRESSED -> new StreamMessage(type, payload);
      case MSG_WINDOW -> {
        if (payload.remaining() != WINDOW_PAYLOAD_SIZE || payload.getLong(0) < 0)
          throw new StreamProtocolException("malformed window message");
        yield new StreamMessage(type, payload);
      }
      default -> throw new StreamProtocolException("unknown stream message type: " + type);
    };
  }

  /**
   * Returns the credit increment of a {@link Soht2Protocol#MSG_WINDOW} message.
   *
   * @return the credit in bytes
   * @throws IllegalStateException if this is not a window message
   */
  public long window() {
    if (type != MSG_WINDOW) throw new IllegalStateException("not a window message: " + type);
    return payload.getLong(0);
  }

  /**
   * Copies the payload into a new array.
   *
   * @return the payload bytes
   */
  public byte[] payloadBytes() {
    val bytes = new byte[payload.remaining()];
    payload.duplicate().get(bytes);
    return bytes;
  }

  /** Thrown when a stream message violates the stream wire format. */
  public static class StreamProtocolException extends RuntimeException {
    /**
     * Creates the exception.
     *
     * @param message the violation
     */
    public StreamProtocolException(String message) {
      super(message);
    }
  }
}
