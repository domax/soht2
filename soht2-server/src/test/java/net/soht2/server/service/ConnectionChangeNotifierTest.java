/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lombok.val;
import net.soht2.server.dto.WsSignal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

class ConnectionChangeNotifierTest {

  private static final long WAIT_MS = 2_000;

  private final ObjectMapper objectMapper = mock(ObjectMapper.class);
  private final WebSocketSession session = mock(WebSocketSession.class);
  private ConnectionChangeNotifier connectionChangeNotifier;

  @BeforeEach
  void setUp() {
    when(objectMapper.writeValueAsString(any(WsSignal.class)))
        .thenReturn("{\"type\":\"connections-changed\"}");
    when(session.isOpen()).thenReturn(true);
    connectionChangeNotifier = new ConnectionChangeNotifier(objectMapper);
  }

  @AfterEach
  void tearDown() {
    connectionChangeNotifier.destroy();
  }

  private static WebSocketSession openSession() {
    val s = mock(WebSocketSession.class);
    when(s.isOpen()).thenReturn(true);
    return s;
  }

  @Test
  void notifyConnectionsChanged_adminReceivesAllSignals() throws Exception {
    val admin = new WsTicketService.Principal("admin", true);
    connectionChangeNotifier.register(session, admin);

    connectionChangeNotifier.notifyConnectionsChanged("alice");

    verify(session, timeout(WAIT_MS).times(1)).sendMessage(any(TextMessage.class));
  }

  @Test
  void notifyConnectionsChanged_userReceivesOnlyOwnConnectionSignals() throws Exception {
    val alice = new WsTicketService.Principal("alice", false);
    connectionChangeNotifier.register(session, alice);

    connectionChangeNotifier.notifyConnectionsChanged("alice");
    verify(session, timeout(WAIT_MS).times(1)).sendMessage(any(TextMessage.class));

    connectionChangeNotifier.notifyConnectionsChanged("bob");
    verify(session, after(200).times(1)).sendMessage(any(TextMessage.class));
  }

  @Test
  void notifyConnectionsChanged_sendFailureDropsSession() throws Exception {
    val admin = new WsTicketService.Principal("admin", true);
    connectionChangeNotifier.register(session, admin);
    doThrow(new IOException()).when(session).sendMessage(any(TextMessage.class));

    // delivery is best-effort: a send failure drops the subscriber, not the caller
    connectionChangeNotifier.notifyConnectionsChanged("alice");
    verify(session, timeout(WAIT_MS).times(1)).sendMessage(any(TextMessage.class));

    connectionChangeNotifier.notifyConnectionsChanged("alice");
    verify(session, after(200).times(1)).sendMessage(any(TextMessage.class));
  }

  @Test
  void notifyConnectionsChanged_neverSendsOnCallerThread() throws Exception {
    val sender = new AtomicReference<Thread>();
    val sent = new CountDownLatch(1);
    doAnswer(
            inv -> {
              sender.set(Thread.currentThread());
              sent.countDown();
              return null;
            })
        .when(session)
        .sendMessage(any(TextMessage.class));
    connectionChangeNotifier.register(session, new WsTicketService.Principal("admin", true));

    connectionChangeNotifier.notifyConnectionsChanged("alice");

    assertThat(sent.await(WAIT_MS, TimeUnit.MILLISECONDS)).isTrue();
    assertThat(sender.get()).isNotSameAs(Thread.currentThread());
  }

  @Test
  void notifyConnectionsChanged_blockingSessionDoesNotStallCallers() throws Exception {
    val release = new CountDownLatch(1);
    val blocked = new CountDownLatch(1);
    doAnswer(
            inv -> {
              blocked.countDown();
              release.await();
              return null;
            })
        .when(session)
        .sendMessage(any(TextMessage.class));
    val other = openSession();
    connectionChangeNotifier.register(session, new WsTicketService.Principal("admin", true));
    connectionChangeNotifier.register(other, new WsTicketService.Principal("alice", false));

    try {
      connectionChangeNotifier.notifyConnectionsChanged("alice");
      assertThat(blocked.await(WAIT_MS, TimeUnit.MILLISECONDS)).isTrue();

      // callers return immediately while the dispatcher is stuck in a send
      val start = System.nanoTime();
      for (int i = 0; i < 1_000; i++) connectionChangeNotifier.notifyConnectionsChanged("alice");
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
    } finally {
      release.countDown();
    }
    // the other subscriber stays eligible and receives its coalesced signal once unblocked
    verify(other, timeout(WAIT_MS).atLeastOnce()).sendMessage(any(TextMessage.class));
  }

  @Test
  void notifyConnectionsChanged_coalescesPendingSignals() throws Exception {
    val release = new CountDownLatch(1);
    val blocked = new CountDownLatch(1);
    val blocker = openSession();
    doAnswer(
            inv -> {
              blocked.countDown();
              release.await();
              return null;
            })
        .when(blocker)
        .sendMessage(any(TextMessage.class));
    connectionChangeNotifier.register(blocker, new WsTicketService.Principal("bob", false));
    connectionChangeNotifier.register(session, new WsTicketService.Principal("alice", false));

    connectionChangeNotifier.notifyConnectionsChanged("bob");
    assertThat(blocked.await(WAIT_MS, TimeUnit.MILLISECONDS)).isTrue();
    for (int i = 0; i < 10; i++) connectionChangeNotifier.notifyConnectionsChanged("alice");
    release.countDown();

    verify(session, timeout(WAIT_MS).times(1)).sendMessage(any(TextMessage.class));
    verify(session, after(200).times(1)).sendMessage(any(TextMessage.class));
  }

  @Test
  void notifyConnectionsChanged_serializationFailureDoesNotPropagate() throws Exception {
    when(objectMapper.writeValueAsString(any(WsSignal.class)))
        .thenThrow(new IllegalStateException("boom"))
        .thenReturn("{\"type\":\"connections-changed\"}");
    connectionChangeNotifier.register(session, new WsTicketService.Principal("admin", true));

    assertThatNoException()
        .isThrownBy(() -> connectionChangeNotifier.notifyConnectionsChanged("a"));
    verify(session, after(200).never()).sendMessage(any(TextMessage.class));

    // the dispatcher keeps running after the failure
    connectionChangeNotifier.notifyConnectionsChanged("a");
    verify(session, timeout(WAIT_MS).times(1)).sendMessage(any(TextMessage.class));
  }

  @Test
  void notifyConnectionsChanged_sendFailureDoesNotStopDispatcher() throws Exception {
    val failing = openSession();
    doThrow(new IllegalStateException("boom")).when(failing).sendMessage(any(TextMessage.class));
    connectionChangeNotifier.register(failing, new WsTicketService.Principal("admin", true));

    assertThatNoException()
        .isThrownBy(() -> connectionChangeNotifier.notifyConnectionsChanged("a"));
    verify(failing, timeout(WAIT_MS).times(1)).sendMessage(any(TextMessage.class));

    connectionChangeNotifier.register(session, new WsTicketService.Principal("admin", true));
    connectionChangeNotifier.notifyConnectionsChanged("a");
    verify(session, timeout(WAIT_MS).times(1)).sendMessage(any(TextMessage.class));
  }

  @Test
  void notifyConnectionsChanged_sendsExactPayload() throws Exception {
    val real = new ConnectionChangeNotifier(new ObjectMapper());
    try {
      real.register(session, new WsTicketService.Principal("admin", true));
      real.notifyConnectionsChanged("alice");
      verify(session, timeout(WAIT_MS))
          .sendMessage(new TextMessage("{\"type\":\"connections-changed\"}"));
    } finally {
      real.destroy();
    }
  }
}
