/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static java.util.Optional.ofNullable;
import static net.soht2.server.service.ExceptionHelper.conflict;
import static net.soht2.server.service.ExceptionHelper.forbidden;

import io.vavr.control.Try;
import jakarta.websocket.Session;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.common.dto.Soht2Protocol.TransportType;
import net.soht2.server.config.Soht2ServerConfig;
import org.jspecify.annotations.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;

/** Binds connections to the stream transport and starts their {@link StreamSession}s. */
@Slf4j
@Service
@RequiredArgsConstructor
public class Soht2StreamService {

  /** Tomcat's per-session read idle timeout property, in milliseconds ({@link Long}). */
  static final String READ_IDLE_TIMEOUT_MS = "org.apache.tomcat.websocket.READ_IDLE_TIMEOUT_MS";

  private final Soht2Service soht2Service;
  private final Soht2ServerConfig soht2ServerConfig;

  /**
   * Validates a stream upgrade for a connection and binds the connection to the stream transport.
   *
   * @param id the connection identifier
   * @param authentication the authenticated client
   * @return the bound connection, or a failure with {@code 410 Gone} if the connection is missing
   *     or closed, {@code 403 Forbidden} if it belongs to another user, or {@code 409 Conflict} if
   *     it already carried HTTP requests or a stream
   */
  public Try<ServerConnection> bind(UUID id, Authentication authentication) {
    return soht2Service
        .findOpened(id)
        .filter(
            sc -> soht2Service.isConnectionOwner(authentication, id),
            () -> forbidden("Connection " + id + " belongs to another user"))
        .filter(
            ServerConnection::bindStream,
            () -> conflict("Connection " + id + " is already bound to a transport"));
  }

  /**
   * Starts the stream session for a connection bound by {@link #bind(UUID, Authentication)}.
   *
   * @param sc the bound connection
   * @param session the established WebSocket session
   * @param encoding the compression encoding of compressed client messages, or {@code null}
   * @return the started stream session
   */
  public StreamSession start(
      ServerConnection sc, WebSocketSession session, @Nullable String encoding) {
    // a client that sends nothing, not even pings, is closed with 1001 by the container
    val readIdleTimeout = soht2ServerConfig.getAbandonedConnections().getTimeout().toMillis();
    Try.run(() ->
            ofNullable(((NativeWebSocketSession) session).getNativeSession(Session.class))
                .map(Session::getUserProperties)
                .ifPresent(p -> p.put(READ_IDLE_TIMEOUT_MS, readIdleTimeout)))
        .onFailure(e -> log.warn("start: read idle timeout not set - {}", e.toString()));

    val streamSession =
        StreamSession.builder()
            .sc(sc)
            .session(session)
            .encoding(encoding)
            .decompressor((data, enc) -> soht2Service.decompress(sc, data, enc))
            .maxMessageSize(soht2ServerConfig.getMaxRequestSize().toBytes() + 1)
            .socketReadTimeoutMillis(
                (int) Math.max(1, soht2ServerConfig.getSocketReadTimeout().toMillis()))
            .build();
    log.info("start: id={}, encoding={}", sc.soht2().id(), encoding);
    streamSession.start();
    soht2Service.recordTransport(sc, TransportType.STREAM);
    return streamSession;
  }
}
