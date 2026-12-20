/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.client.service;

import static net.soht2.common.compress.Compressor.compressorCache;
import static net.soht2.common.dto.Soht2Protocol.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import lombok.val;
import net.soht2.client.config.HttpClientConfig;
import net.soht2.client.config.Soht2ClientConfig;
import net.soht2.client.config.Soht2ClientProperties;
import net.soht2.common.compress.CompressionType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.client.autoconfigure.HttpClientAutoConfiguration;
import org.springframework.boot.http.client.autoconfigure.imperative.ImperativeHttpClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.unit.DataSize;
import org.springframework.web.client.RestClient;

class SimpleTransportTest {

  @Test
  void activeDownloadsDrainTwentyChunksWithinOneSecond() throws Exception {
    try (val fixture = new Fixture()) {
      val chunk = new byte[8192];
      Arrays.fill(chunk, (byte) 73);
      fixture.handler =
          (session, body) -> session.requests.get() <= 20 ? Response.data(chunk) : Response.GONE;
      fixture.run(client -> {
        try (val socket = fixture.connect()) {
          val first = socket.getInputStream().readNBytes(chunk.length);
          val started = System.nanoTime();
          assertThat(first).isEqualTo(chunk);
          val expected = new byte[19 * chunk.length];
          Arrays.fill(expected, (byte) 73);
          assertThat(socket.getInputStream().readNBytes(expected.length)).isEqualTo(expected);
          val elapsed = Duration.ofNanos(System.nanoTime() - started);
          assertThat(elapsed).isLessThan(Duration.ofSeconds(1));
          System.out.println("simple active drain (20 x 8KB): " + elapsed.toMillis() + " ms");
          assertThat(socket.getInputStream().read()).isEqualTo(-1);
        }
      });
    }
  }

  @Test
  void localInputWakesMaximumIdleBackoff() throws Exception {
    try (val fixture = new Fixture()) {
      val received = new CountDownLatch(1);
      val receivedAt = new AtomicLong();
      fixture.handler =
          (session, body) -> {
            if (body.length > 0) {
              receivedAt.set(System.nanoTime());
              received.countDown();
            }
            return Response.data(body);
          };
      fixture.run(client -> {
        try (val socket = fixture.connect()) {
          fixture.awaitIdleWait();
          val started = System.nanoTime();
          socket.getOutputStream().write(new byte[] {1, 2, 3});
          assertThat(received.await(1, TimeUnit.SECONDS)).isTrue();
          val elapsed = Duration.ofNanos(receivedAt.get() - started);
          assertThat(elapsed).isLessThan(Duration.ofMillis(200));
          assertThat(socket.getInputStream().readNBytes(3)).containsExactly(1, 2, 3);
          System.out.println("simple idle upload wake: " + elapsed.toMillis() + " ms");
        }
      });
    }
  }

  @Test
  void localEofWakesMaximumIdleBackoff() throws Exception {
    try (val fixture = new Fixture()) {
      fixture.run(client -> {
        try (val socket = fixture.connect()) {
          fixture.awaitIdleWait();
          val started = System.nanoTime();
          socket.shutdownOutput();
          assertThat(socket.getInputStream().read()).isEqualTo(-1);
          assertThat(Duration.ofNanos(System.nanoTime() - started))
              .isLessThan(Duration.ofMillis(200));
        }
      });
    }
  }

  @Test
  void idlePollingRemainsBounded() throws Exception {
    try (val fixture = new Fixture()) {
      fixture.run(client -> {
        try (val ignored = fixture.connect()) {
          fixture.awaitIdleWait();
          val session = fixture.sessions.values().iterator().next();
          val initial = session.requests.get();
          await()
              .pollInterval(Duration.ofMillis(10))
              .during(Duration.ofSeconds(3))
              .atMost(Duration.ofSeconds(4))
              .untilAsserted(
                  () -> assertThat(session.requests.get() - initial).isLessThanOrEqualTo(4));
          System.out.println("simple idle polls in 3s: " + (session.requests.get() - initial));
        }
      });
    }
  }

