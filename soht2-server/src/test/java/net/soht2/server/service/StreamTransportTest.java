/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static net.soht2.common.dto.Soht2Protocol.HEADER_STREAM_ENCODING;
import static net.soht2.common.dto.Soht2Protocol.MSG_DATA;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import lombok.SneakyThrows;
import lombok.val;
import net.soht2.common.compress.Compressor;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2Protocol.TransportType;
import net.soht2.common.dto.Soht2User;
import net.soht2.common.dto.StreamMessage;
import net.soht2.server.config.Soht2ServerConfig;
import org.apache.tomcat.websocket.server.WsServerContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.unit.DataSize;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** End-to-end coverage of the stream transport endpoint over a real WebSocket. */
@SuppressWarnings("java:S2925")
// sampling is driven explicitly by the tests; the long interval keeps background passes quiet
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "soht2.server.live-transfer-update-interval=PT1H")
@ActiveProfiles("test")
class StreamTransportTest {

  static final HttpClient HTTP = HttpClient.newHttpClient();
  static final String ADMIN = basic("admin:test");
  static final Duration WAIT = Duration.ofSeconds(5);

  @LocalServerPort int port;
  @Autowired Soht2Service soht2Service;
  @Autowired Soht2ServerConfig soht2ServerConfig;
  @Autowired WebApplicationContext webApplicationContext;
  @Autowired ConnectionChangeNotifier connectionChangeNotifier;
  @Autowired TransferChangeSampler transferChangeSampler;

  ServerSocket listener;
  final List<AutoCloseable> resources = new ArrayList<>();
  DataSize maxRequestSize;
  Duration abandonedTimeout;
  Duration downloadHoldTimeout;

  @BeforeEach
  void beforeEach() throws IOException {
    listener = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
    maxRequestSize = soht2ServerConfig.getMaxRequestSize();
    abandonedTimeout = soht2ServerConfig.getAbandonedConnections().getTimeout();
    downloadHoldTimeout = soht2ServerConfig.getDownloadHoldTimeout();
  }

  @AfterEach
  void afterEach() throws Exception {
    soht2ServerConfig.setMaxRequestSize(maxRequestSize);
    soht2ServerConfig.getAbandonedConnections().setTimeout(abandonedTimeout);
    soht2ServerConfig.setDownloadHoldTimeout(downloadHoldTimeout);
    for (val resource : resources.reversed()) resource.close();
    listener.close();
  }

  @SuppressWarnings("SameParameterValue")
  static String basic(String credentials) {
    return "Basic "
        + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
  }

  /** Opens a connection owned by {@code owner} to the test listener; returns it with the target. */
  @SneakyThrows
  Opened open(String owner) {
    val sc =
        soht2Service.open(
            Soht2Connection.builder()
                .user(Soht2User.builder().username(owner).build())
                .clientHost("127.0.0.1")
                .targetHost("localhost")
                .targetPort(listener.getLocalPort())
                .build(),
            new UsernamePasswordAuthenticationToken(owner, null));
    resources.add(sc);
    val target = listener.accept();
    target.setSoTimeout((int) WAIT.toMillis());
    resources.add(target);
    return new Opened(sc, target);
  }

  record Opened(ServerConnection sc, Socket target) {
    UUID id() {
      return sc.soht2().id();
    }
  }

  URI streamUri(UUID id) {
    return URI.create("ws://localhost:" + port + "/api/connection/" + id + "/stream");
  }

  @SneakyThrows
  Client connect(UUID id, String encoding) {
    val client = new Client();
    val builder =
        HTTP.newWebSocketBuilder()
            .header("Authorization", ADMIN)
            .header("X-SOHT2-Client", "soht2-client");
    if (encoding != null) builder.header(HEADER_STREAM_ENCODING, encoding);
    client.ws = builder.buildAsync(streamUri(id), client).get(5, TimeUnit.SECONDS);
    resources.add(() -> client.ws.abort());
    return client;
  }

  Client connect(UUID id) {
    return connect(id, null);
  }

