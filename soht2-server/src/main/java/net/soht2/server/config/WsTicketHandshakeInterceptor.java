/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.config;

import static java.util.Optional.ofNullable;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import net.soht2.server.service.WsTicketService;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * Validates and consumes a WebSocket handshake ticket before the connection is established.
 *
 * <p>The ticket is presented as a {@code ticket} query parameter on the WebSocket handshake URI;
 * browsers cannot set an {@code Authorization} header on a WebSocket connection. An invalid,
 * expired, or already-consumed ticket rejects the handshake, so no session is ever registered
 * without a valid principal.
 */
@Slf4j
@NullMarked
public class WsTicketHandshakeInterceptor implements HandshakeInterceptor {

  /** The session attribute key holding the principal resolved from a consumed ticket. */
  public static final String PRINCIPAL_ATTR = "wsTicketPrincipal";

  private static final String TICKET_PARAM = "ticket";

  private final WsTicketService wsTicketService;

  public WsTicketHandshakeInterceptor(WsTicketService wsTicketService) {
    this.wsTicketService = wsTicketService;
  }

  @Override
  public boolean beforeHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      Map<String, Object> attributes) {
    return consumeTicket(request)
        .map(p -> {
          log.debug("beforeHandshake: principal accepted: {}", p);
          attributes.put(PRINCIPAL_ATTR, p);
          return true;
        })
        .orElseGet(() -> {
          log.debug("beforeHandshake: principal rejected - missing or invalid ticket");
          response.setStatusCode(HttpStatus.FORBIDDEN);
          return false;
        });
  }

  @Override
  public void afterHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      @Nullable Exception exception) {
    // nothing to clean up: the ticket was consumed before the handshake was accepted
    log.atTrace()
        .setMessage("afterHandshake: principal={}")
        .addArgument(request::getPrincipal)
        .log();
  }

  private Optional<WsTicketService.Principal> consumeTicket(ServerHttpRequest request) {
    return ofNullable(request.getURI().getQuery()).stream()
        .flatMap(query -> Arrays.stream(query.split("&")))
        .map(param -> param.split("=", 2))
        .filter(parts -> parts.length == 2)
        .filter(parts -> TICKET_PARAM.equals(parts[0]))
        .map(parts -> parts[1])
        .filter(value -> !value.isBlank())
        .findAny()
        .map(value -> URLDecoder.decode(value, StandardCharsets.UTF_8))
        .map(wsTicketService::consume);
  }
}
