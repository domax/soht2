/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.client.test;

import static net.soht2.common.dto.Soht2Protocol.MSG_DATA_COMPRESSED;
import static net.soht2.common.dto.Soht2Protocol.MSG_WINDOW;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;
import lombok.val;
import net.soht2.client.test.WsStubServer.Message;
import net.soht2.common.compress.Compressor;
import net.soht2.common.dto.StreamMessage;

/**
 * A stub of the server side of the stream transport for client tests. Every upgraded WebSocket
 * becomes a {@link Session} that records received data, credits, pings, and the close code, and
 * lets a test send data within the granted credits.
 */
public final class StreamServerStub implements AutoCloseable {

  /** The server side of one stream session. */
  public static final class Session {
    private final WsStubServer.Conn conn;
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();
    private final Object creditLock = new Object();
    private long credits;
    private final AtomicInteger pings = new AtomicInteger();
    private final AtomicInteger compressedMessages = new AtomicInteger();
    private final CountDownLatch closed = new CountDownLatch(1);
    private volatile int closeCode = -1;
    private volatile boolean answerPings = true;

    Session(WsStubServer.Conn conn) {
      this.conn = conn;
    }

    public Map<String, String> headers() {
      return conn.headers();
    }

    public synchronized byte[] received() {
      return received.toByteArray();
    }

    public synchronized int receivedSize() {
      return received.size();
    }

    @SuppressWarnings("unused")
    public long credits() {
      synchronized (creditLock) {
        return credits;
      }
    }

    public int pings() {
      return pings.get();
    }

    public int compressedMessages() {
      return compressedMessages.get();
    }

    public void answerPings(boolean answer) {
      this.answerPings = answer;
    }

    /** The close code sent by the client, or -1 when the connection ended without one. */
    public int awaitClose(long seconds) throws InterruptedException {
      return closed.await(seconds, TimeUnit.SECONDS) ? closeCode : -2;
    }

    public boolean isClosed() {
      return closed.getCount() == 0;
    }

    /**
     * Sends {@code data} as {@code DATA} messages of at most {@code chunk} bytes within credits.
     */
    public void send(byte[] data, int chunk) throws IOException, InterruptedException {
      var offset = 0;
      while (offset < data.length) {
        int size;
        synchronized (creditLock) {
          while (credits == 0) {
            if (isClosed()) throw new IOException("closed");
            creditLock.wait(100);
          }
          size = (int) Math.min(Math.min(credits, chunk), data.length - offset);
          credits -= size;
        }
        val message = StreamMessage.encodeData(false, data, offset, size);
        val bytes = new byte[message.remaining()];
        message.get(bytes);
        conn.sendBinary(bytes);
        offset += size;
      }
    }

    public void close(int code, String reason) throws IOException {
      conn.sendClose(code, reason);
    }

    public void drop() throws IOException {
      conn.socket().close();
    }

    void run(ToIntFunction<Session> onClose) {
      try {
        while (true) {
          val msg = conn.read();
          switch (msg.opcode()) {
            case Message.BINARY -> receive(msg.payload());
            case Message.PING -> {
              pings.incrementAndGet();
              if (answerPings) conn.send(Message.PONG, msg.payload());
            }
            case Message.CLOSE -> {
              closeCode = msg.closeCode();
              if (closeCode != 1005) conn.sendClose(onClose.applyAsInt(this), "");
              return;
            }
            default -> {
              // ignore pongs
            }
          }
        }
      } catch (IOException e) {
        // the client went away
      } finally {
        closed.countDown();
        synchronized (creditLock) {
          creditLock.notifyAll();
        }
      }
    }

    private void receive(byte[] payload) {
      val message = StreamMessage.decode(ByteBuffer.wrap(payload));
      if (message.type() == MSG_WINDOW) {
        synchronized (creditLock) {
          credits += message.window();
          creditLock.notifyAll();
        }
        return;
      }
      var data = message.payloadBytes();
      if (message.type() == MSG_DATA_COMPRESSED) {
        compressedMessages.incrementAndGet();
        data =
            Compressor.compressorCache
                .apply(conn.headers().get("x-soht2-stream-encoding").toUpperCase())
                .decompress(data);
      }
      synchronized (this) {
        received.writeBytes(data);
      }
    }
  }

  private final WsStubServer server;
  private final BlockingQueue<Session> sessions = new LinkedBlockingQueue<>();

  public StreamServerStub() throws IOException {
    this((WsStubServer.Handler) conn -> {});
  }

  /** Creates a stub whose upgrade status is decided by {@code statusHandler}. */
  public StreamServerStub(WsStubServer.Handler statusHandler) throws IOException {
    this.server =
        new WsStubServer(
            new WsStubServer.Handler() {
              @Override
              public int status(Map<String, String> headers) {
                return statusHandler.status(headers);
              }

              @Override
              public void handle(WsStubServer.Conn conn) {
                val session = new Session(conn);
                sessions.add(session);
                session.run(s -> 1000);
              }
            },
            null,
            false);
  }

  public int port() {
    return server.port();
  }

  public int handshakes() {
    return server.handshakes().size();
  }

  /** Waits for the next upgraded session. */
  public Session nextSession() throws InterruptedException {
    val session = sessions.poll(10, TimeUnit.SECONDS);
    if (session == null) throw new AssertionError("no stream session");
    return session;
  }

  @Override
  public void close() throws IOException {
    server.close();
  }
}
