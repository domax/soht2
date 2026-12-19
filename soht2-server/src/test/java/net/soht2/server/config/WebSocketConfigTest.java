/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.config;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import net.soht2.server.service.WsTicketService;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistration;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

class WebSocketConfigTest {

  private final ConnectionChangeWebSocketHandler handler =
      mock(ConnectionChangeWebSocketHandler.class);
  private final WsTicketService wsTicketService = mock(WsTicketService.class);
  private final WebSocketHandlerRegistry registry = mock(WebSocketHandlerRegistry.class);
  private final WebSocketHandlerRegistration registration =
      mock(WebSocketHandlerRegistration.class);
  private final Soht2ServerConfig soht2ServerConfig = new Soht2ServerConfig();

  private void stubRegistration() {
    when(registry.addHandler(any(WebSocketHandler.class), any(String[].class)))
        .thenReturn(registration);
    when(registration.addInterceptors(any(HandshakeInterceptor.class))).thenReturn(registration);
  }

  @Test
  void registerWebSocketHandlers_passesConfiguredAllowedOrigins() {
    stubRegistration();
    soht2ServerConfig.getCors().setAllowedOrigins(List.of(" http://localhost:5173 ", ""));

    new WebSocketConfig(handler, wsTicketService, soht2ServerConfig)
        .registerWebSocketHandlers(registry);

    verify(registration).setAllowedOrigins("http://localhost:5173");
  }

  @Test
  void registerWebSocketHandlers_emptyAllowedOriginsKeepsSameOriginDefault() {
    stubRegistration();

    new WebSocketConfig(handler, wsTicketService, soht2ServerConfig)
        .registerWebSocketHandlers(registry);

    // an empty allowed-origins list is passed through; Spring keeps its same-origin-only default
    verify(registration).setAllowedOrigins();
  }
}
