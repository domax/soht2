/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.client.test;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.SSLContext;
import lombok.SneakyThrows;
import lombok.val;

/**
 * A minimal RFC 6455 WebSocket server for client tests, plain or TLS, on the loopback address.
 *
 * <p>Each accepted connection gets the upgrade request headers and a {@link Conn} handed to the
 * {@link Handler}. A handler may reject the upgrade by returning a non-101 status from {@link
 * Handler#status(Map)}.
 */
public final class WsStubServer implements AutoCloseable {

  /** Handles one WebSocket connection. */
  public interface Handler {
    /** The status to answer the upgrade with; anything other than 101 rejects it. */
    default int status(Map<String, String> headers) {
      return 101;
    }

    void handle(Conn conn) throws Exception;
  }

  /** One WebSocket frame or assembled message. */
  public record Message(int opcode, byte[] payload) {
    public static final int BINARY = 2;
    public static final int CLOSE = 8;
    public static final int PING = 9;
    public static final int PONG = 10;

    public int closeCode() {
      return payload.length >= 2 ? ((payload[0] & 0xff) << 8) | (payload[1] & 0xff) : 1005;
    }

    @SuppressWarnings("unused")
    public String closeReason() {
      return payload.length > 2
          ? new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8)
          : "";
    }
  }

  /** The server side of one WebSocket connection. */
  public static final class Conn {
    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final Map<String, String> headers;
    private final boolean autoPong;

    Conn(Socket socket, DataInputStream in, Map<String, String> headers, boolean autoPong)
        throws IOException {
      this.socket = socket;
      this.in = in;
      this.out = socket.getOutputStream();
      this.headers = headers;
      this.autoPong = autoPong;
    }

    /** Upgrade request headers with lowercase names. */
    public Map<String, String> headers() {
      return headers;
    }

    public Socket socket() {
      return socket;
    }

    /**
     * Reads the next data message (fragments assembled) or control frame; answers pings itself when
     * auto-pong is enabled.
     */
    public Message read() throws IOException {
      val msg = new ByteArrayOutputStream();
      int dataOpcode = -1;
      while (true) {
        int b0 = in.readUnsignedByte();
        int b1 = in.readUnsignedByte();
        int op = b0 & 0x0f;
        long len = b1 & 0x7f;
        if (len == 126) len = in.readUnsignedShort();
        else if (len == 127) len = in.readLong();
        val mask = new byte[4];
        if ((b1 & 0x80) != 0) in.readFully(mask);
        val payload = new byte[(int) len];
        in.readFully(payload);
        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
        if (op >= 8) {
          if (op == Message.PING && autoPong) {
            send(Message.PONG, payload);
            continue;
          }
          return new Message(op, payload);
        }
        if (op != 0) dataOpcode = op;
        msg.writeBytes(payload);
        if ((b0 & 0x80) != 0) return new Message(dataOpcode, msg.toByteArray());
      }
    }

    public void sendBinary(byte[] payload) throws IOException {
      send(Message.BINARY, payload);
    }

    @SuppressWarnings("unused")
    public void sendPing() throws IOException {
      send(Message.PING, new byte[0]);
    }

    public void sendClose(int code, String reason) throws IOException {
      val r = reason.getBytes(StandardCharsets.UTF_8);
      val p = new byte[2 + r.length];
      p[0] = (byte) (code >> 8);
      p[1] = (byte) code;
      System.arraycopy(r, 0, p, 2, r.length);
      send(Message.CLOSE, p);
    }

    public synchronized void send(int opcode, byte[] p) throws IOException {
      val h = new ByteArrayOutputStream();
      h.write(0x80 | opcode);
      if (p.length < 126) h.write(p.length);
      else if (p.length < 65536) {
        h.write(126);
        h.write(p.length >> 8);
        h.write(p.length);
      } else {
        h.write(127);
        for (int i = 7; i >= 0; i--) h.write((int) ((long) p.length >> (8 * i)));
      }
      out.write(h.toByteArray());
      out.write(p);
      out.flush();
    }
  }

  private final ServerSocket serverSocket;
  private final Handler handler;
  private final boolean autoPong;
  private final List<Socket> sockets = new CopyOnWriteArrayList<>();
  private final Queue<Map<String, String>> handshakes = new ConcurrentLinkedQueue<>();

  public WsStubServer(Handler handler) throws IOException {
    this(handler, null, true);
  }

  public WsStubServer(Handler handler, SSLContext sslContext, boolean autoPong) throws IOException {
    this.handler = handler;
    this.autoPong = autoPong;
    this.serverSocket =
        sslContext != null
            ? sslContext
                .getServerSocketFactory()
                .createServerSocket(0, 50, InetAddress.getLoopbackAddress())
            : new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofPlatform().daemon().name("ws-stub-accept").start(this::acceptLoop);
  }

  public int port() {
    return serverSocket.getLocalPort();
  }

  /** Upgrade request headers of every handshake, in arrival order. */
  public Queue<Map<String, String>> handshakes() {
    return handshakes;
  }

  private void acceptLoop() {
    while (!serverSocket.isClosed()) {
      try {
        val socket = serverSocket.accept();
        sockets.add(socket);
        Thread.ofPlatform().daemon().start(() -> serve(socket));
      } catch (IOException e) {
        return;
      }
    }
  }

  @SneakyThrows
  private void serve(Socket socket) {
    try (socket) {
      val in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
      val out = socket.getOutputStream();
      val headers = readHeaders(in);
      handshakes.add(headers);
      val status = handler.status(headers);
      if (status != 101) {
        out.write(
            ("HTTP/1.1 " + status + " Rejected\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return;
      }
      val accept =
          Base64.getEncoder()
              .encodeToString(
                  MessageDigest.getInstance("SHA-1")
                      .digest(
                          (headers.get("sec-websocket-key")
                                  + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                              .getBytes(StandardCharsets.US_ASCII)));
      out.write(
          ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                  + "Sec-WebSocket-Accept: "
                  + accept
                  + "\r\n\r\n")
              .getBytes(StandardCharsets.US_ASCII));
      out.flush();
      handler.handle(new Conn(socket, in, headers, autoPong));
    } catch (IOException ignored) {
      // the peer went away
    }
  }

  static Map<String, String> readHeaders(InputStream in) throws IOException {
    val head = new StringBuilder();
    int c;
    while ((c = in.read()) != -1) {
      head.append((char) c);
      if (head.length() >= 4 && head.substring(head.length() - 4).equals("\r\n\r\n")) break;
    }
    val headers = new LinkedHashMap<String, String>();
    val lines = head.toString().split("\r\n");
    if (lines.length > 0) headers.put(":request", lines[0]);
    for (int i = 1; i < lines.length; i++) {
      val idx = lines[i].indexOf(':');
      if (idx > 0)
        headers.put(
            lines[i].substring(0, idx).trim().toLowerCase(), lines[i].substring(idx + 1).trim());
    }
    return headers;
  }

  @Override
  public void close() throws IOException {
    serverSocket.close();
    for (val s : sockets) {
      try {
        s.close();
      } catch (IOException ignored) {
        // already closed
      }
    }
  }
}
