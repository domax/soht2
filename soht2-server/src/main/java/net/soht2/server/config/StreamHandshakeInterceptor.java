/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.config;

import static net.soht2.common.dto.Soht2Protocol.HEADER_STREAM_ENCODING;
import static net.soht2.server.config.SecurityConfig.CLIENT_HEADER;
import static net.soht2.server.config.SecurityConfig.CLIENT_VALUE;

import io.vavr.control.Try;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.common.compress.CompressionType;
import net.soht2.server.service.ServerConnection;
import net.soht2.server.service.Soht2StreamService;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * Validates a stream transport upgrade on {@code /api/connection/{id}/stream} and binds the
 * connection to the stream transport.
 *
 * <p>The request is already authenticated by the {@code /api/**} security rule. The upgrade is
 * rejected without switching protocols when the tunnel client header is missing ({@code 403}), the
 * encoding is unsupported ({@code 400}), the connection is missing or closed ({@code 410}), it
 * belongs to another user ({@code 403}), or it already carried HTTP requests or a stream ({@code
 * 409}). A binding whose upgrade does not complete is released, so the client can fall back to HTTP
 * requests on the same connection.
 */
@Slf4j
@NullMarked
public class StreamHandshakeInterceptor implements HandshakeInterceptor {

  /** The session attribute key holding the bound {@link ServerConnection}. */
  public static final String CONNECTION_ATTR = "soht2StreamConnection";

  /** The session attribute key holding the normalized stream encoding, absent for none. */
  public static final String ENCODING_ATTR = "soht2StreamEncoding";

  private final Soht2StreamService soht2StreamService;

  public StreamHandshakeInterceptor(Soht2StreamService soht2StreamService) {
    this.soht2StreamService = soht2StreamService;
  }

  @Override
  public boolean beforeHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      Map<String, Object> attributes) {
    if (!CLIENT_VALUE.equals(request.getHeaders().getFirst(CLIENT_HEADER)))
      return reject(response, HttpStatus.FORBIDDEN, "missing tunnel client header");
    if (!(request.getPrincipal() instanceof Authentication authentication))
      return reject(response, HttpStatus.UNAUTHORIZED, "not authenticated");

    val id = connectionId(request);
    if (id.isEmpty()) return reject(response, HttpStatus.BAD_REQUEST, "malformed connection id");

    val encoding = request.getHeaders().getFirst(HEADER_STREAM_ENCODING);
    val type = compressionType(encoding);
    if (type.isEmpty())
      return reject(response, HttpStatus.BAD_REQUEST, "unsupported encoding " + encoding);

    return soht2StreamService
        .bind(id.get(), authentication)
        .map(sc -> {
          log.debug("beforeHandshake: id={}, encoding={} - accepted", id.get(), type.get());
          attributes.put(CONNECTION_ATTR, sc);
          if (type.get() != CompressionType.NONE)
            attributes.put(ENCODING_ATTR, type.get().name().toLowerCase(Locale.ROOT));
          if (request instanceof ServletServerHttpRequest servletRequest)
            servletRequest.getServletRequest().setAttribute(CONNECTION_ATTR, sc);
          return true;
        })
        .recover(
            ResponseStatusException.class,
            e -> reject(response, HttpStatus.valueOf(e.getStatusCode().value()), e.getReason()))
        .get();
  }

  @Override
  public void afterHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      @Nullable Exception exception) {
    if (!(request instanceof ServletServerHttpRequest servletRequest)) return;
    if (!(servletRequest.getServletRequest().getAttribute(CONNECTION_ATTR)
        instanceof ServerConnection sc)) return;
    val switched =
        response instanceof ServletServerHttpResponse servletResponse
            && servletResponse.getServletResponse().getStatus()
                == HttpStatus.SWITCHING_PROTOCOLS.value();
    if (exception == null && switched) return;
    log.debug(
        "afterHandshake: id={} - upgrade not completed, releasing the stream binding: {}",
        sc.soht2().id(),
        exception == null ? "no protocol switch" : exception.toString());
    sc.unbindStream();
  }

  private static boolean reject(
      ServerHttpResponse response, HttpStatus status, @Nullable String reason) {
    log.debug("beforeHandshake: rejected with {} - {}", status.value(), reason);
    response.setStatusCode(status);
    return false;
  }

  /** Extracts {@code {id}} from {@code .../connection/{id}/stream}. */
  private static Optional<UUID> connectionId(ServerHttpRequest request) {
    val segments = request.getURI().getPath().split("/");
    return segments.length < 2
        ? Optional.empty()
        : Try.of(() -> UUID.fromString(segments[segments.length - 2])).toJavaOptional();
  }

  private static Optional<CompressionType> compressionType(@Nullable String encoding) {
    if (encoding == null || encoding.isBlank()) return Optional.of(CompressionType.NONE);
    return Try.of(() -> CompressionType.valueOf(encoding.trim().toUpperCase(Locale.ROOT)))
        .toJavaOptional();
  }
}
