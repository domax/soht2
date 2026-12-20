/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.config;

import io.vavr.control.Try;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.server.service.ServerConnection;
import net.soht2.server.service.Soht2StreamService;
import net.soht2.server.service.StreamSession;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.BinaryWebSocketHandler;

/**
 * Handles stream transport WebSockets accepted by {@link StreamHandshakeInterceptor}. Messages are
 * received as fragments and assembled by the {@link StreamSession}, so the container's binary
 * message buffer stays small.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StreamWebSocketHandler extends BinaryWebSocketHandler {

  static final String SESSION_ATTR = "soht2StreamSession";

  private final Soht2StreamService soht2StreamService;

  @Override
  public void afterConnectionEstablished(@NonNull WebSocketSession session) {
    if (!(session.getAttributes().get(StreamHandshakeInterceptor.CONNECTION_ATTR)
        instanceof ServerConnection sc)) {
      // the interceptor guards this; close defensively if a session somehow lacks a connection
      Try.run(() -> session.close(CloseStatus.SERVER_ERROR));
      return;
    }
    val encoding = (String) session.getAttributes().get(StreamHandshakeInterceptor.ENCODING_ATTR);
    session.getAttributes().put(SESSION_ATTR, soht2StreamService.start(sc, session, encoding));
  }

  @Override
  protected void handleBinaryMessage(
      @NonNull WebSocketSession session, @NonNull BinaryMessage message) {
    val streamSession = streamSessionOf(session);
    if (streamSession != null) streamSession.receive(message.getPayload(), message.isLast());
  }

  @Override
  public void handleTransportError(@NonNull WebSocketSession session, @NonNull Throwable e) {
    log.debug("handleTransportError: session={} - {}", session.getId(), e.toString());
    closeConnection(session, CloseStatus.SERVER_ERROR);
  }

  @Override
  public void afterConnectionClosed(
      @NonNull WebSocketSession session, @NonNull CloseStatus status) {
    closeConnection(session, status);
  }

  @Override
  public boolean supportsPartialMessages() {
    return true;
  }

  private void closeConnection(WebSocketSession session, CloseStatus status) {
    val streamSession = streamSessionOf(session);
    if (streamSession != null) streamSession.closed(status);
    else if (session.getAttributes().get(StreamHandshakeInterceptor.CONNECTION_ATTR)
        instanceof ServerConnection sc) sc.close();
  }

  private static @Nullable StreamSession streamSessionOf(WebSocketSession session) {
    return session.getAttributes().get(SESSION_ATTR) instanceof StreamSession s ? s : null;
  }
}
