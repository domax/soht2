/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import lombok.val;
import net.soht2.server.config.Soht2ServerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;

class WsTicketServiceTest {

  private final WsTicketService wsTicketService;

  WsTicketServiceTest() {
    val config = new Soht2ServerConfig();
    config.setWsTicketTtl(Duration.ofMillis(50));
    this.wsTicketService = new WsTicketService(config);
  }

  private Authentication authentication(String username, boolean admin) {
    val role = admin ? "ADMIN" : "USER";
    val principal = new User(username, "x", List.of(new SimpleGrantedAuthority(role)));
    return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
  }

  @Test
  void issueConsumeAndReuseRejection() {
    val ticket = wsTicketService.issue(authentication("alice", false));
    assertThat(ticket).isNotBlank();

    val principal = wsTicketService.consume(ticket);
    assertThat(principal).isNotNull();
    assertThat(principal.username()).isEqualTo("alice");
    assertThat(principal.admin()).isFalse();

    // a ticket is single-use: the second consume of the same ticket is rejected
    assertThat(wsTicketService.consume(ticket)).isNull();
  }

  @Test
  void consumeUnknownTicketYieldsNull() {
    assertThat(wsTicketService.consume("no-such-ticket")).isNull();
  }

  @Test
  void consumeExpiredTicketYieldsNull() {
    val ticket = wsTicketService.issue(authentication("bob", true));
    assertThat(wsTicketService.consume(ticket)).isNotNull();

    // the ticket TTL is short enough to elapse during the test
    sleep();
    assertThat(wsTicketService.consume(ticket)).isNull();
  }

  private void sleep() {
    try {
      Thread.sleep(200);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
