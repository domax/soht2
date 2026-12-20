/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.config;

import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.val;
import net.soht2.common.dto.Soht2Protocol;
import net.soht2.server.service.Soht2StreamService;
import net.soht2.server.service.WsTicketService;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * Registers the connection change signal WebSocket endpoint and the stream transport endpoint.
 *
 * <p>The endpoint is reachable at the HTTP level (see {@link SecurityConfig}); the handshake
 * interceptor enforces the single-use ticket, so no signals are delivered to an unauthenticated
 * subscriber. The path is relative to the servlet context path, matching how the UI derives its API
 * base URL.
 *
 * <p>The stream transport endpoint lives under {@code /api/**}, so its handshake requires HTTP
 * Basic credentials; {@link StreamHandshakeInterceptor} enforces connection ownership and binding.
 */
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

  /** The WebSocket endpoint path for connection change signals. */
  static final String CONNECTIONS_WS_PATH = "/ws/connections";

  /** The WebSocket endpoint path pattern for the stream transport. */
  static final String STREAM_WS_PATH = "/api/connection/*/" + Soht2Protocol.PATH_STREAM;

  private final ConnectionChangeWebSocketHandler connectionChangeWebSocketHandler;
  private final WsTicketService wsTicketService;
  private final Soht2ServerConfig soht2ServerConfig;
  private final StreamWebSocketHandler streamWebSocketHandler;
  private final Soht2StreamService soht2StreamService;

  @Override
  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    // Spring rejects cross-origin handshakes unless the registration allows the origin, so mirror
    // the HTTP CORS settings: soht2.server.cors.allowed-origins governs both (e.g. the Vite
    // dev-server origin). An empty list keeps the same-origin-only default.
    val allowedOrigins = allowedOrigins();
    registry
        .addHandler(connectionChangeWebSocketHandler, CONNECTIONS_WS_PATH)
        .addInterceptors(new WsTicketHandshakeInterceptor(wsTicketService))
        .setAllowedOrigins(allowedOrigins.toArray(String[]::new));
    registry
        .addHandler(streamWebSocketHandler, STREAM_WS_PATH)
        .addInterceptors(new StreamHandshakeInterceptor(soht2StreamService))
        .setAllowedOrigins(allowedOrigins.toArray(String[]::new));
  }

  private List<String> allowedOrigins() {
    return soht2ServerConfig.getCors().getAllowedOrigins().stream()
        .map(String::trim)
        .filter(StringUtils::hasLength)
        .toList();
  }
}
