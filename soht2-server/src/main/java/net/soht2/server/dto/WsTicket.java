/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A single-use WebSocket handshake ticket.
 *
 * @param ticket the opaque ticket value to present on the WebSocket handshake
 */
public record WsTicket(@JsonProperty("ticket") String ticket) {}
