/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.UUID;
import lombok.val;
import net.soht2.server.config.Soht2ServerConfig;
import net.soht2.server.entity.UserEntity;
import org.jspecify.annotations.Nullable;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/**
 * Issues and consumes short-lived, single-use tickets for WebSocket handshake authentication.
 *
 * <p>Browsers cannot set an {@code Authorization} header on a WebSocket handshake, so the UI first
 * requests a ticket over an authenticated REST call and then presents it as a query parameter. A
 * ticket is consumable at most once and expires after the configured TTL; it never carries the
 * user's Basic credentials.
 */
@Service
public class WsTicketService {

  /** The maximum number of outstanding tickets kept in the cache. */
  static final int MAX_TICKETS = 10_000;

  private final Cache<String, Principal> tickets;

  public WsTicketService(Soht2ServerConfig soht2ServerConfig) {
    this.tickets =
        Caffeine.newBuilder()
            .expireAfterWrite(soht2ServerConfig.getWsTicketTtl())
            .maximumSize(MAX_TICKETS)
            .build();
  }

  /**
   * Issues a new single-use ticket bound to the authenticated principal.
   *
   * @param authentication the authenticated principal the ticket is bound to
   * @return the opaque ticket value
   */
  public String issue(Authentication authentication) {
    val ticket = UUID.randomUUID().toString();
    tickets.put(ticket, principalOf(authentication));
    return ticket;
  }

  /**
   * Consumes a ticket, returning the principal it was bound to. Consumption is atomic: a ticket can
   * be consumed at most once, and an unknown or expired ticket yields {@code null}.
   *
   * @param ticket the ticket value presented by a WebSocket handshake
   * @return the bound principal, or {@code null} when the ticket is invalid
   */
  public @Nullable Principal consume(@Nullable String ticket) {
    if (ticket == null || ticket.isBlank()) return null;
    return tickets.asMap().remove(ticket);
  }

  private static Principal principalOf(Authentication authentication) {
    return new Principal(
        authentication.getName(),
        authentication.getAuthorities().stream()
            .anyMatch(a -> UserEntity.ROLE_ADMIN.equals(a.getAuthority())));
  }

  /**
   * The principal a WebSocket ticket is bound to.
   *
   * @param username the authenticated username
   * @param admin whether the principal has the administrative role
   */
  public record Principal(String username, boolean admin) {}
}