  int upgradeStatus(UUID id, String authorization, boolean clientHeader) {
    val builder = HTTP.newWebSocketBuilder();
    if (authorization != null) builder.header("Authorization", authorization);
    if (clientHeader) builder.header("X-SOHT2-Client", "soht2-client");
    try {
      builder.buildAsync(streamUri(id), new Client()).get(5, TimeUnit.SECONDS).abort();
      return 101;
    } catch (ExecutionException e) {
      assertThat(e.getCause()).isInstanceOf(WebSocketHandshakeException.class);
      return ((WebSocketHandshakeException) e.getCause()).getResponse().statusCode();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** A minimal stream client that collects received data and the close status. */
  static class Client implements WebSocket.Listener {
    WebSocket ws;
    final ByteArrayOutputStream data = new ByteArrayOutputStream();
    final CompletableFuture<String> closed = new CompletableFuture<>();
    private final ByteArrayOutputStream partial = new ByteArrayOutputStream();

    @Override
    public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer buffer, boolean last) {
      val bytes = new byte[buffer.remaining()];
      buffer.get(bytes);
      partial.writeBytes(bytes);
      if (last) {
        val message = StreamMessage.decode(ByteBuffer.wrap(partial.toByteArray()));
        partial.reset();
        assertThat(message.type()).isEqualTo(MSG_DATA);
        synchronized (data) {
          data.writeBytes(message.payloadBytes());
        }
      }
      webSocket.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
      closed.complete(statusCode + " " + reason);
      return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
      closed.completeExceptionally(error);
    }

    byte[] received() {
      synchronized (data) {
        return data.toByteArray();
      }
    }

    @SneakyThrows
    void send(ByteBuffer message) {
      ws.sendBinary(message, true).get(5, TimeUnit.SECONDS);
    }

    void sendData(byte[] bytes) {
      send(StreamMessage.encodeData(false, bytes, 0, bytes.length));
    }

    void grant(long credits) {
      send(StreamMessage.encodeWindow(credits));
    }

    @SneakyThrows
    String closeStatus() {
      return closed.get(10, TimeUnit.SECONDS);
    }
  }

  @SneakyThrows
  static byte[] readExactly(Socket target, int length) {
    return target.getInputStream().readNBytes(length);
  }

  /** Reads from the target until it reports end-of-stream; returns everything that was read. */
  @SneakyThrows
  static byte[] readToEof(Socket target) {
    return target.getInputStream().readAllBytes();
  }

  boolean isActive(UUID id) {
    return soht2Service.get(id, new UsernamePasswordAuthenticationToken("admin", null)).isPresent();
  }

  // --- 4.1 handshake ---

  @SuppressWarnings("resource")
  @Test
  void upgrade_withoutCredentials_UNAUTHORIZED() {
    val opened = open("admin");
    assertThat(upgradeStatus(opened.id(), null, true)).isEqualTo(401);
    assertThat(opened.sc().binding()).isEqualTo(ServerConnection.Binding.NONE);
  }

  @Test
  void upgrade_withoutClientHeader_FORBIDDEN() {
    val opened = open("admin");
    assertThat(upgradeStatus(opened.id(), ADMIN, false)).isEqualTo(403);
  }

  @SuppressWarnings("resource")
  @Test
  void upgrade_anotherUsersConnection_FORBIDDEN() throws IOException {
    val opened = open("someone-else");
    assertThat(upgradeStatus(opened.id(), ADMIN, true)).isEqualTo(403);
    assertThat(opened.sc().binding()).isEqualTo(ServerConnection.Binding.NONE);
    assertThat(opened.target().getInputStream().available()).isZero();
  }

  @Test
  void upgrade_unknownConnection_GONE() {
    assertThat(upgradeStatus(UUID.randomUUID(), ADMIN, true)).isEqualTo(410);
  }

  @Test
  void upgrade_afterDownload_CONFLICT() {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofMillis(100));
    val opened = open("admin");
    assertThat(soht2Service.download(opened.id(), 1).isSuccess()).isTrue();
    assertThat(upgradeStatus(opened.id(), ADMIN, true)).isEqualTo(409);
  }

