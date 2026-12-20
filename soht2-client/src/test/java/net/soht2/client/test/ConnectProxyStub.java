/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.client.test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import lombok.val;

/**
 * A minimal HTTP proxy for client tests that supports only {@code CONNECT} tunneling and, when
 * credentials are given, requires Basic proxy authentication (answering 407 otherwise).
 */
public final class ConnectProxyStub implements AutoCloseable {

  private final ServerSocket serverSocket;
  private final String expectedAuth;
  private final List<String> requests = new CopyOnWriteArrayList<>();

  public ConnectProxyStub(String username, String password) throws IOException {
    this.expectedAuth =
        username != null
            ? "basic "
                + Base64.getEncoder()
                    .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8))
                    .toLowerCase()
            : null;
    this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofVirtual().name("proxy-stub-accept").start(this::acceptLoop);
  }

  public int port() {
    return serverSocket.getLocalPort();
  }

  /** Each request as {@code METHOD+auth} or {@code METHOD-noauth}, in arrival order. */
  public List<String> requests() {
    return requests;
  }

  private void acceptLoop() {
    while (!serverSocket.isClosed()) {
      try {
        val socket = serverSocket.accept();
        Thread.ofVirtual().start(() -> serve(socket));
      } catch (IOException e) {
        return;
      }
    }
  }

  @SuppressWarnings({"java:S6126", "TextBlockMigration"})
  private void serve(Socket socket) {
    try (socket) {
      val in = socket.getInputStream();
      val out = socket.getOutputStream();
      while (true) {
        val headers = WsStubServer.readHeaders(in);
        val first = headers.get(":request");
        if (first == null || first.isEmpty()) return;
        val proxyAuth = headers.getOrDefault("proxy-authorization", "").toLowerCase();
        val authorized = expectedAuth == null || proxyAuth.equals(expectedAuth);
        requests.add(first.split(" ")[0] + (proxyAuth.isEmpty() ? "-noauth" : "+auth"));
        if (!authorized) {
          write(
              out,
              "HTTP/1.1 407 Proxy Authentication Required\r\n"
                  + "Proxy-Authenticate: Basic realm=\"stub\"\r\nContent-Length: 0\r\n\r\n");
          continue;
        }
        if (!first.startsWith("CONNECT ")) {
          write(out, "HTTP/1.1 405 Only CONNECT\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
          return;
        }
        val hostPort = first.split(" ")[1];
        val idx = hostPort.lastIndexOf(':');
        try (val target =
            new Socket(hostPort.substring(0, idx), Integer.parseInt(hostPort.substring(idx + 1)))) {
          write(out, "HTTP/1.1 200 Connection established\r\n\r\n");
          val up = Thread.ofVirtual().start(() -> pipe(in, target));
          target.getInputStream().transferTo(out);
          up.join(1000);
        }
        return;
      }
    } catch (IOException | InterruptedException ignored) {
      // the peer went away
    }
  }

  private static void pipe(InputStream in, Socket target) {
    try {
      in.transferTo(target.getOutputStream());
    } catch (IOException ignored) {
      // the peer went away
    }
  }

  private static void write(OutputStream out, String s) throws IOException {
    out.write(s.getBytes(StandardCharsets.US_ASCII));
    out.flush();
  }

  @Override
  public void close() throws IOException {
    serverSocket.close();
  }
}