  @Test
  void idleTtlShorterThanPollDelayClosesPromptly() throws Exception {
    try (val fixture = new Fixture()) {
      fixture.properties.setDisconnectOnIdleTimeout(Duration.ofMillis(200));
      fixture.run(client -> {
        try (val socket = fixture.connect()) {
          await()
              .pollInterval(Duration.ofMillis(1))
              .atMost(Duration.ofSeconds(1))
              .until(() -> !fixture.clientStates().isEmpty());
          val state =
              (ConnectionService.SessionState) fixture.clientStates().values().iterator().next();
          val lastTraffic = state.lastTrafficNanos.get();
          assertThat(socket.getInputStream().read()).isEqualTo(-1);
          val elapsed = Duration.ofNanos(System.nanoTime() - lastTraffic);
          assertThat(elapsed).isBetween(Duration.ofMillis(200), Duration.ofMillis(400));
          System.out.println("simple 200ms idle TTL: " + elapsed.toMillis() + " ms");
        }
      });
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = CompressionType.class,
      names = {"NONE", "GZIP"})
  void concurrentSessionsPreserveDistinctBidirectionalStreams(CompressionType compression)
      throws Exception {
    try (val fixture = new Fixture()) {
      fixture.host.getCompression().setType(compression);
      val uploads = new byte[16][];
      val downloads = new byte[16][];
      for (int i = 0; i < 16; i++) {
        uploads[i] = payload(i, 512 * 1024);
        uploads[i][0] = (byte) i;
        downloads[i] = payload(100 + i, 512 * 1024);
      }
      val blocked = new CountDownLatch(1);
      val release = new CountDownLatch(1);
      val otherCompleted = new CountDownLatch(1);
      fixture.handler =
          (session, body) -> {
            if (session.payloadId < 0 && body.length > 0) {
              session.payloadId = Byte.toUnsignedInt(body[0]);
              if (session.payloadId == 0) {
                blocked.countDown();
                assertThat(release.await(90, TimeUnit.SECONDS)).isTrue();
              }
            }
            session.upload.writeBytes(body);
            if (session.payloadId < 0) return Response.EMPTY;
            val expected = downloads[session.payloadId];
            val length =
                Math.min(
                    expected.length - session.downloadOffset,
                    new int[] {997, 8191, 4093, 16381}[session.requests.get() % 4]);
            if (length > 0) {
              val chunk =
                  Arrays.copyOfRange(
                      expected, session.downloadOffset, session.downloadOffset + length);
              session.downloadOffset += length;
              return Response.data(chunk);
            }
            return session.upload.size() == uploads[session.payloadId].length
                ? Response.GONE
                : Response.EMPTY;
          };
      fixture.run(client -> {
        val workers = Executors.newVirtualThreadPerTaskExecutor();
        val transfers = new ArrayList<CompletableFuture<Void>>();
        try {
          for (int i = 0; i < 16; i++) {
            val index = i;
            transfers.add(
                CompletableFuture.runAsync(
                    () -> {
                      try (val socket = fixture.connect()) {
                        socket.setSoTimeout(120000);
                        val writing =
                            workers.submit(() -> {
                              writeIrregular(socket, uploads[index]);
                              return null;
                            });
                        assertThat(socket.getInputStream().readNBytes(downloads[index].length))
                            .isEqualTo(downloads[index]);
                        writing.get(90, TimeUnit.SECONDS);
                        assertThat(socket.getInputStream().read()).isEqualTo(-1);
                        if (index != 0) otherCompleted.countDown();
                      } catch (Exception e) {
                        throw new AssertionError("Transfer " + index + " failed", e);
                      }
                    },
                    workers));
          }
          assertThat(blocked.await(30, TimeUnit.SECONDS)).isTrue();
          assertThat(otherCompleted.await(60, TimeUnit.SECONDS)).isTrue();
          assertThat(release.getCount()).isEqualTo(1);
          release.countDown();
          CompletableFuture.allOf(transfers.toArray(CompletableFuture[]::new))
              .get(120, TimeUnit.SECONDS);
          assertThat(fixture.sessions).hasSize(16);
          fixture
              .sessions
              .values()
              .forEach(session -> {
                assertThat(session.upload.toByteArray()).isEqualTo(uploads[session.payloadId]);
                assertThat(session.downloadOffset).isEqualTo(downloads[session.payloadId].length);
                assertThat(session.inFlight.get()).isZero();
                assertThat(session.deletes.get()).isZero();
                if (compression == CompressionType.GZIP)
                  assertThat(session.compressedUploads.get()).isPositive();
                else assertThat(session.compressedUploads.get()).isZero();
              });
          await().until(() -> fixture.clientStates().isEmpty());
        } finally {
          release.countDown();
          workers.shutdownNow();
          assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
      });
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = CompressionType.class,
      names = {"NONE", "GZIP"})
  void oldServerFallbackRelaysConnectAndOpaqueBytesBeforeGone(CompressionType compression)
      throws Exception {
    try (val fixture = new Fixture()) {
      fixture.properties.setTransport(TransportType.DUPLEX);
      fixture.advertiseDuplex = false;
      fixture.host.getCompression().setType(compression);
      val connect =
          "CONNECT example.invalid:443 HTTP/1.1\r\nHost: example.invalid:443\r\n\r\n"
              .getBytes(StandardCharsets.US_ASCII);
      val established =
          "HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
      val opaque = payload(37, 32771);
      fixture.handler =
          (session, body) -> {
            if (!session.connected) {
              session.upload.writeBytes(body);
              if (session.upload.size() < connect.length) return Response.EMPTY;
              assertThat(session.upload.toByteArray()).isEqualTo(connect);
              session.connected = true;
              session.upload.reset();
              return Response.data(established);
            }
            session.upload.writeBytes(body);
            if (body.length > 0) return Response.data(body);
            return session.upload.size() == opaque.length ? Response.GONE : Response.EMPTY;
          };
      fixture.run(client -> {
        try (val socket = fixture.connect()) {
          writeIrregular(socket, connect);
          assertThat(socket.getInputStream().readNBytes(established.length)).isEqualTo(established);
          writeIrregular(socket, opaque);
          assertThat(socket.getInputStream().readNBytes(opaque.length)).isEqualTo(opaque);
          assertThat(socket.getInputStream().read()).isEqualTo(-1);
          val session = fixture.sessions.values().iterator().next();
          assertThat(session.upload.toByteArray()).isEqualTo(opaque);
          assertThat(session.deletes.get()).isZero();
          assertThat(client.isSessionClosed(session.id)).isTrue();
        }
      });
    }
  }

  @Test
  void failedExchangeIsNotReplayedAfterTargetBytesWereApplied() throws Exception {
    try (val fixture = new Fixture()) {
      val sent = payload(41, 100);
      fixture.handler =
          (session, body) -> {
            session.upload.writeBytes(body);
            return new Response(500, new byte[0]);
          };
      fixture.run(client -> {
        try (val socket = fixture.connect()) {
          socket.getOutputStream().write(sent);
          assertThat(socket.getInputStream().read()).isEqualTo(-1);
          val session = fixture.sessions.values().iterator().next();
          await().until(() -> session.deletes.get() == 1);
          assertThat(session.requests.get()).isEqualTo(1);
          assertThat(session.upload.toByteArray()).isEqualTo(sent);
          assertThat(client.isSessionClosed(session.id)).isTrue();
        }
      });
    }
  }

  @Test
  void pendingExchangePreventsAnotherPostForTheSameSession() throws Exception {
    try (val fixture = new Fixture()) {
      val held = new CountDownLatch(1);
      val release = new CountDownLatch(1);
      val second = new CountDownLatch(1);
      fixture.handler =
          (session, body) -> {
            if (session.requests.get() == 1) {
              held.countDown();
              assertThat(release.await(3, TimeUnit.SECONDS)).isTrue();
            } else second.countDown();
            return Response.data(body);
          };
      fixture.run(client -> {
        try (val socket = fixture.connect()) {
          socket.getOutputStream().write(1);
          assertThat(held.await(2, TimeUnit.SECONDS)).isTrue();
          socket.getOutputStream().write(2);
          assertThat(second.await(100, TimeUnit.MILLISECONDS)).isFalse();
          assertThat(fixture.sessions.values().iterator().next().requests.get()).isEqualTo(1);
          release.countDown();
          assertThat(socket.getInputStream().readNBytes(2)).containsExactly(1, 2);
        } finally {
          release.countDown();
        }
      });
    }
  }

  private static byte[] payload(int seed, int size) {
    val bytes = new byte[size];
    new Random(seed).nextBytes(bytes);
    return bytes;
  }

  private static void writeIrregular(Socket socket, byte[] bytes) throws IOException {
    int offset = 0;
    while (offset < bytes.length) {
      val size = Math.min(bytes.length - offset, 97 + (offset % 13007));
      socket.getOutputStream().write(bytes, offset, size);
      offset += size;
    }
    socket.getOutputStream().flush();
  }

  @FunctionalInterface
  private interface ExchangeHandler {
    Response exchange(Session session, byte[] body) throws Exception;
  }

  @FunctionalInterface
  private interface ClientAction {
    void run(ConnectionService client) throws Exception;
  }

  private record Response(int status, byte[] body) {
    static final Response EMPTY = data(new byte[0]);
    static final Response GONE = new Response(410, new byte[0]);

    static Response data(byte[] bytes) {
      return new Response(200, bytes);
    }
  }

  private static final class Session {
    final UUID id = UUID.randomUUID();
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger inFlight = new AtomicInteger();
    final AtomicInteger deletes = new AtomicInteger();
    final AtomicLong firstRequestNanos = new AtomicLong();
    final AtomicInteger compressedUploads = new AtomicInteger();
    final ByteArrayOutputStream upload = new ByteArrayOutputStream();
    int payloadId = -1;
    int downloadOffset;
    boolean connected;
  }

  private static final class Fixture implements AutoCloseable {
    final Soht2ClientProperties properties = new Soht2ClientProperties();
    final Soht2ClientProperties.HostProperties host = new Soht2ClientProperties.HostProperties();
    final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    final ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
    final ExecutorService httpThreads = Executors.newVirtualThreadPerTaskExecutor();
    final HttpServer http;
    ExchangeHandler handler = (session, body) -> Response.EMPTY;
    boolean advertiseDuplex = true;
    ConnectionService client;
    int localPort;

    Fixture() throws IOException {
      http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      http.setExecutor(httpThreads);
      http.createContext("/api/connection", this::handle);
      http.start();
      host.setRemoteHost("localhost");
      host.setRemotePort(80);
      properties.setConnections(Set.of(host));
      properties.setUsername("test");
      properties.setPassword("test");
      properties.setTransport(TransportType.SIMPLE);
      properties.setMaxHttpConnections(64);
      properties.setReadBufferSize(DataSize.ofKilobytes(16));
      properties.setSocketReadTimeout(Duration.ofMillis(100));
      properties.setUrl(
          URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/api/connection"));
      properties.getPoll().setStrategy(Soht2ClientProperties.PollStrategyType.CONSTANT);
      properties.getPoll().setMaxDelay(Duration.ofSeconds(1));
    }

    @SuppressWarnings("DataFlowIssue")
    void run(ClientAction action) {
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  HttpClientAutoConfiguration.class, ImperativeHttpClientAutoConfiguration.class))
          .withUserConfiguration(HttpClientConfig.class, Soht2ClientConfig.class)
          .withBean(
              "soht2.client-net.soht2.client.config.Soht2ClientProperties",
              Soht2ClientProperties.class,
              () -> properties)
          .withBean(RestClient.Builder.class, RestClient::builder)
          .withPropertyValues(
              "spring.http.clients.imperative.factory=http-components",
              "spring.http.clients.read-timeout=PT5S",
              "spring.threads.virtual.enabled=true")
          .run(context -> {
            val rest = context.getBean(RestClient.class);
            val threads = context.getBean(ExecutorService.class);
            client =
                new ConnectionService(
                    properties,
                    new Soht2Client(rest, null, properties),
                    context.getBean(PollStrategy.class),
                    threads);
            try {
              val bound = new CountDownLatch(1);
              client.startConnections(h -> bound.countDown());
              assertThat(bound.await(2, TimeUnit.SECONDS)).isTrue();
              val listeners = (Set<?>) ReflectionTestUtils.getField(client, "serverSockets");
              assertThat(listeners).hasSize(1);
              localPort = ((ServerSocket) listeners.iterator().next()).getLocalPort();
              action.run(client);
            } finally {
              client.stopConnections();
              threads.shutdownNow();
              assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(failures).isEmpty();
          });
    }

    Socket connect() throws IOException {
      val socket = new Socket("127.0.0.1", localPort);
      socket.setSoTimeout(5000);
      socket.setTcpNoDelay(true);
      return socket;
    }

    void awaitIdleWait() {
      await()
          .pollInterval(Duration.ofMillis(1))
          .atMost(Duration.ofSeconds(2))
          .until(() -> {
            val states = clientStates();
            if (states.isEmpty()) return false;
            val state = (ConnectionService.SessionState) states.values().iterator().next();
            return state.socket != null && state.socket.getSoTimeout() >= 1000;
          });
    }

    Map<?, ?> clientStates() {
      return (Map<?, ?>) ReflectionTestUtils.getField(client, "sessions");
    }

    private void handle(HttpExchange exchange) throws IOException {
      try (exchange) {
        try {
          assertThat(exchange.getRequestHeaders().getFirst("X-SOHT2-Client"))
              .isEqualTo("soht2-client");
          assertThat(exchange.getRequestHeaders().getFirst("Authorization")).startsWith("Basic ");
          val path = exchange.getRequestURI().getPath();
          if (path.equals("/api/connection")) {
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            val session = new Session();
            sessions.put(session.id, session);
            if (advertiseDuplex)
              exchange
                  .getResponseHeaders()
                  .set(HEADER_TRANSPORTS, TRANSPORT_SIMPLE + ", " + TRANSPORT_DUPLEX);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            send(
                exchange,
                new Response(
                    200,
                    ("{\"id\":\""
                            + session.id
                            + "\",\"targetHost\":\"localhost\",\"targetPort\":80}")
                        .getBytes(StandardCharsets.UTF_8)));
            return;
          }
          val session = sessions.get(UUID.fromString(path.substring("/api/connection/".length())));
          assertThat(session).isNotNull();
          if ("DELETE".equals(exchange.getRequestMethod())) {
            session.deletes.incrementAndGet();
            send(exchange, Response.EMPTY);
            return;
          }
          assertThat(exchange.getRequestMethod()).isEqualTo("POST");
          assertThat(session.inFlight.incrementAndGet()).isEqualTo(1);
          final Response response;
          try {
            session.requests.incrementAndGet();
            session.firstRequestNanos.compareAndSet(0, System.nanoTime());
            val encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
            if ("gzip".equals(encoding)) session.compressedUploads.incrementAndGet();
            val body =
                compressorCache
                    .apply(encoding)
                    .decompress(exchange.getRequestBody().readAllBytes());
            assertThat(body.length)
                .isLessThanOrEqualTo((int) properties.getReadBufferSize().toBytes());
            response = handler.exchange(session, body);
          } finally {
            session.inFlight.decrementAndGet();
          }
          exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
          if (response.body.length > 0
              && "gzip".equals(exchange.getRequestHeaders().getFirst("Accept-Encoding"))) {
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            send(
                exchange,
                new Response(
                    response.status, compressorCache.apply("gzip").compress(response.body)));
          } else send(exchange, response);
        } catch (Exception | AssertionError e) {
          failures.add(e);
          send(exchange, new Response(500, new byte[0]));
        }
      }
    }

    private static void send(HttpExchange exchange, Response response) throws IOException {
      exchange.sendResponseHeaders(
          response.status, response.body.length == 0 ? -1 : response.body.length);
      if (response.body.length > 0) exchange.getResponseBody().write(response.body);
    }

    @Override
    public void close() throws InterruptedException {
      http.stop(0);
      httpThreads.shutdownNow();
      assertThat(httpThreads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }
}
