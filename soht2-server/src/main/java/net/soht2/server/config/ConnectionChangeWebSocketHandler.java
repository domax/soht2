/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.config;

import io.vavr.control.Try;
import lombok.RequiredArgsConstructor;
import lombok.val;
import net.soht2.server.service.ConnectionChangeNotifier;
import net.soht2.server.service.WsTicketService;
import org.jspecify.annotations.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * Handles live WebSocket subscriptions for connection change signals.
 *
 * <p>The handshake interceptor has already validated the ticket and stored the resolved principal
 * in the session attributes by the time a session reaches this handler. The handler registers the
 * session with the notifier on establishment and unregisters it on close, so signal delivery tracks
 * the live subscriptions exactly.
 */
@Component
@RequiredArgsConstructor
public class ConnectionChangeWebSocketHandler extends TextWebSocketHandler {

  private final ConnectionChangeNotifier connectionChangeNotifier;

  @Override
  public void afterConnectionEstablished(@NonNull WebSocketSession session) {
    val principal = principalOf(session);
    if (principal == null)
      // the interceptor guards this; close defensively if a session somehow lacks a principal
      Try.run(session::close);
    else connectionChangeNotifier.register(session, principal);
  }

  @Override
  public void afterConnectionClosed(
      @NonNull WebSocketSession session, @NonNull CloseStatus status) {
    connectionChangeNotifier.unregister(session);
  }

  private static WsTicketService.Principal principalOf(WebSocketSession session) {
    val attribute = session.getAttributes().get(WsTicketHandshakeInterceptor.PRINCIPAL_ATTR);
    return attribute instanceof WsTicketService.Principal principal ? principal : null;
  }
}