  @SuppressWarnings("resource")
  @Test
  void upgrade_second_CONFLICT_andDuplexRequestsConflict() {
    val opened = open("admin");
    val client = connect(opened.id());
    assertThat(upgradeStatus(opened.id(), ADMIN, true)).isEqualTo(409);
    assertThat(soht2Service.upload(opened.id(), 1, new byte[] {1}, null).isFailure()).isTrue();

    // the first stream keeps working
    val bytes = "still here".getBytes(StandardCharsets.US_ASCII);
    client.sendData(bytes);
    assertThat(readExactly(opened.target(), bytes.length)).isEqualTo(bytes);
    assertThat(opened.sc().isOpened()).isTrue();
  }

  @SuppressWarnings("resource")
  @Test
  void upgrade_notSwitchingProtocols_releasesBinding() throws Exception {
    val opened = open("admin");
    val response =
        HTTP.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://localhost:" + port + "/api/connection/" + opened.id() + "/stream"))
                .header("Authorization", ADMIN)
                .header("X-SOHT2-Client", "soht2-client")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.discarding());
    assertThat(response.statusCode()).isNotEqualTo(101);
    assertThat(opened.sc().binding()).isEqualTo(ServerConnection.Binding.NONE);
    assertThat(soht2Service.upload(opened.id(), 1, new byte[] {1}, null).isSuccess()).isTrue();
    assertThat(opened.sc().transport()).isEqualTo(TransportType.DUPLEX);
  }

  @SuppressWarnings("resource")
  @Test
  void transport_idleStreamIsRecordedAndSignaled() throws Exception {
    val opened = open("admin");
    assertThat(opened.sc().transport()).isNull();
    val subscriber = mock(WebSocketSession.class);
    when(subscriber.isOpen()).thenReturn(true);
    connectionChangeNotifier.register(subscriber, new WsTicketService.Principal("admin", true));
    try {
      connect(opened.id());
      await().atMost(WAIT).until(() -> opened.sc().transport() == TransportType.STREAM);
      verify(subscriber, timeout(WAIT.toMillis()).atLeastOnce())
          .sendMessage(any(TextMessage.class));
      assertThat(opened.sc().transportName()).isEqualTo("stream");
      assertThat(opened.sc().bytesRead() + opened.sc().bytesWritten()).isZero();
    } finally {
      connectionChangeNotifier.unregister(subscriber);
    }
  }

  // --- 4.2 inbound ---

  @SuppressWarnings("resource")
  @Test
  void inbound_dataIsWrittenInOrder() {
    val opened = open("admin");
    val client = connect(opened.id());
    val expected = new ByteArrayOutputStream();
    for (int i = 0; i < 50; i++) {
      val chunk = ("chunk-" + i + ";").getBytes(StandardCharsets.US_ASCII);
      expected.writeBytes(chunk);
      client.sendData(chunk);
    }
    val bytes = expected.toByteArray();
    assertThat(readExactly(opened.target(), bytes.length)).isEqualTo(bytes);
    await().atMost(WAIT).until(() -> opened.sc().bytesWritten() == bytes.length);
  }

  @Test
  void inbound_compressedMessageIsDecompressed() {
    val opened = open("admin");
    val client = connect(opened.id(), "gzip");
    val original = "compress me ".repeat(500).getBytes(StandardCharsets.US_ASCII);
    val compressed = Compressor.compressorCache.apply("gzip").compress(original);
    client.send(StreamMessage.encodeData(true, compressed, 0, compressed.length));
    assertThat(readExactly(opened.target(), original.length)).isEqualTo(original);
  }

  @Test
  void inbound_compressedWithoutEncoding_PROTOCOL_ERROR() {
    val opened = open("admin");
    val client = connect(opened.id());
    client.send(StreamMessage.encodeData(true, new byte[] {1, 2}, 0, 2));
    assertThat(client.closeStatus()).startsWith("1002");
    assertThat(readToEof(opened.target())).isEmpty();
  }

  @Test
  void inbound_oversizedMessage_TOO_BIG_noBytesWritten() {
    soht2ServerConfig.setMaxRequestSize(DataSize.ofKilobytes(64));
    val opened = open("admin");
    val client = connect(opened.id());
    client.ws.sendBinary(
        StreamMessage.encodeData(false, new byte[128 * 1024], 0, 128 * 1024), true);
    assertThat(client.closeStatus()).startsWith("1009");
    assertThat(readToEof(opened.target())).isEmpty();
    await().atMost(WAIT).until(() -> !isActive(opened.id()));
  }

  @Test
  void inbound_compressionBomb_TOO_BIG_noBytesWritten() throws IOException {
    val opened = open("admin");
    val client = connect(opened.id(), "gzip");
    val bomb = new ByteArrayOutputStream();
    try (val gzip = new GZIPOutputStream(bomb)) {
      val zeros = new byte[1024 * 1024];
      for (int i = 0; i < 100; i++) gzip.write(zeros);
    }
    val bytes = bomb.toByteArray();
    assertThat(bytes.length).isLessThan((int) maxRequestSize.toBytes());
    client.ws.sendBinary(StreamMessage.encodeData(true, bytes, 0, bytes.length), true);
    assertThat(client.closeStatus()).startsWith("1009");
    assertThat(readToEof(opened.target())).isEmpty();
  }

  // --- 4.3 outbound pump ---

  @SuppressWarnings("resource")
  @Test
  void pump_sendsNothingWithoutCredit() throws Exception {
    val opened = open("admin");
    val client = connect(opened.id());
    val bytes = "0123456789".getBytes(StandardCharsets.US_ASCII);
    opened.target().getOutputStream().write(bytes);
    Thread.sleep(500);
    assertThat(client.received()).isEmpty();

    client.grant(4);
    await().atMost(WAIT).until(() -> client.received().length == 4);
    Thread.sleep(300);
    assertThat(client.received()).hasSize(4);

    client.grant(100);
    await().atMost(WAIT).until(() -> client.received().length == bytes.length);
    assertThat(client.received()).isEqualTo(bytes);
  }

  @SuppressWarnings("resource")
  @Test
  void pump_targetEofDeliversFinalBytesThenEos() throws Exception {
    val opened = open("admin");
    val client = connect(opened.id());
    client.grant(1024 * 1024);
    val bytes = "final bytes".getBytes(StandardCharsets.US_ASCII);
    opened.target().getOutputStream().write(bytes);
    opened.target().close();
    assertThat(client.closeStatus()).isEqualTo("1000 eos");
    assertThat(client.received()).isEqualTo(bytes);
    await().atMost(WAIT).until(() -> !isActive(opened.id()));
  }

  @SuppressWarnings({"resource", "BusyWait"})
  @Test
  void pump_largeTransferWithinWindow() throws Exception {
    val opened = open("admin");
    val client = connect(opened.id());
    val window = 64 * 1024;
    client.grant(window);
    val bytes = new byte[1024 * 1024];
    new java.util.Random(7).nextBytes(bytes);
    val writer =
        CompletableFuture.runAsync(() -> {
          try {
            opened.target().getOutputStream().write(bytes);
          } catch (IOException e) {
            throw new IllegalStateException(e);
          }
        });
    var granted = (long) window;
    while (client.received().length < bytes.length) {
      val received = client.received().length;
      assertThat((long) received).isLessThanOrEqualTo(granted);
      if (granted - received < window / 2) {
        client.grant(window / 2);
        granted += window / 2;
      }
      Thread.sleep(5);
    }
    writer.get(5, TimeUnit.SECONDS);
    assertThat(client.received()).isEqualTo(bytes);
  }

  @SuppressWarnings("resource")
  @Test
  void transferSignalWithBlockedSubscriber() throws Exception {
    val release = new CountDownLatch(1);
    val blocked = mock(WebSocketSession.class);
    when(blocked.isOpen()).thenReturn(true);
    doAnswer(
            inv -> {
              release.await();
              return null;
            })
        .when(blocked)
        .sendMessage(any(TextMessage.class));
    connectionChangeNotifier.register(blocked, new WsTicketService.Principal("admin", true));
    try {
      val start = System.nanoTime();
      val opened = open("admin");
      val client = connect(opened.id(), "gzip");
      val original = "compress me ".repeat(500).getBytes(StandardCharsets.US_ASCII);
      val compressed = Compressor.compressorCache.apply("gzip").compress(original);
      client.send(StreamMessage.encodeData(true, compressed, 0, compressed.length));
      assertThat(readExactly(opened.target(), original.length)).isEqualTo(original);
      await().atMost(WAIT).until(() -> opened.sc().bytesWritten() == original.length);

      client.grant(1024 * 1024);
      val bytes = "reply".repeat(300).getBytes(StandardCharsets.US_ASCII);
      opened.target().getOutputStream().write(bytes);
      await().atMost(WAIT).until(() -> client.received().length == bytes.length);
      assertThat(opened.sc().bytesRead()).isEqualTo(bytes.length);

      val later = System.nanoTime() + Duration.ofHours(2).toNanos();
      assertThat(transferChangeSampler.sample(opened.sc(), later)).isTrue();

      client.ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
      await().atMost(WAIT).until(() -> !isActive(opened.id()));
      assertThat(transferChangeSampler.sample(opened.sc(), later + Duration.ofHours(2).toNanos()))
          .isFalse();
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(WAIT);
    } finally {
      connectionChangeNotifier.unregister(blocked);
      release.countDown();
    }
  }

  @Test
  void clientClose_closesTargetAndRemovesConnection() throws Exception {
    val opened = open("admin");
    val client = connect(opened.id());
    val bytes = "last words".getBytes(StandardCharsets.US_ASCII);
    client.sendData(bytes);
    client.ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
    assertThat(readToEof(opened.target())).isEqualTo(bytes);
    await().atMost(WAIT).until(() -> !isActive(opened.id()));
  }

  @Test
  void serverClose_closesWebSocketGoingAway() {
    val opened = open("admin");
    val client = connect(opened.id());
    soht2Service.close(opened.id());
    assertThat(client.closeStatus()).startsWith("1001");
  }

  // --- 4.4 liveness ---

  void fastIdleChecks() {
    val container =
        (WsServerContainer)
            Objects.requireNonNull(webApplicationContext.getServletContext())
                .getAttribute("jakarta.websocket.server.ServerContainer");
    container.setProcessPeriod(1);
  }

  @SuppressWarnings("BusyWait")
  @Test
  void liveness_pingsKeepSessionOpenPastAbandonedTimeout() throws Exception {
    fastIdleChecks();
    soht2ServerConfig.getAbandonedConnections().setTimeout(Duration.ofSeconds(2));
    val opened = open("admin");
    val client = connect(opened.id());
    val until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (System.nanoTime() < until) {
      client.ws.sendPing(ByteBuffer.allocate(0)).get(5, TimeUnit.SECONDS);
      soht2Service.closeAbandonedConnections();
      Thread.sleep(500);
    }
    assertThat(client.closed).isNotDone();
    assertThat(isActive(opened.id())).isTrue();
  }

  @Test
  void liveness_silentClientIsClosedGoingAway() {
    fastIdleChecks();
    soht2ServerConfig.getAbandonedConnections().setTimeout(Duration.ofSeconds(2));
    val opened = open("admin");
    val client = connect(opened.id());
    assertThat(client.closeStatus()).startsWith("1001");
    await().atMost(WAIT).until(() -> !isActive(opened.id()));
    assertThat(readToEof(opened.target())).isEmpty();
  }

  @SuppressWarnings("resource")
  @Test
  void handshake_unknownEncoding_BAD_REQUEST() {
    val opened = open("admin");
    assertThatThrownBy(() -> connect(opened.id(), "brotli"))
        .hasCauseInstanceOf(WebSocketHandshakeException.class)
        .rootCause()
        .hasMessageContaining("400");
    assertThat(opened.sc().binding()).isEqualTo(ServerConnection.Binding.NONE);
  }
}
