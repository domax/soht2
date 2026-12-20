/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.val;
import net.soht2.common.dto.Soht2Connection;
import net.soht2.common.dto.Soht2User;
import net.soht2.server.config.Soht2ServerConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

class TransferChangeSamplerTest {

  private static final long SECOND = Duration.ofSeconds(1).toNanos();
  private static final long T0 = 1_000_000_000_000L;

  private final Soht2Service soht2Service = mock(Soht2Service.class);
  private final ConnectionChangeNotifier notifier = mock(ConnectionChangeNotifier.class);
  private TransferChangeSampler sampler;

  @AfterEach
  void tearDown() {
    if (sampler != null) sampler.destroy();
  }

  private TransferChangeSampler sampler(Duration interval) {
    val config = new Soht2ServerConfig();
    config.setLiveTransferUpdateInterval(interval);
    sampler = new TransferChangeSampler(soht2Service, notifier, config);
    return sampler;
  }

  @SuppressWarnings("SameParameterValue")
  private static ServerConnection connection(String owner) {
    val connection = mock(ServerConnection.class);
    val state = new TransferNotificationState();
    state.initialize(0, 0, T0);
    when(connection.isOpened()).thenReturn(true);
    when(connection.transferNotification()).thenReturn(state);
    when(connection.soht2())
        .thenReturn(
            Soht2Connection.builder().user(Soht2User.builder().username(owner).build()).build());
    return connection;
  }

  @Test
  void sample_visibleChangeQueuesSignalForOwner() {
    val connection = connection("alice");
    when(soht2Service.activeConnections()).thenReturn(List.of(connection));
    when(connection.bytesRead()).thenReturn(2048L);

    sampler(Duration.ofSeconds(1)).sample(T0 + SECOND);

    verify(notifier).notifyConnectionsChanged("alice");
    verify(connection, never()).readLock();
    verify(connection, never()).writeLock();
  }

  @Test
  void sample_idleConnectionStaysQuiet() {
    val connection = connection("alice");
    when(soht2Service.activeConnections()).thenReturn(List.of(connection));
    val s = sampler(Duration.ofSeconds(1));

    for (int i = 1; i <= 5; i++) s.sample(T0 + i * SECOND);

    verify(notifier, never()).notifyConnectionsChanged(any());
  }

  @Test
  void sample_shortBurstReportedAfterCooldownWithoutMoreTraffic() {
    val connection = connection("alice");
    when(soht2Service.activeConnections()).thenReturn(List.of(connection));
    val s = sampler(Duration.ofSeconds(1));

    when(connection.bytesWritten()).thenReturn(4096L);
    s.sample(T0 + SECOND / 5);
    verify(notifier, never()).notifyConnectionsChanged(any());

    s.sample(T0 + SECOND);
    s.sample(T0 + 2 * SECOND);
    verify(notifier, times(1)).notifyConnectionsChanged("alice");
  }

  @Test
  void sample_skipsClosedConnections() {
    val connection = connection("alice");
    when(soht2Service.activeConnections()).thenReturn(List.of(connection));
    when(connection.bytesRead()).thenReturn(2048L);
    when(connection.isOpened()).thenReturn(false);

    sampler(Duration.ofSeconds(1)).sample(T0 + 5 * SECOND);

    verify(notifier, never()).notifyConnectionsChanged(any());
  }

  @Test
  void sample_transferSignalReachesOwnerAndAdminOnly() throws Exception {
    val connection = connection("alice");
    when(soht2Service.activeConnections()).thenReturn(List.of(connection));
    when(connection.bytesRead()).thenReturn(2048L);
    val realNotifier = new ConnectionChangeNotifier(new ObjectMapper());
    val owner = openSession();
    val admin = openSession();
    val unrelated = openSession();
    realNotifier.register(owner, new WsTicketService.Principal("alice", false));
    realNotifier.register(admin, new WsTicketService.Principal("root", true));
    realNotifier.register(unrelated, new WsTicketService.Principal("bob", false));
    val config = new Soht2ServerConfig();
    try {
      new TransferChangeSampler(soht2Service, realNotifier, config).sample(T0 + SECOND);

      val expected = new TextMessage("{\"type\":\"connections-changed\"}");
      verify(owner, timeout(2_000)).sendMessage(expected);
      verify(admin, timeout(2_000)).sendMessage(expected);
      verify(unrelated, after(200).never()).sendMessage(any());
    } finally {
      realNotifier.destroy();
    }
  }

  private static WebSocketSession openSession() {
    val session = mock(WebSocketSession.class);
    when(session.isOpen()).thenReturn(true);
    return session;
  }

  @Test
  void scheduledPasses_surviveFailuresAndStopOnDestroy() {
    val connection = connection("alice");
    when(connection.bytesRead()).thenReturn(2048L);
    when(soht2Service.activeConnections())
        .thenThrow(new IllegalStateException("boom"))
        .thenReturn(List.of(connection));
    // the opening baseline is far in the past, so the first successful pass is eligible
    connection.transferNotification().initialize(0, 0, System.nanoTime() - 10 * SECOND);

    sampler(Duration.ofMillis(10)).afterPropertiesSet();
    verify(notifier, timeout(2_000)).notifyConnectionsChanged("alice");

    sampler.destroy();
    reset(soht2Service);
    verify(soht2Service, after(200).never()).activeConnections();
  }

  @SuppressWarnings("java:S2925")
  @Test
  void scheduledPasses_doNotOverlap() {
    val running = new AtomicInteger();
    val maxRunning = new AtomicInteger();
    val passes = new AtomicInteger();
    when(soht2Service.activeConnections())
        .thenAnswer(inv -> {
          maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
          Thread.sleep(20);
          running.decrementAndGet();
          passes.incrementAndGet();
          return List.of();
        });

    sampler(Duration.ofMillis(1)).afterPropertiesSet();

    await().atMost(Duration.ofSeconds(2)).until(() -> passes.get() >= 5);
    assertThat(maxRunning.get()).isEqualTo(1);
  }
}
