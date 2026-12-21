/* SOHT2 © Licensed under MIT 2025. */
package net.soht2.server.service;

import static io.vavr.API.unchecked;
import static java.util.concurrent.CompletableFuture.supplyAsync;
import static net.soht2.server.test.UTHelper.createBinData;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.vavr.control.Try;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import lombok.val;
import net.soht2.common.compress.Compressor;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2Protocol.TransportType;
import net.soht2.common.dto.Soht2User;
import net.soht2.server.config.Soht2ServerConfig;
import net.soht2.server.entity.UserEntity;
import net.soht2.server.repository.HistoryEntityRepository;
import net.soht2.server.test.EchoClient;
import net.soht2.server.test.EchoServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.unit.DataSize;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

@SuppressWarnings("java:S2925")
// sampling is driven explicitly by the tests; the long interval keeps background passes quiet
@SpringBootTest(properties = "soht2.server.live-transfer-update-interval=PT1H")
@ActiveProfiles("test")
@WithMockUser(username = "system", password = "test", authorities = UserEntity.ROLE_ADMIN)
class Soht2ServiceTest {

  static final int PORT_NUMBER = 12345;

  @Autowired Soht2Service soht2Service;
  @Autowired Soht2ServerConfig soht2ServerConfig;
  @Autowired HistoryEntityRepository historyEntityRepository;

  @MockitoBean Soht2UserService soht2UserService;

  @MockitoSpyBean ConnectionChangeNotifier connectionChangeNotifier;
  @Autowired TransferChangeSampler transferChangeSampler;

  int socketTimeout;
  int bufferSize;
  Authentication authentication;
  Duration downloadHoldTimeout;
  Duration abandonedTimeout;

  @BeforeEach
  void beforeEach() {
    socketTimeout = (int) soht2ServerConfig.getSocketReadTimeout().toMillis();
    bufferSize = (int) soht2ServerConfig.getReadBufferSize().toBytes();
    authentication = SecurityContextHolder.getContext().getAuthentication();
    downloadHoldTimeout = soht2ServerConfig.getDownloadHoldTimeout();
    abandonedTimeout = soht2ServerConfig.getAbandonedConnections().getTimeout();

    doReturn(Optional.of(UserEntity.builder().name("system").role(UserEntity.ROLE_ADMIN).build()))
        .when(soht2UserService)
        .getCachedUserEntity(anyString());
  }

  @AfterEach
  void afterEach() {
    soht2ServerConfig.setDownloadHoldTimeout(downloadHoldTimeout);
    soht2ServerConfig.getAbandonedConnections().setTimeout(abandonedTimeout);
  }

  @Test
  void testEcho() {
    val inputList = List.of(createBinData(bufferSize), createBinData(bufferSize));
    val resultSize = inputList.stream().mapToInt(v -> v.length).sum();

    val expected = new ByteArrayOutputStream(resultSize);
    inputList.forEach(v -> Try.run(() -> expected.write(v)).get());

    val actual = new ByteArrayOutputStream(resultSize);
    try (val server =
            EchoServer.builder()
                .portNumber(PORT_NUMBER)
                .socketTimeout(socketTimeout)
                .bufferSize(bufferSize)
                .build();
        val client = new EchoClient(server)) {
      inputList.stream()
          // give it at least 0.5 seconds to make sure the server is processed a whole buffer
          .peek(v -> Try.run(() -> Thread.sleep(500)).get())
          .peek(v -> assertThat(server.isRunning()).isTrue())
          .map(
              unchecked(bytes ->
                  // wrap to thread to prove a client.shout() has access to the socket
                  supplyAsync(() -> client.shout(bytes)).get()))
          .forEach(data -> Try.run(() -> actual.write(data)).get());
      assertThat(actual.toByteArray()).isEqualTo(expected.toByteArray());
    }
  }

