/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.client.service;

import static java.util.Optional.ofNullable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.vavr.control.Try;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import lombok.val;
import net.soht2.client.config.Soht2ClientProperties;
import net.soht2.client.config.Soht2ClientProperties.HostProperties;
import net.soht2.client.service.ConnectionService.SessionState;
import net.soht2.client.service.Soht2Client.Download;
import net.soht2.client.service.Soht2Client.OpenResult;
import net.soht2.client.test.StreamServerStub;
import net.soht2.client.test.UTHelper;
import net.soht2.client.test.WsStubServer;
import net.soht2.common.compress.CompressionType;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2Protocol.TransportType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.util.unit.DataSize;

/** Tests of the client stream transport against a stub of the server WebSocket endpoint. */
@Timeout(60)
class StreamSessionTest {

  private static final int MB = 1024 * 1024;

  private ExecutorService executor;
  private ExecutorService testTasks;
  private HttpClient httpClient;
  private Soht2ClientProperties properties;
  private HostProperties host;
  private Soht2Client soht2Client;
  private ConnectionService service;
  private StreamServerStub stub;

  @SuppressWarnings("DataFlowIssue")
  @BeforeEach
  void setUp() throws IOException {
    executor = Executors.newVirtualThreadPerTaskExecutor();
    testTasks = Executors.newCachedThreadPool();
    httpClient = HttpClient.newBuilder().executor(executor).build();
    stub = new StreamServerStub();

    host = new HostProperties();
    host.setLocalPort(freePort());
    host.setRemoteHost("target");
    host.setRemotePort(1);
    properties = new Soht2ClientProperties();
    properties.setUrl(URI.create("http://127.0.0.1:" + stub.port() + "/api/connection"));
    properties.setUsername("user");
    properties.setPassword("secret");
    properties.setConnections(Set.of(host));
    properties.setTransport(TransportType.STREAM);

    val real = new Soht2Client(null, httpClient, properties);
    soht2Client = mock(Soht2Client.class);
    doAnswer(inv -> Try.success(new OpenResult(newConnection(), true, true)))
        .when(soht2Client)
        .open(anyString(), anyInt());
    doReturn(Try.success((Void) null)).when(soht2Client).close(any(UUID.class));
    doAnswer(inv -> real.stream(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)))
        .when(soht2Client)
        .stream(any(UUID.class), any(), any());
  }

  @AfterEach
  void tearDown() throws IOException {
    if (service != null) service.stopConnections();
    stub.close();
    httpClient.shutdownNow();
    executor.shutdownNow();
    testTasks.shutdownNow();
  }

  private static int freePort() throws IOException {
    try (val socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    }
  }

  private Soht2Connection newConnection() {
    return Soht2Connection.builder()
        .id(UUID.randomUUID())
        .targetHost(host.getRemoteHost())
        .targetPort(host.getRemotePort())
        .build();
  }

  private void start() throws InterruptedException {
    service =
        new ConnectionService(
            properties,
            soht2Client,
            ConstantPollStrategy.builder().delay(Duration.ofMillis(10)).build(),
            executor);
    val bound = new CountDownLatch(1);
    service.startConnections(h -> bound.countDown());
    assertThat(bound.await(5, TimeUnit.SECONDS)).isTrue();
  }

  private Socket local() throws IOException {
    val socket = new Socket(InetAddress.getLoopbackAddress(), host.getLocalPort());
    socket.setSoTimeout(30_000);
    return socket;
  }

  @SuppressWarnings("unchecked")
  private Map<UUID, SessionState> sessions() {
    return (Map<UUID, SessionState>)
        org.springframework.test.util.ReflectionTestUtils.getField(service, "sessions");
  }

  private static byte[] readExactly(InputStream in, int size) throws IOException {
    val bytes = in.readNBytes(size);
    assertThat(bytes).hasSize(size);
    return bytes;
  }

  private void assertNoCleanupRequests() {
    verify(soht2Client, never()).close(any(UUID.class));
    verify(soht2Client, never()).upload(any(), anyLong(), any(), any());
    verify(soht2Client, never()).download(any(), anyLong(), any());
    verify(soht2Client, never()).exchange(any(), any(), any());
  }

  // 6.1 -------------------------------------------------------------------------------------------

  @Test
  void stream_transfersSeveralMegabytesEachWayConcurrently() throws Exception {
    start();
    val up = UTHelper.createBinData(5 * MB);
    val down = UTHelper.createBinData(5 * MB);
    try (val socket = local()) {
      val session = stub.nextSession();
      assertThat(session.headers())
          .containsEntry("x-soht2-client", "soht2-client")
          .containsKey("authorization")
          .doesNotContainKey("x-soht2-stream-encoding");

      val sending =
          CompletableFuture.runAsync(
              () -> Try.run(() -> session.send(down, 64 * 1024)).get(), testTasks);
      val writing =
          CompletableFuture.runAsync(
              () -> Try.run(() -> socket.getOutputStream().write(up)).get(), testTasks);
      assertThat(readExactly(socket.getInputStream(), down.length)).isEqualTo(down);
      sending.get(30, TimeUnit.SECONDS);
      writing.get(30, TimeUnit.SECONDS);
      await().atMost(Duration.ofSeconds(30)).until(() -> session.receivedSize() >= up.length);
      assertThat(session.received()).isEqualTo(up);
    }
    assertNoCleanupRequests();
  }

  @Test
  void stream_compressesLargeLocalReads() throws Exception {
    host.getCompression().setType(CompressionType.GZIP);
    host.getCompression().setMinRequestSize(DataSize.ofBytes(1024));
    start();
    val up = new byte[256 * 1024];
    try (val socket = local()) {
      val session = stub.nextSession();
      assertThat(session.headers()).containsEntry("x-soht2-stream-encoding", "gzip");
      socket.getOutputStream().write(up);
      await().atMost(Duration.ofSeconds(10)).until(() -> session.receivedSize() >= up.length);
      assertThat(session.received()).isEqualTo(up);
      assertThat(session.compressedMessages()).isPositive();
    }
  }

  // 6.2 -------------------------------------------------------------------------------------------

  @Test
  void stream_targetEofAfterData_closesLocalAfterQueuedData() throws Exception {
    start();
    val down = UTHelper.createBinData(300_000);
    try (val socket = local()) {
      val session = stub.nextSession();
      session.send(down, 32 * 1024);
      session.close(1000, "eos");
      assertThat(readExactly(socket.getInputStream(), down.length)).isEqualTo(down);
      assertThat(socket.getInputStream().read()).isEqualTo(-1);
      await().atMost(Duration.ofSeconds(5)).until(() -> sessions().isEmpty());
    }
    assertNoCleanupRequests();
  }

  @Test
  void stream_localEofAfterData_sendsDataThenNormalClose() throws Exception {
    start();
    val up = UTHelper.createBinData(300_000);
    try (val socket = local()) {
      val session = stub.nextSession();
      socket.getOutputStream().write(up);
      socket.shutdownOutput();
      assertThat(session.awaitClose(10)).isEqualTo(1000);
      assertThat(session.received()).isEqualTo(up);
      await().atMost(Duration.ofSeconds(5)).until(() -> sessions().isEmpty());
    }
    assertNoCleanupRequests();
  }

  @Test
  void stream_targetReset_failsSession() throws Exception {
    start();
    try (val socket = local()) {
      val session = stub.nextSession();
      session.close(1011, "");
      await().atMost(Duration.ofSeconds(5)).until(() -> sessions().isEmpty());
      assertThat(Try.of(() -> socket.getInputStream().read()).getOrElse(-1)).isEqualTo(-1);
    }
    assertNoCleanupRequests();
    verify(soht2Client, times(1)).open(anyString(), anyInt());
  }

  @Test
  void stream_droppedWebSocket_failsSession() throws Exception {
    start();
    try (val socket = local()) {
      val session = stub.nextSession();
      session.drop();
      await().atMost(Duration.ofSeconds(5)).until(() -> sessions().isEmpty());
      assertThat(Try.of(() -> socket.getInputStream().read()).getOrElse(-1)).isEqualTo(-1);
    }
    verify(soht2Client, times(1)).open(anyString(), anyInt());
  }

  // 6.3 -------------------------------------------------------------------------------------------

  @SuppressWarnings("java:S2925")
  @Test
  void stream_idleSessionStaysOpenWithPings() throws Exception {
    properties.getStream().setPingInterval(Duration.ofMillis(200));
    start();
    try (val ignored = local()) {
      val session = stub.nextSession();
      Thread.sleep(1500);
      assertThat(sessions()).hasSize(1);
      assertThat(session.isClosed()).isFalse();
      assertThat(session.pings()).isGreaterThanOrEqualTo(3);
    }
  }

  @Test
  void stream_unresponsiveServer_isClosed() throws Exception {
    properties.getStream().setPingInterval(Duration.ofMillis(200));
    start();
    try (val socket = local()) {
      val session = stub.nextSession();
      session.answerPings(false);
      val started = System.nanoTime();
      await().atMost(Duration.ofSeconds(5)).until(() -> sessions().isEmpty());
      assertThat(Duration.ofNanos(System.nanoTime() - started))
          .isGreaterThanOrEqualTo(Duration.ofMillis(300));
      assertThat(Try.of(() -> socket.getInputStream().read()).getOrElse(-1)).isEqualTo(-1);
    }
  }

  @Test
  void stream_keepaliveOnlyTraffic_hitsIdleTimeout() throws Exception {
    properties.getStream().setPingInterval(Duration.ofMillis(100));
    properties.setDisconnectOnIdleTimeout(Duration.ofMillis(800));
    start();
    try (val socket = local()) {
      val session = stub.nextSession();
      val started = System.nanoTime();
      assertThat(session.awaitClose(5)).isEqualTo(1000);
      assertThat(Duration.ofNanos(System.nanoTime() - started))
          .isGreaterThanOrEqualTo(Duration.ofMillis(600));
      assertThat(session.pings()).isPositive();
      await().atMost(Duration.ofSeconds(5)).until(() -> sessions().isEmpty());
      assertThat(Try.of(() -> socket.getInputStream().read()).getOrElse(-1)).isEqualTo(-1);
    }
  }

  // 6.4 -------------------------------------------------------------------------------------------

  @Test
  void stream_stalledLocalReader_keepsQueueWithinWindow_andOtherSessionsFlow() throws Exception {
    val window = MB;
    properties.getStream().setReceiveWindow(DataSize.ofBytes(window));
    start();
    val total = 50 * MB;
    val data = new byte[total];
    for (int i = 0; i < total; i++) data[i] = (byte) (i % 251);

    try (val stalled = local()) {
      val stalledSession = stub.nextSession();
      val sending =
          CompletableFuture.runAsync(
              () -> Try.run(() -> stalledSession.send(data, 256 * 1024)).get(), testTasks);

      val state =
          await()
              .atMost(Duration.ofSeconds(5))
              .until(
                  () -> sessions().values().stream().findFirst().orElse(null),
                  s -> s != null && s.stream.get() != null);
      val maxQueued = new AtomicLong();
      val maxUnacknowledged = new AtomicLong();
      val sampling =
          CompletableFuture.runAsync(
              () -> {
                val deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
                while (System.nanoTime() < deadline) {
                  maxQueued.accumulateAndGet(
                      ofNullable(state).map(s -> s.stream).orElseThrow().get().queuedBytes(),
                      Math::max);
                  maxUnacknowledged.accumulateAndGet(
                      Optional.of(state)
                          .map(s -> s.stream)
                          .orElseThrow()
                          .get()
                          .unacknowledgedBytes(),
                      Math::max);
                  Thread.onSpinWait();
                }
              },
              testTasks);

      // a second session keeps flowing while the first one is stalled
      val other = UTHelper.createBinData(2 * MB);
      try (val flowing = local()) {
        val otherSession = stub.nextSession();
        val otherSending =
            CompletableFuture.runAsync(
                () -> Try.run(() -> otherSession.send(other, 64 * 1024)).get(), testTasks);
        assertThat(readExactly(flowing.getInputStream(), other.length)).isEqualTo(other);
        otherSending.get(10, TimeUnit.SECONDS);
      }

      sampling.get(10, TimeUnit.SECONDS);
      assertThat(sending).isNotDone();
      assertThat(maxQueued.get()).isPositive().isLessThanOrEqualTo(window);
      assertThat(maxUnacknowledged.get()).isLessThanOrEqualTo(window);

      val in = stalled.getInputStream();
      val buffer = new byte[64 * 1024];
      var offset = 0;
      while (offset < total) {
        val n = in.read(buffer, 0, Math.min(buffer.length, total - offset));
        assertThat(n).isPositive();
        for (int i = 0; i < n; i++)
          if (buffer[i] != (byte) ((offset + i) % 251))
            throw new AssertionError("mismatch at " + (offset + i));
        offset += n;
      }
      sending.get(30, TimeUnit.SECONDS);
    }
  }

  // 6.5 -------------------------------------------------------------------------------------------

  private void mockDuplexUntilEos() {
    doReturn(Try.success(Download.EOS))
        .when(soht2Client)
        .download(any(UUID.class), anyLong(), any());
    doReturn(Try.success((Void) null))
        .when(soht2Client)
        .upload(any(UUID.class), anyLong(), any(), any());
  }

  @Test
  void fallback_duplexOnlyServer_usesDuplex() throws Exception {
    doAnswer(inv -> Try.success(new OpenResult(newConnection(), true, false)))
        .when(soht2Client)
        .open(anyString(), anyInt());
    mockDuplexUntilEos();
    start();
    try (val socket = local()) {
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> verify(soht2Client, atLeastOnce()).download(any(), anyLong(), any()));
      assertThat(Try.of(() -> socket.getInputStream().read()).getOrElse(-1)).isEqualTo(-1);
    }
    verify(soht2Client, never()).stream(any(), any(), any());
    assertThat(stub.handshakes()).isZero();
  }

  @Test
  void fallback_rejectedUpgrade_continuesSameConnectionWithDuplex() throws Exception {
    stub.close();
    stub =
        new StreamServerStub(
            new WsStubServer.Handler() {
              @Override
              public int status(Map<String, String> headers) {
                return 403;
              }

              @Override
              public void handle(WsStubServer.Conn conn) {
                // never completes the handshake
              }
            });
    properties.setUrl(URI.create("http://127.0.0.1:" + stub.port() + "/api/connection"));
    soht2Client = rebindStream();
    mockDuplexUntilEos();
    start();
    try (val socket = local()) {
      await()
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> verify(soht2Client, atLeastOnce()).download(any(), anyLong(), any()));
      assertThat(Try.of(() -> socket.getInputStream().read()).getOrElse(-1)).isEqualTo(-1);
    }
    verify(soht2Client, times(1)).open(anyString(), anyInt());
    verify(soht2Client, times(1)).stream(any(), any(), any());
    assertThat(stub.handshakes()).isEqualTo(1);
  }

  @Test
  void fallback_hangingUpgrade_timesOutAndUsesDuplex() throws Exception {
    val release = new CountDownLatch(1);
    stub.close();
    stub =
        new StreamServerStub(
            new WsStubServer.Handler() {
              @Override
              public int status(Map<String, String> headers) {
                Try.of(() -> release.await(20, TimeUnit.SECONDS));
                return 503;
              }

              @Override
              public void handle(WsStubServer.Conn conn) {
                // never completes the handshake
              }
            });
    properties.setUrl(URI.create("http://127.0.0.1:" + stub.port() + "/api/connection"));
    properties.getStream().setHandshakeTimeout(Duration.ofSeconds(2));
    soht2Client = rebindStream();
    mockDuplexUntilEos();
    start();
    try (val socket = local()) {
      val started = System.nanoTime();
      await()
          .atMost(Duration.ofSeconds(6))
          .untilAsserted(
              () -> verify(soht2Client, atLeastOnce()).download(any(), anyLong(), any()));
      assertThat(Duration.ofNanos(System.nanoTime() - started))
          .isGreaterThanOrEqualTo(Duration.ofMillis(1500));
      assertThat(Try.of(() -> socket.getInputStream().read()).getOrElse(-1)).isEqualTo(-1);
    } finally {
      release.countDown();
    }
    verify(soht2Client, times(1)).open(anyString(), anyInt());
  }

  @SuppressWarnings("DataFlowIssue")
  private Soht2Client rebindStream() {
    val real = new Soht2Client(null, httpClient, properties);
    doAnswer(inv -> real.stream(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2)))
        .when(soht2Client)
        .stream(any(UUID.class), any(), any());
    return soht2Client;
  }
}
