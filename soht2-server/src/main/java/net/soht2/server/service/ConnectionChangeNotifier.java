/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import io.vavr.control.Try;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.server.dto.WsSignal;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

/**
 * Fans out lightweight connection change signals to live WebSocket subscribers.
 *
 * <p>Delivery is scoped to each subscriber's authorization: administrators receive every signal,
 * while regular users receive only signals for their own connections. Delivery is best-effort and
 * off the connection lifecycle critical path: a send failure drops that subscriber instead of
 * blocking or failing the caller, mirroring the history writer's philosophy.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConnectionChangeNotifier {

  private final ObjectMapper objectMapper;
  private final List<Subscription> subscriptions = new CopyOnWriteArrayList<>();

  /**
   * Registers a live WebSocket session and the principal it is authorized as.
   *
   * @param session the live WebSocket session
   * @param principal the principal resolved from the handshake ticket
   */
  public void register(WebSocketSession session, WsTicketService.Principal principal) {
    subscriptions.add(new Subscription(session, principal));
  }

  /**
   * Unregisters a WebSocket session, stopping further signal delivery to it.
   *
   * @param session the WebSocket session to remove
   */
  @SuppressWarnings("resource")
  public void unregister(WebSocketSession session) {
    subscriptions.removeIf(sub -> sub.session() == session);
  }

  /**
   * Notifies all authorized subscribers that the active connections changed. Administrators are
   * always notified; regular users are notified only when the change concerns their own connection.
   *
   * @param ownerUsername the username of the connection that changed, possibly {@code null}
   */
  public void notifyConnectionsChanged(@Nullable String ownerUsername) {
    val json =
        Try.of(WsSignal::connectionsChanged)
            .mapTry(objectMapper::writeValueAsString)
            .onFailure(e -> log.warn("notifyConnectionsChanged: {}", e.toString()))
            // signals are best-effort: never let a serialization failure break the caller
            .recover(Throwable.class, (String) null)
            .get();
    if (json == null) return;

    subscriptions.stream()
        .filter(sub -> isAuthorized(sub, ownerUsername))
        .forEach(sub -> send(sub, json));
  }

  private static boolean isAuthorized(Subscription sub, @Nullable String ownerUsername) {
    return sub.principal().admin() || sub.principal().username().equalsIgnoreCase(ownerUsername);
  }

  private void send(Subscription sub, String json) {
    val session = sub.session();
    try {
      if (!session.isOpen()) {
        unregister(session);
        return;
      }
      // a session may be sent to concurrently from multiple lifecycle threads
      synchronized (session) {
        if (session.isOpen()) session.sendMessage(new TextMessage(json));
      }
    } catch (IOException | RuntimeException e) {
      // delivery is best-effort: drop the subscriber on failure
      log.debug("send: dropping subscriber on failure - {}", e.toString());
      unregister(session);
    }
  }

  /** A live WebSocket subscription bound to an authorized principal. */
  private record Subscription(WebSocketSession session, WsTicketService.Principal principal) {}
}