  @Test
  void testExchange() {
    try (val server =
            EchoServer.builder()
                .portNumber(PORT_NUMBER)
                .socketTimeout(socketTimeout)
                .bufferSize(bufferSize)
                .build();
        val client =
            soht2Service.open(
                Soht2Connection.builder()
                    .user(Soht2User.builder().username("system").build())
                    .clientHost("localhost")
                    .targetHost("localhost")
                    .targetPort(PORT_NUMBER)
                    .build(),
                authentication)) {
      assertThat(client.isOpened()).isTrue();
      val connectionId = client.soht2().id();
      assertThat(soht2Service.list(authentication))
          .hasSize(1)
          .first()
          .extracting(Soht2Connection::id)
          .isEqualTo(connectionId);

      val inputList =
          List.of(createBinData(bufferSize), createBinData(bufferSize * 2 / 3), new byte[0]);
      val resultSize = inputList.stream().mapToInt(v -> v.length).sum();

      val expected = new ByteArrayOutputStream(resultSize);
      inputList.forEach(v -> Try.run(() -> expected.write(v)).get());

      val actual = new ByteArrayOutputStream(resultSize);
      inputList.stream()
          .peek(v -> Try.run(() -> Thread.sleep(100)).get())
          .peek(v -> assertThat(server.isRunning()).isTrue())
          .map(data -> soht2Service.exchange(connectionId, data, null).get())
          .forEach(data -> Try.run(() -> actual.write(data)).get());

      assertThat(actual.toByteArray()).isEqualTo(expected.toByteArray());
    }

    assertThat(soht2Service.list(authentication)).isEmpty();
  }

