/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A lightweight WebSocket change signal pushed to subscribed browsers. Signals carry no connection
 * records or credentials; the {@code type} discriminates what changed so the channel can be
 * extended to other screens (for example history or users) without a new transport.
 *
 * @param type the signal type, for example {@code connections-changed}
 */
public record WsSignal(@JsonProperty("type") String type) {

  /** The signal type indicating the authorized set of active connections changed. */
  public static final String TYPE_CONNECTIONS_CHANGED = "connections-changed";

  /**
   * Builds a signal indicating the active connections changed.
   *
   * @return the connections-changed signal
   */
  public static WsSignal connectionsChanged() {
    return new WsSignal(TYPE_CONNECTIONS_CHANGED);
  }
}
