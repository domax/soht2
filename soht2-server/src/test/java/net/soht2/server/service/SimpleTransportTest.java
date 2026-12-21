/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import lombok.val;
import net.soht2.common.compress.Compressor;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2User;
import net.soht2.server.config.Soht2ServerConfig;
import net.soht2.server.entity.UserEntity;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.util.unit.DataSize;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

class SimpleTransportTest {

  @Test
  void concurrentTargetSocketsPreserveStreamsAndCloseAfterFinalBytes() throws Exception {
    val uploads = new byte[16][];
    val downloads = new byte[16][];
    for (int i = 0; i < 16; i++) {
      uploads[i] = payload(i, 2 * 1024 * 1024);
      uploads[i][0] = (byte) i;
      downloads[i] = payload(100 + i, 2 * 1024 * 1024);
    }
    val config = new Soht2ServerConfig();
    config.setReadBufferSize(DataSize.ofKilobytes(8));
    config.setSocketReadTimeout(Duration.ofMillis(10));
    val users = mock(Soht2UserService.class);
    when(users.getCachedUserEntity(anyString()))
        .thenReturn(Optional.of(UserEntity.builder().name("test").role("ADMIN").build()));
    val history = mock(Soht2HistoryWriter.class);
    val service = new Soht2Service(config, users, history, mock(ConnectionChangeNotifier.class));
    val authentication = new TestingAuthenticationToken("test", "test", "ADMIN");
    val opened = new ConcurrentLinkedQueue<ServerConnection>();
    val otherCompleted = new CountDownLatch(1);
    val workers = Executors.newVirtualThreadPerTaskExecutor();
    try (val targets = new Targets(uploads, downloads)) {
      val transfers = new ArrayList<CompletableFuture<Void>>();
      try {
        for (int i = 0; i < 16; i++) {
          val index = i;
          transfers.add(
              CompletableFuture.runAsync(
                  () -> {
                    try (val sc =
                        service.open(
                            Soht2Connection.builder()
                                .user(Soht2User.builder().username("test").build())
                                .clientHost("localhost")
                                .targetHost("127.0.0.1")
                                .targetPort(targets.listener.getLocalPort())
                                .build(),
                            authentication)) {
                      opened.add(sc);
                      val chunks = new ArrayList<byte[]>();
                      int offset = 0;
                      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                      while (true) {
                        assertThat(System.nanoTime()).isLessThan(deadline);
                        val length =
                            Math.min(uploads[index].length - offset, 127 + (offset % 16001));
                        val request = Arrays.copyOfRange(uploads[index], offset, offset + length);
                        offset += length;
                        val result = service.exchange(sc.soht2().id(), request, null);
                        if (result.isFailure()) {
                          assertThat(result.getCause())
                              .isInstanceOfSatisfying(
                                  ResponseStatusException.class,
                                  e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.GONE));
                          break;
                        }
                        val chunk = result.get();
                        assertThat(chunk.length).isLessThanOrEqualTo(8192);
                        if (chunk.length > 0) {
                          if (!chunks.isEmpty()) assertThat(chunk).isNotSameAs(chunks.getLast());
                          chunks.add(chunk);
                        }
                      }
                      val received = new ByteArrayOutputStream();
                      chunks.forEach(received::writeBytes);
                      assertThat(offset).isEqualTo(uploads[index].length);
                      assertThat(received.toByteArray()).isEqualTo(downloads[index]);
                      assertThat(sc.bytesRead()).isEqualTo(downloads[index].length);
                      assertThat(sc.bytesWritten()).isEqualTo(uploads[index].length);
                      assertThat(sc.isOpened()).isFalse();
                      assertThat(service.get(sc.soht2().id(), authentication)).isEmpty();
                      if (index != 0) otherCompleted.countDown();
                    }
                  },
                  workers));
        }
        assertThat(targets.blocked.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(otherCompleted.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(targets.release.getCount()).isEqualTo(1);
        targets.release.countDown();
        CompletableFuture.allOf(transfers.toArray(CompletableFuture[]::new))
            .get(20, TimeUnit.SECONDS);
        targets.awaitCompletion();
        assertThat(opened).hasSize(16);
        verify(history, times(16)).enqueue(any(Soht2Connection.class));
      } finally {
        targets.release.countDown();
        opened.forEach(ServerConnection::close);
        workers.shutdownNow();
        assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      }
    }
  }

  @Test
  void transferSignalWithBlockedSubscriber() throws Exception {
    val config = new Soht2ServerConfig();
    config.setReadBufferSize(DataSize.ofKilobytes(8));
    config.setSocketReadTimeout(Duration.ofMillis(10));
    // sampling is driven explicitly; no scheduled passes are started
    config.setLiveTransferUpdateInterval(Duration.ofHours(1));
    val users = mock(Soht2UserService.class);
    when(users.getCachedUserEntity(anyString()))
        .thenReturn(Optional.of(UserEntity.builder().name("test").role("ADMIN").build()));
    val notifier = spy(new ConnectionChangeNotifier(new ObjectMapper()));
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
    notifier.register(blocked, new WsTicketService.Principal("admin", true));
    val service = new Soht2Service(config, users, mock(Soht2HistoryWriter.class), notifier);
    val sampler = new TransferChangeSampler(service, notifier, config);
    val upload = payload(1, 20_000);
    val download = payload(2, 12_000);
    try (val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      val start = System.nanoTime();
      try (val sc =
              service.open(
                  Soht2Connection.builder()
                      .user(Soht2User.builder().username("test").build())
                      .clientHost("localhost")
                      .targetHost("127.0.0.1")
                      .targetPort(listener.getLocalPort())
                      .build(),
                  new TestingAuthenticationToken("test", "test", "ADMIN"));
          val target = listener.accept()) {
        val id = sc.soht2().id();
        val compressed = Compressor.compressorCache.apply("gzip").compress(upload);
        assertThat(service.exchange(id, compressed, "gzip").isSuccess()).isTrue();
        assertThat(target.getInputStream().readNBytes(upload.length)).isEqualTo(upload);
        target.getOutputStream().write(download);
        target.getOutputStream().flush();
        val received = new ByteArrayOutputStream();
        while (received.size() < download.length)
          received.writeBytes(service.exchange(id, null, null).get());
        assertThat(received.toByteArray()).isEqualTo(download);
        assertThat(sc.bytesWritten()).isEqualTo(upload.length);
        assertThat(sc.bytesRead()).isEqualTo(download.length);

        val later = System.nanoTime() + Duration.ofHours(2).toNanos();
        assertThat(sampler.sample(sc, later)).isTrue();
        verify(notifier, times(3)).notifyConnectionsChanged("test");
        sc.close();
        verify(notifier, times(4)).notifyConnectionsChanged("test");
        assertThat(sampler.sample(sc, later + Duration.ofHours(2).toNanos())).isFalse();
      }
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    } finally {
      release.countDown();
      notifier.destroy();
    }
  }

  @SuppressWarnings("SameParameterValue")
  private static byte[] payload(int seed, int size) {
    val bytes = new byte[size];
    new Random(seed).nextBytes(bytes);
    return bytes;
  }

  private static final class Targets implements AutoCloseable {
    final ServerSocket listener = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
    final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    final ConcurrentLinkedQueue<Socket> sockets = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<Future<?>> tasks = new ConcurrentLinkedQueue<>();
    final CountDownLatch blocked = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final Future<?> accepting;

    @SuppressWarnings("java:S1130")
    Targets(byte[][] uploads, byte[][] downloads) throws IOException {
      accepting =
          threads.submit(() -> {
            for (int i = 0; i < uploads.length; i++) {
              val socket = listener.accept();
              sockets.add(socket);
              tasks.add(
                  threads.submit(() -> {
                    try (socket) {
                      socket.setSoTimeout(20000);
                      socket.setTcpNoDelay(true);
                      val index = socket.getInputStream().read();
                      assertThat(index).isBetween(0, 15);
                      if (index == 0) {
                        blocked.countDown();
                        assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
                      }
                      val writer =
                          threads.submit(() -> {
                            int offset = 0;
                            while (offset < downloads[index].length) {
                              val size =
                                  Math.min(downloads[index].length - offset, 101 + (offset % 7919));
                              socket.getOutputStream().write(downloads[index], offset, size);
                              offset += size;
                            }
                            return null;
                          });
                      assertThat(socket.getInputStream().readNBytes(uploads[index].length - 1))
                          .isEqualTo(Arrays.copyOfRange(uploads[index], 1, uploads[index].length));
                      writer.get(15, TimeUnit.SECONDS);
                      socket.shutdownOutput();
                      return null;
                    }
                  }));
            }
            return null;
          });
    }

    void awaitCompletion() throws Exception {
      accepting.get(3, TimeUnit.SECONDS);
      for (val task : tasks) task.get(3, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws Exception {
      release.countDown();
      listener.close();
      for (val socket : sockets) socket.close();
      threads.shutdownNow();
      assertThat(threads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }
}