  @Test
  void testExchange_returnsIndependentArrays() {
    try (val ignored =
            EchoServer.builder()
                .portNumber(PORT_NUMBER)
                .socketTimeout(socketTimeout)
                .bufferSize(bufferSize)
                .build();
        val client =
            soht2Service.open(
                Soht2Connection.builder()
                    .user(Soht2User.builder().username("system").build())
                    .clientHost("localhost")
                    .targetHost("localhost")
                    .targetPort(PORT_NUMBER)
                    .build(),
                authentication)) {
      val connectionId = client.soht2().id();
      val first = createBinData(bufferSize);
      val second = createBinData(bufferSize);

      val firstChunks = exchangeFully(connectionId, first);
      val secondChunks = exchangeFully(connectionId, second);

      // the first response must not be overwritten by the next read on the same connection
      assertThat(concat(firstChunks)).isEqualTo(first);
      assertThat(concat(secondChunks)).isEqualTo(second);
      assertThat(firstChunks).allMatch(c -> c.length <= bufferSize);
      firstChunks.forEach(a -> secondChunks.forEach(b -> assertThat(a).isNotSameAs(b)));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void testExchange_finalBytesBeforeEof(boolean withData) throws Exception {
    val body = withData ? createBinData(bufferSize * 3 + 123) : new byte[0];
    val expected = new ByteArrayOutputStream();
    if (withData) {
      expected.writeBytes(
          "HTTP/1.0 200 OK\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      expected.writeBytes(body);
    }
    try (val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        val sc = openConnection("localhost", listener.getLocalPort());
        val target = listener.accept()) {
      val sent =
          CompletableFuture.runAsync(() ->
              Try.run(
                      () -> {
                        target.getOutputStream().write(expected.toByteArray());
                        target.shutdownOutput();
                      })
                  .get());
      val received = new ByteArrayOutputStream();
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      Try<byte[]> result;
      do {
        result = soht2Service.exchange(sc.soht2().id(), null, null);
        if (result.isSuccess()) {
          assertThat(result.get()).hasSizeLessThanOrEqualTo(bufferSize);
          received.writeBytes(result.get());
        }
      } while (result.isSuccess() && System.nanoTime() < deadline);
      assertGone(result);
      sent.get(2, TimeUnit.SECONDS);
      assertThat(received.toByteArray()).isEqualTo(expected.toByteArray());
      assertThat(sc.isOpened()).isFalse();
      assertThat(soht2Service.get(sc.soht2().id(), authentication)).isEmpty();
    }
  }

  @Test
  void testExchange_timeoutKeepsSessionUsable() throws Exception {
    try (val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        val sc = openConnection("localhost", listener.getLocalPort());
        val target = listener.accept()) {
      assertThat(soht2Service.exchange(sc.soht2().id(), null, null).get()).isEmpty();
      assertThat(sc.isOpened()).isTrue();
      val bytes = "after timeout".getBytes(StandardCharsets.US_ASCII);
      target.getOutputStream().write(bytes);
      assertThat(soht2Service.exchange(sc.soht2().id(), null, null).get()).isEqualTo(bytes);
    }
  }

  private static void assertGone(Try<?> result) {
    assertThat(result.isFailure()).isTrue();
    assertThat(result.getCause())
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.GONE));
  }

  @ParameterizedTest
  @ValueSource(strings = {"write", "flush", "write-timeout"})
  void testExchange_targetWriteFailureIsTerminal(String failure) throws Exception {
    try (val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        val sc = openConnection("localhost", listener.getLocalPort());
        val ignored = listener.accept()) {
      val output = mock(OutputStream.class);
      if ("flush".equals(failure)) doThrow(new SocketException("Broken pipe")).when(output).flush();
      else
        doThrow(
                "write-timeout".equals(failure)
                    ? new SocketTimeoutException("Write timed out")
                    : new SocketException("Broken pipe"))
            .when(output)
            .write(any(byte[].class));
      ReflectionTestUtils.setField(sc, "outputStream", output);
      assertGone(soht2Service.exchange(sc.soht2().id(), new byte[] {1, 2, 3}, null));
      assertThat(sc.isOpened()).isFalse();
      assertThat(soht2Service.get(sc.soht2().id(), authentication)).isEmpty();
      assertThat(sc.bytesWritten()).isZero();
      verify(output, times(1)).write(any(byte[].class));
    }
  }

  @Test
  void testExchange_closedWhileWaitingForLockIsGone() throws Exception {
    try (val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        val sc = openConnection("localhost", listener.getLocalPort());
        val ignored = listener.accept()) {
      sc.lockBoth();
      val pending =
          CompletableFuture.supplyAsync(
              () -> soht2Service.exchange(sc.soht2().id(), new byte[] {1}, null));
      try {
        await().atMost(Duration.ofSeconds(2)).until(sc.writeLock()::hasQueuedThreads);
        sc.close();
      } finally {
        sc.unlockBoth();
      }
      assertGone(pending.get(2, TimeUnit.SECONDS));
      assertThat(sc.bytesWritten()).isZero();
      assertThat(sc.readLock().isLocked()).isFalse();
      assertThat(sc.writeLock().isLocked()).isFalse();
    }
  }

  @Test
  void testDuplex_roundTrip() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      val data = createBinData(bufferSize * 2 + 100);
      assertThat(soht2Service.upload(id, 1, data, null).isSuccess()).isTrue();
      assertThat(downloadFully(id, 1, data.length)).isEqualTo(data);
      assertThat(sc.bytesWritten()).isEqualTo(data.length);
      assertThat(sc.bytesRead()).isEqualTo(data.length);
    }
  }

  @Test
  void testBinding_streamBoundConnectionRejectsHttpRequests() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      assertThat(sc.bindStream()).isTrue();

      assertConflict(soht2Service.upload(id, 1, new byte[] {1}, null));
      assertConflict(soht2Service.download(id, 1));
      assertConflict(soht2Service.exchange(id, new byte[] {1}, null));
      assertThat(sc.isOpened()).isTrue();
      assertThat(sc.bytesWritten()).isZero();
      assertThat(sc.binding()).isEqualTo(ServerConnection.Binding.STREAM);
    }
  }

  @Test
  void testBinding_simpleAndDuplexMixAndBlockStream() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      val data = new byte[] {1, 2, 3};
      assertThat(soht2Service.exchange(id, data, null).isSuccess()).isTrue();
      assertThat(soht2Service.upload(id, 1, data, null).isSuccess()).isTrue();
      assertThat(soht2Service.download(id, 1).isSuccess()).isTrue();
      assertThat(sc.binding()).isEqualTo(ServerConnection.Binding.HTTP);
      assertThat(sc.bindStream()).isFalse();
    }
  }

  @Test
  void testTransport_recordedOnlyOnce() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      assertThat(sc.transport()).isNull();
      assertThat(sc.transportName()).isNull();
      assertThat(sc.recordTransport(TransportType.DUPLEX)).isTrue();
      assertThat(sc.recordTransport(TransportType.SIMPLE)).isFalse();
      assertThat(sc.transport()).isEqualTo(TransportType.DUPLEX);
      assertThat(sc.transportName()).isEqualTo("duplex");
    }
  }

  @Test
  void testTransport_newConnectionHasNone() {
    try (val ignored = echoServer();
        val ignored1 = openConnection()) {
      assertThat(soht2Service.list(authentication))
          .singleElement()
          .extracting(Soht2Connection::transport)
          .isNull();
    }
  }

  @Test
  void testTransport_exchangeRecordsSimpleAndKeepsIt() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      val data = new byte[] {1, 2, 3};
      assertThat(soht2Service.exchange(id, data, null).isSuccess()).isTrue();
      assertThat(soht2Service.upload(id, 1, data, null).isSuccess()).isTrue();
      assertThat(sc.transport()).isEqualTo(TransportType.SIMPLE);
      assertThat(soht2Service.list(authentication))
          .singleElement()
          .extracting(Soht2Connection::transport)
          .isEqualTo("simple");
    }
  }

  @Test
  void testTransport_uploadOrDownloadRecordsDuplex() {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofMillis(100));
    try (val ignored = echoServer();
        val uploaded = openConnection();
        val downloaded = openConnection()) {
      assertThat(soht2Service.upload(uploaded.soht2().id(), 1, new byte[] {1}, null).isSuccess())
          .isTrue();
      assertThat(soht2Service.download(downloaded.soht2().id(), 1).isSuccess()).isTrue();
      assertThat(soht2Service.list(authentication))
          .extracting(Soht2Connection::transport)
          .containsExactly("duplex", "duplex");
    }
  }

  @Test
  void testTransport_rejectedRequestDoesNotRecord() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      assertThat(sc.bindStream()).isTrue();
      assertConflict(soht2Service.exchange(sc.soht2().id(), new byte[] {1}, null));
      assertThat(sc.transport()).isNull();
    }
  }

  @Test
  void testTransport_firstRecordingNotifiesOwnerOnce() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      clearInvocations(connectionChangeNotifier);
      assertThat(soht2Service.exchange(id, null, null).isSuccess()).isTrue();
      assertThat(soht2Service.exchange(id, null, null).isSuccess()).isTrue();
      verify(connectionChangeNotifier, times(1)).notifyConnectionsChanged("system");
    }
  }

  private static void assertConflict(Try<?> result) {
    assertThat(result.isFailure()).isTrue();
    assertThat(result.getCause())
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
  }

  @Test
  void testDownload_emptyAfterHoldTimeout() {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofMillis(500));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val start = System.nanoTime();
      val result = soht2Service.download(sc.soht2().id(), 1).get();
      val elapsed = Duration.ofNanos(System.nanoTime() - start);
      assertThat(result.isEmpty()).isTrue();
      assertThat(elapsed).isBetween(Duration.ofMillis(450), Duration.ofSeconds(3));
      assertThat(sc.isOpened()).isTrue();
    }
  }

  @Test
  void testUpload_whileDownloadIsHeld() throws Exception {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofSeconds(10));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      val held = CompletableFuture.supplyAsync(() -> soht2Service.download(id, 1).get());
      Thread.sleep(300);
      assertThat(held).isNotDone();

      val data = "ping".getBytes(StandardCharsets.UTF_8);
      val start = System.nanoTime();
      assertThat(soht2Service.upload(id, 1, data, null).isSuccess()).isTrue();
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));

      // the held download is answered as soon as the echoed data arrives, not after the hold time
      assertThat(held.get(2, TimeUnit.SECONDS).data()).isEqualTo(data);
    }
  }

  @Test
  void testUpload_repeatedSeqIsNotWrittenTwice() {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofMillis(500));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      val data = "hello".getBytes(StandardCharsets.UTF_8);
      assertThat(soht2Service.upload(id, 1, data, null).isSuccess()).isTrue();
      assertThat(soht2Service.upload(id, 1, data, null).isSuccess()).isTrue();
      assertThat(sc.bytesWritten()).isEqualTo(data.length);

      assertThat(soht2Service.download(id, 1).get().data()).isEqualTo(data);
      assertThat(soht2Service.download(id, 2).get().isEmpty()).isTrue();
    }
  }

  @Test
  void testDownload_repeatedSeqReplaysSameBytes() {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofMillis(500));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      val data = "hello".getBytes(StandardCharsets.UTF_8);
      soht2Service.upload(id, 1, data, null).get();

      val first = soht2Service.download(id, 1).get();
      val retry = soht2Service.download(id, 1).get();
      assertThat(first.data()).isEqualTo(data);
      assertThat(retry.data()).isEqualTo(data);
      assertThat(sc.bytesRead()).isEqualTo(data.length);
      assertThat(soht2Service.download(id, 2).get().isEmpty()).isTrue();
    }
  }

  @Test
  void testDownload_repeatedEmptySeqStaysEmpty() throws Exception {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofMillis(300));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      assertThat(soht2Service.download(id, 1).get().isEmpty()).isTrue();

      val data = "late".getBytes(StandardCharsets.UTF_8);
      soht2Service.upload(id, 1, data, null).get();
      Thread.sleep(200);

      // a retry of the empty download replays the empty result and never reads the target
      assertThat(soht2Service.download(id, 1).get().isEmpty()).isTrue();
      assertThat(sc.bytesRead()).isZero();
      // the new data is returned only under the next sequence number
      assertThat(soht2Service.download(id, 2).get().data()).isEqualTo(data);
    }
  }

  @Test
  void testUpload_compressionBombIsRejectedAndRetryable() {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofMillis(500));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      val gzip = Compressor.compressorCache.apply("gzip");
      val maxBytes = (int) soht2ServerConfig.getMaxRequestSize().toBytes();
      val bomb = gzip.compress(new byte[maxBytes + 1]);

      val rejected = soht2Service.upload(id, 1, bomb, "gzip");
      assertThat(rejected.isFailure()).isTrue();
      assertThat(rejected.getCause())
          .isInstanceOfSatisfying(
              ResponseStatusException.class,
              e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE));
      assertThat(sc.isOpened()).isTrue();
      assertThat(sc.bytesWritten()).isZero();
      assertThat(sc.lastUploadSeq().get()).isZero();

      // a retry with the same sequence number and a valid body is written and acknowledged
      val data = "retry".getBytes(StandardCharsets.UTF_8);
      assertThat(soht2Service.upload(id, 1, gzip.compress(data), "gzip").isSuccess()).isTrue();
      assertThat(sc.bytesWritten()).isEqualTo(data.length);
      assertThat(soht2Service.download(id, 1).get().data()).isEqualTo(data);
    }
  }

  @Test
  void testExchange_compressionBombIsRejected() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val gzip = Compressor.compressorCache.apply("gzip");
      val maxBytes = (int) soht2ServerConfig.getMaxRequestSize().toBytes();
      val bomb = gzip.compress(new byte[maxBytes + 1]);

      val rejected = soht2Service.exchange(sc.soht2().id(), bomb, "gzip");
      assertThat(rejected.isFailure()).isTrue();
      assertThat(rejected.getCause())
          .isInstanceOfSatisfying(
              ResponseStatusException.class,
              e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE));
      assertThat(sc.isOpened()).isTrue();
      assertThat(sc.bytesWritten()).isZero();
    }
  }

  @Test
  void testUpload_outOfOrderSeqConflictsAndCloses() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val result = soht2Service.upload(sc.soht2().id(), 3, new byte[] {1}, null);
      assertThat(result.isFailure()).isTrue();
      assertThat(result.getCause())
          .isInstanceOfSatisfying(
              ResponseStatusException.class,
              e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
      assertThat(sc.isOpened()).isFalse();
      assertThat(sc.bytesWritten()).isZero();
    }
    assertThat(soht2Service.list(authentication)).isEmpty();
  }

  @Test
  void testDownload_outOfOrderSeqConflictsAndCloses() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val result = soht2Service.download(sc.soht2().id(), 2);
      assertThat(result.getCause())
          .isInstanceOfSatisfying(
              ResponseStatusException.class,
              e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
      assertThat(sc.isOpened()).isFalse();
    }
  }

  @Test
  void testDownload_targetCloseYieldsEosAfterFinalData() throws Exception {
    val finalData = "bye".getBytes(StandardCharsets.UTF_8);
    try (val serverSocket = new ServerSocket(PORT_NUMBER)) {
      val target =
          CompletableFuture.runAsync(() ->
              Try.run(
                      () -> {
                        try (val socket = serverSocket.accept()) {
                          socket.getOutputStream().write(finalData);
                          socket.getOutputStream().flush();
                        }
                      })
                  .get());
      try (val sc = openConnection()) {
        val id = sc.soht2().id();
        target.get(2, TimeUnit.SECONDS);

        assertThat(downloadFully(id, 1, finalData.length)).isEqualTo(finalData);
        val eos = soht2Service.download(id, sc.lastDownloadSeq().get() + 1).get();
        assertThat(eos.eos()).isTrue();
        assertThat(sc.isOpened()).isFalse();

        val retry = soht2Service.download(id, sc.lastDownloadSeq().get());
        assertThat(retry.getCause())
            .isInstanceOfSatisfying(
                ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.GONE));
      }
    }
    assertThat(soht2Service.list(authentication)).isEmpty();
  }

  @Test
  void testDownload_closedWhileHeldIsGone() throws Exception {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofSeconds(10));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      val held = CompletableFuture.supplyAsync(() -> soht2Service.download(id, 1));
      Thread.sleep(300);
      soht2Service.close(id);

      val result = held.get(2, TimeUnit.SECONDS);
      assertThat(result.getCause())
          .isInstanceOfSatisfying(
              ResponseStatusException.class,
              e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.GONE));
    }
  }

  @Test
  void testExchange_afterHeldDownloadUsesShortReadTimeout() {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofMillis(800));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      assertThat(soht2Service.download(id, 1).get().isEmpty()).isTrue();

      // the hold left a long socket timeout; a simple exchange must restore socket-read-timeout
      val start = System.nanoTime();
      assertThat(soht2Service.exchange(id, null, null).get()).isEmpty();
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(600));
    }
  }

  @Test
  void testCloseAbandoned_keepsConnectionWithHeldDownload() throws Exception {
    soht2ServerConfig.setDownloadHoldTimeout(Duration.ofSeconds(3));
    soht2ServerConfig.getAbandonedConnections().setTimeout(Duration.ofMillis(200));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      val held = CompletableFuture.supplyAsync(() -> soht2Service.download(id, 1));
      Thread.sleep(600);
      assertThat(sc.downloadInFlight().get()).isTrue();
      assertThat(sc.activityAge()).isGreaterThanOrEqualTo(Duration.ofMillis(200));

      soht2Service.closeAbandonedConnections();
      assertThat(sc.isOpened()).isTrue();

      val data = "still here".getBytes(StandardCharsets.UTF_8);
      assertThat(soht2Service.upload(id, 1, data, null).isSuccess()).isTrue();
      assertThat(held.get(2, TimeUnit.SECONDS).get().data()).isEqualTo(data);
      assertThat(sc.downloadInFlight().get()).isFalse();
    }
  }

  @Test
  void testCloseAbandoned_closesIdleConnection() throws Exception {
    soht2ServerConfig.getAbandonedConnections().setTimeout(Duration.ofMillis(200));
    try (val ignored = echoServer();
        val sc = openConnection()) {
      Thread.sleep(400);
      soht2Service.closeAbandonedConnections();
      assertThat(sc.isOpened()).isFalse();
    }
  }

  @SuppressWarnings("BusyWait")
  @Test
  void testClose_historyIsPersistedAsynchronously() throws Exception {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val id = sc.soht2().id();
      historyEntityRepository.deleteAll();

      // close only enqueues the record; the writer thread persists it shortly after
      sc.close();
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
      while (System.nanoTime() < deadline
          && historyEntityRepository.findAll().stream()
              .noneMatch(v -> id.equals(v.getConnectionId()))) {
        Thread.sleep(20);
      }
      assertThat(historyEntityRepository.findAll())
          .anySatisfy(v -> assertThat(v.getConnectionId()).isEqualTo(id));
    }
  }

  @Test
  void testExchange_expectedReset_logsDebugNotError() throws Exception {
    val appender = attachAppender();
    try (val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        val sc = openConnection("localhost", listener.getLocalPort())) {
      try (val target = listener.accept()) {
        // reset the connection so the next read fails with an expected SocketException
        target.setSoLinger(true, 0);
      }
      Thread.sleep(200);
      assertGone(soht2Service.exchange(sc.soht2().id(), null, null));
      assertThat(sc.isOpened()).isFalse();
    } finally {
      detachAppender(appender);
    }
    assertThat(appender.list).noneSatisfy(e -> assertThat(e.getLevel()).isEqualTo(Level.ERROR));
    assertThat(appender.list)
        .anySatisfy(e -> {
          assertThat(e.getLevel()).isEqualTo(Level.DEBUG);
          assertThat(e.getFormattedMessage()).startsWith("exchange:");
        });
  }

  @Test
  void testUpload_expectedGone_logsDebugNotWarn() {
    val appender = attachAppender();
    try {
      // a missing (e.g. disconnected) connection fails with 410 Gone, which is expected
      assertThat(soht2Service.upload(UUID.randomUUID(), 1, null, null).isFailure()).isTrue();
    } finally {
      detachAppender(appender);
    }
    assertThat(appender.list).noneSatisfy(e -> assertThat(e.getLevel()).isEqualTo(Level.WARN));
    assertThat(appender.list)
        .anySatisfy(e -> {
          assertThat(e.getLevel()).isEqualTo(Level.DEBUG);
          assertThat(e.getFormattedMessage()).startsWith("upload:");
        });
  }

  private ListAppender<ILoggingEvent> attachAppender() {
    val appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger().addAppender(appender);
    return appender;
  }

  private void detachAppender(ListAppender<ILoggingEvent> appender) {
    logger().detachAppender(appender);
    appender.stop();
  }

  private Logger logger() {
    return (Logger) LoggerFactory.getLogger(Soht2Service.class);
  }

  @Test
  void testDownload_coalescesBurstIntoOnePayload() throws Exception {
    val readBufferSize = soht2ServerConfig.getReadBufferSize();
    soht2ServerConfig.setReadBufferSize(DataSize.ofKilobytes(64));
    val chunks = List.of(createBinData(10240), createBinData(10240), createBinData(10240));
    val expected = new ByteArrayOutputStream();
    for (val c : chunks) expected.write(c);
    try (val serverSocket = new ServerSocket(PORT_NUMBER);
        val sc = openConnection()) {
      try (val target = serverSocket.accept()) {
        for (val c : chunks) {
          target.getOutputStream().write(c);
          target.getOutputStream().flush();
        }
        Thread.sleep(200);
        val result = soht2Service.download(sc.soht2().id(), 1).get();
        assertThat(result.data()).isEqualTo(expected.toByteArray());
      }
    } finally {
      soht2ServerConfig.setReadBufferSize(readBufferSize);
    }
  }

  @Test
  void testDownload_payloadNeverExceedsReadBufferSize() throws Exception {
    val data = createBinData(bufferSize * 3 + 123);
    try (val serverSocket = new ServerSocket(PORT_NUMBER);
        val sc = openConnection()) {
      try (val target = serverSocket.accept()) {
        target.getOutputStream().write(data);
        target.getOutputStream().flush();
        Thread.sleep(200);
        val id = sc.soht2().id();
        val received = new ByteArrayOutputStream();
        for (long seq = 1; received.size() < data.length; seq++) {
          val payload = soht2Service.download(id, seq).get().data();
          assertThat(payload.length).isLessThanOrEqualTo(bufferSize);
          received.write(payload);
        }
        assertThat(received.toByteArray()).isEqualTo(data);
      }
    }
  }

  @Test
  void testOpen_setsTcpNoDelay() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      assertThat(sc.isTcpNoDelay()).isTrue();
    }
  }

  @Test
  void testOpen_notifiesConnectionsChangedForOwner() {
    try (val ignored = echoServer();
        val ignored1 = openConnection()) {
      verify(connectionChangeNotifier).notifyConnectionsChanged("system");
    }
  }

  @Test
  void testClose_notifiesConnectionsChangedForOwner() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      sc.close();
      // open and close each notify once: the connection lifecycle is wired end to end
      verify(connectionChangeNotifier, times(2)).notifyConnectionsChanged("system");
    }
  }

  @Test
  void testClose_unreportedTransferDoesNotDelayClose() {
    try (val ignored = echoServer();
        val sc = openConnection()) {
      val data = createBinData(bufferSize + 100);
      assertThat(soht2Service.upload(sc.soht2().id(), 1, data, null).isSuccess()).isTrue();
      assertThat(downloadFully(sc.soht2().id(), 1, data.length)).isEqualTo(data);
      // the visible change is still cooling down when the connection closes
      assertThat(transferChangeSampler.sample(sc, System.nanoTime())).isFalse();

      sc.close();
      verify(connectionChangeNotifier, times(3)).notifyConnectionsChanged("system");

      clearInvocations(connectionChangeNotifier);
      val later = System.nanoTime() + Duration.ofHours(2).toNanos();
      transferChangeSampler.sample(later);
      assertThat(transferChangeSampler.sample(sc, later)).isFalse();
      verify(connectionChangeNotifier, never()).notifyConnectionsChanged(any());
    }
  }

  @Test
  void testDuplex_transferSignalWithBlockedSubscriber() throws Exception {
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
    try (val ignored = echoServer()) {
      val start = System.nanoTime();
      try (val sc = openConnection()) {
        val id = sc.soht2().id();
        val data = createBinData(bufferSize * 2 + 100);
        val compressed = Compressor.compressorCache.apply("gzip").compress(data);
        assertThat(soht2Service.upload(id, 1, compressed, "gzip").isSuccess()).isTrue();
        assertThat(downloadFully(id, 1, data.length)).isEqualTo(data);
        assertThat(sc.bytesWritten()).isEqualTo(data.length);

        val later = System.nanoTime() + Duration.ofHours(2).toNanos();
        assertThat(transferChangeSampler.sample(sc, later)).isTrue();
        verify(connectionChangeNotifier, times(3)).notifyConnectionsChanged("system");
      }
      verify(connectionChangeNotifier, times(4)).notifyConnectionsChanged("system");
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    } finally {
      connectionChangeNotifier.unregister(blocked);
      release.countDown();
    }
  }

  @Test
  void testOpen_unreachableTargetFailsWithinConnectTimeout() {
    val connectTimeout = soht2ServerConfig.getTargetConnectTimeout();
    soht2ServerConfig.setTargetConnectTimeout(Duration.ofSeconds(1));
    try {
      val start = System.nanoTime();
      // a non-routable address: connection attempts are silently dropped (or rejected at once)
      val result = Try.of(() -> openConnection("10.255.255.1", PORT_NUMBER));
      val elapsed = Duration.ofNanos(System.nanoTime() - start);
      assertThat(result.isFailure()).isTrue();
      assertThat(result.getCause())
          .isInstanceOfSatisfying(
              ResponseStatusException.class,
              e -> {
                assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
                assertThat(e.getReason()).contains("10.255.255.1");
              });
      assertThat(elapsed).isLessThan(Duration.ofSeconds(3));
      assertThat(soht2Service.list(authentication)).isEmpty();
    } finally {
      soht2ServerConfig.setTargetConnectTimeout(connectTimeout);
    }
  }

  @Test
  void testOpen_refusedTargetFailsWithBadGateway() {
    // nothing listens on port 1: the connect attempt is refused at once
    val result = Try.of(() -> openConnection("localhost", 1));
    assertThat(result.isFailure()).isTrue();
    assertThat(result.getCause())
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> {
              assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
              assertThat(e.getReason()).contains("localhost:1");
            });
    assertThat(soht2Service.list(authentication)).isEmpty();
  }

  EchoServer echoServer() {
    return EchoServer.builder()
        .portNumber(PORT_NUMBER)
        .socketTimeout(socketTimeout)
        .bufferSize(bufferSize)
        .build();
  }

  ServerConnection openConnection() {
    return openConnection("localhost", PORT_NUMBER);
  }

  @SuppressWarnings("SameParameterValue")
  ServerConnection openConnection(String targetHost, int targetPort) {
    return soht2Service.open(
        Soht2Connection.builder()
            .user(Soht2User.builder().username("system").build())
            .clientHost("localhost")
            .targetHost(targetHost)
            .targetPort(targetPort)
            .build(),
        authentication);
  }

  /** Downloads with consecutive sequence numbers starting at {@code seq} until enough bytes. */
  @SuppressWarnings("SameParameterValue")
  byte[] downloadFully(UUID id, long seq, int expectedLength) {
    val out = new ByteArrayOutputStream(expectedLength);
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    var next = seq;
    while (out.size() < expectedLength && System.nanoTime() < deadline) {
      val result = soht2Service.download(id, next++).get();
      assertThat(result.eos()).isFalse();
      out.writeBytes(result.data());
    }
    return out.toByteArray();
  }

  List<byte[]> exchangeFully(UUID id, byte[] data) {
    val chunks = new ArrayList<byte[]>();
    var received = 0;
    var payload = data;
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (received < data.length && System.nanoTime() < deadline) {
      val chunk = soht2Service.exchange(id, payload, null).get();
      payload = null;
      if (chunk.length > 0) {
        chunks.add(chunk);
        received += chunk.length;
      }
    }
    return chunks;
  }

  static byte[] concat(List<byte[]> chunks) {
    val out = new ByteArrayOutputStream();
    chunks.forEach(out::writeBytes);
    return out.toByteArray();
  }
}
