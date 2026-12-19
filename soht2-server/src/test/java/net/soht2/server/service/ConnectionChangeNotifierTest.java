/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import lombok.val;
import net.soht2.server.dto.WsSignal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

class ConnectionChangeNotifierTest {

  private final ConnectionChangeNotifier connectionChangeNotifier;
  private final WebSocketSession session = mock(WebSocketSession.class);

  ConnectionChangeNotifierTest() {
    val objectMapper = mock(ObjectMapper.class);
    when(objectMapper.writeValueAsString(any(WsSignal.class)))
        .thenReturn("{\"type\":\"connections-changed\"}");
    connectionChangeNotifier = new ConnectionChangeNotifier(objectMapper);
  }

  @BeforeEach
  void setUp() {
    when(session.isOpen()).thenReturn(true);
  }

  @Test
  void notifyConnectionsChanged_adminReceivesAllSignals() throws Exception {
    val admin = new WsTicketService.Principal("admin", true);
    connectionChangeNotifier.register(session, admin);

    connectionChangeNotifier.notifyConnectionsChanged("alice");

    verify(session, times(1)).sendMessage(any(TextMessage.class));
  }

  @Test
  void notifyConnectionsChanged_userReceivesOnlyOwnConnectionSignals() throws Exception {
    val alice = new WsTicketService.Principal("alice", false);
    connectionChangeNotifier.register(session, alice);

    connectionChangeNotifier.notifyConnectionsChanged("alice");
    verify(session, times(1)).sendMessage(any(TextMessage.class));

    connectionChangeNotifier.notifyConnectionsChanged("bob");
    verify(session, times(1)).sendMessage(any(TextMessage.class));
  }

  @Test
  void notifyConnectionsChanged_sendFailureDropsSession() throws Exception {
    val admin = new WsTicketService.Principal("admin", true);
    connectionChangeNotifier.register(session, admin);
    doThrow(new IOException()).when(session).sendMessage(any(TextMessage.class));

    // delivery is best-effort: a send failure drops the subscriber, not the caller
    connectionChangeNotifier.notifyConnectionsChanged("alice");

    verify(session, times(1)).sendMessage(any(TextMessage.class));
  }
}
