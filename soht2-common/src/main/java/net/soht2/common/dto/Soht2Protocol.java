/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.common.dto;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * Protocol constants shared by the SOHT2 client and server for the duplex and stream transports:
 * header names, header values, path suffixes, and stream message types.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class Soht2Protocol {

  /** Defines how tunneled bytes travel between the client and the server. */
  public enum TransportType {
    /**
     * Independent upload and download requests per session; the server answers a held download as
     * soon as target data is available. Falls back to {@link #SIMPLE} when the server does not
     * advertise duplex support.
     */
    DUPLEX,
    /** A single request per round trip that carries both directions, with client-side polling. */
    SIMPLE,
    /**
     * One WebSocket per session that carries both directions as binary messages. Falls back to
     * {@link #DUPLEX} (or {@link #SIMPLE}) on the same connection when the server does not
     * advertise stream support or the upgrade fails.
     */
    STREAM;

    /** Returns the lowercase wire name of this transport, e.g. {@value #TRANSPORT_DUPLEX}. */
    public String wireName() {
      return switch (this) {
        case DUPLEX -> TRANSPORT_DUPLEX;
        case SIMPLE -> TRANSPORT_SIMPLE;
        case STREAM -> TRANSPORT_STREAM;
      };
    }
  }

  /** The {@link #HEADER_TRANSPORTS} entry for a duplex transport. */
  public static final String TRANSPORT_DUPLEX = "duplex";

  /** The {@link #HEADER_TRANSPORTS} entry for a simple transport. */
  public static final String TRANSPORT_SIMPLE = "simple";

  /** The {@link #HEADER_TRANSPORTS} entry for a stream transport. */
  public static final String TRANSPORT_STREAM = "stream";

  /**
   * Response header of the open request that lists every transport supported by a server, comma
   * separated (e.g. {@code simple, duplex, stream}). A client uses a transport only when it is
   * listed here; a response without this header supports only the simple transport.
   */
  public static final String HEADER_TRANSPORTS = "X-SOHT2-Transports";

  /** The value of {@link #HEADER_TRANSPORTS} sent by a server that supports every transport. */
  public static final String TRANSPORTS_ALL =
      TRANSPORT_SIMPLE + ", " + TRANSPORT_DUPLEX + ", " + TRANSPORT_STREAM;

  /**
   * Stream upgrade request header naming the compression of {@link #MSG_DATA_COMPRESSED} messages
   * ({@code gzip} or {@code deflate}); absent when the client does not compress.
   */
  public static final String HEADER_STREAM_ENCODING = "X-SOHT2-Stream-Encoding";

  /** Stream message type: raw tunnel bytes (both directions). */
  public static final byte MSG_DATA = 0;

  /** Stream message type: tunnel bytes compressed with the session encoding (client to server). */
  public static final byte MSG_DATA_COMPRESSED = 1;

  /** Stream message type: 8-byte big-endian receive-window credit increment (client to server). */
  public static final byte MSG_WINDOW = 2;

  /** Close reason sent with a normal close when the target reached end-of-stream. */
  public static final String CLOSE_REASON_EOS = "eos";

  /** Request header carrying the per-lane sequence number of an upload or download request. */
  public static final String HEADER_SEQ = "X-SOHT2-Seq";

  /** Response header that marks a {@code 410 Gone} download response as target end-of-stream. */
  public static final String HEADER_EOS = "X-SOHT2-EOS";

  /** The value of {@link #HEADER_EOS} for an end-of-stream response. */
  public static final String EOS_VALUE = "true";

  /** The path suffix of the upload lane, relative to {@code /api/connection/{id}}. */
  public static final String PATH_UPLOAD = "upload";

  /** The path suffix of the download lane, relative to {@code /api/connection/{id}}. */
  public static final String PATH_DOWNLOAD = "download";

  /** The path suffix of the stream WebSocket, relative to {@code /api/connection/{id}}. */
  public static final String PATH_STREAM = "stream";
}
