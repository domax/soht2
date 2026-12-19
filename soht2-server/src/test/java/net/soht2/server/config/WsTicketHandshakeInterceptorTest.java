/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import lombok.val;
import net.soht2.server.service.WsTicketService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;

class WsTicketHandshakeInterceptorTest {

  private final WsTicketService wsTicketService = mock(WsTicketService.class);
  private final WsTicketHandshakeInterceptor interceptor =
      new WsTicketHandshakeInterceptor(wsTicketService);
  private final WebSocketHandler wsHandler = mock(WebSocketHandler.class);
  private final ServerHttpRequest request = mock(ServerHttpRequest.class);
  private final Map<String, Object> attributes = new HashMap<>();

  @SuppressWarnings("SameParameterValue")
  private void stubTicket(String ticket, WsTicketService.Principal principal) {
    when(request.getURI()).thenReturn(URI.create("ws://localhost/ws/connections?ticket=" + ticket));
    when(wsTicketService.consume(ticket)).thenReturn(principal);
  }

  @Test
  void beforeHandshake_validTicketStoresPrincipalAndAccepts() {
    stubTicket("ticket-123", new WsTicketService.Principal("alice", false));

    val accepted =
        interceptor.beforeHandshake(request, mock(ServerHttpResponse.class), wsHandler, attributes);

    assertThat(accepted).isTrue();
    assertThat(attributes).containsKey(WsTicketHandshakeInterceptor.PRINCIPAL_ATTR);
  }

  @Test
  void beforeHandshake_invalidTicketRejected() {
    when(request.getURI()).thenReturn(URI.create("ws://localhost/ws/connections?ticket=nope"));
    when(wsTicketService.consume("nope")).thenReturn(null);
    val response = mock(ServerHttpResponse.class);

    val accepted = interceptor.beforeHandshake(request, response, wsHandler, attributes);

    assertThat(accepted).isFalse();
    assertThat(attributes).isEmpty();
    verify(response).setStatusCode(HttpStatus.FORBIDDEN);
  }

  @Test
  void beforeHandshake_reusedTicketRejected() {
    stubTicket("ticket-123", new WsTicketService.Principal("alice", false));
    val accepted =
        interceptor.beforeHandshake(request, mock(ServerHttpResponse.class), wsHandler, attributes);
    assertThat(accepted).isTrue();

    // the ticket is single-use: a second handshake presenting it is rejected
    doReturn(null).when(wsTicketService).consume("ticket-123");
    val secondAttributes = new HashMap<String, Object>();
    val response = mock(ServerHttpResponse.class);
    val acceptedAgain = interceptor.beforeHandshake(request, response, wsHandler, secondAttributes);
    assertThat(acceptedAgain).isFalse();
    verify(response).setStatusCode(HttpStatus.FORBIDDEN);
  }
}
