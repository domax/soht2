/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.controller;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import net.soht2.server.dto.WsTicket;
import net.soht2.server.service.WsTicketService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller for issuing short-lived WebSocket handshake tickets.
 *
 * <p>Browsers cannot set an {@code Authorization} header on a WebSocket connection, so the UI
 * requests a ticket over an authenticated REST call and presents it as a query parameter when the
 * WebSocket handshake is performed.
 */
@Tag(name = "WebSocket Tickets")
@RequiredArgsConstructor
@RestController
@RequestMapping("/api/ws-ticket")
public class WsTicketController {

  private final WsTicketService wsTicketService;

  /**
   * Issues a single-use WebSocket handshake ticket bound to the current user.
   *
   * @param authentication the current authentication object containing user details
   * @return a {@link WsTicket} carrying the opaque ticket value
   */
  // <editor-fold desc="OpenAPI Annotations">
  @SecurityRequirement(name = "Basic Authentication")
  @Operation(
      summary = "Issues a WebSocket connection change ticket.",
      description =
          "Issues a short-lived, single-use ticket bound to the authenticated user, to be presented"
              + " as the `ticket` query parameter on the WebSocket handshake.")
  @ApiResponse(responseCode = "200")
  @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(hidden = true)))
  @PostMapping(produces = APPLICATION_JSON_VALUE)
  // </editor-fold>
  public ResponseEntity<WsTicket> ticket(Authentication authentication) {
    return ResponseEntity.ok().body(new WsTicket(wsTicketService.issue(authentication)));
  }
}
