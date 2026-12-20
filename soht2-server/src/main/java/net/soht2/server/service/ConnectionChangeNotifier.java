/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import io.vavr.control.Try;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import lombok.val;
import net.soht2.server.dto.WsSignal;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import tools.jackson.databind.ObjectMapper;

/**
 * Fans out lightweight connection change signals to live WebSocket subscribers.
 *
 * <p>Delivery is scoped to each subscriber's authorization: administrators receive every signal,
 * while regular users receive only signals for their own connections. Signals are informational and
 * best-effort: {@link #notifyConnectionsChanged} only marks authorized subscribers as pending and
 * never serializes or sends on the caller's thread. A dedicated dispatcher thread delivers one
 * payload per pending subscriber, so signals raised before delivery coalesce. A send failure or a
 * subscriber exceeding the send limits drops that subscriber instead of affecting the caller.
 */
@Slf4j
@Component
public class ConnectionChangeNotifier implements DisposableBean {

  static final int SEND_TIME_LIMIT_MS = 5_000;
  static final int BUFFER_SIZE_LIMIT = 64 * 1024;

  private final ObjectMapper objectMapper;
  private final List<Subscription> subscriptions = new CopyOnWriteArrayList<>();
  private final BlockingQueue<Subscription> pending = new LinkedBlockingQueue<>();
  private final Thread dispatcher;

  @SuppressWarnings("java:S3077") // payload is immutable once created
  private volatile @Nullable TextMessage payload;

  public ConnectionChangeNotifier(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
    this.dispatcher = Thread.ofPlatform().name("soht2-ws-signal").daemon().start(this::dispatch);
  }

  /**
   * Registers a live WebSocket session and the principal it is authorized as.
   *
   * @param session the live WebSocket session
   * @param principal the principal resolved from the handshake ticket
   */
  public void register(WebSocketSession session, WsTicketService.Principal principal) {
    val decorated =
        new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS, BUFFER_SIZE_LIMIT);
    subscriptions.add(new Subscription(session, decorated, principal));
  }

  /**
   * Unregisters a WebSocket session, stopping further signal delivery to it.
   *
   * @param session the WebSocket session to remove
   */
  @SuppressWarnings("resource")
  public void unregister(WebSocketSession session) {
    subscriptions.removeIf(sub -> {
      if (sub.session() != session) return false;
      sub.active().set(false);
      return true;
    });
  }

  /**
   * Notifies all authorized subscribers that the active connections changed. Administrators are
   * always notified; regular users are notified only when the change concerns their own connection.
   * The call only queues the signal and returns without waiting for delivery.
   *
   * @param ownerUsername the username of the connection that changed, possibly {@code null}
   */
  public void notifyConnectionsChanged(@Nullable String ownerUsername) {
    for (val sub : subscriptions)
      if (isAuthorized(sub, ownerUsername)
          && sub.pending().compareAndSet(false, true)
          && !pending.offer(sub))
        log.debug("notifyConnectionsChanged: dropping subscriber on queue overflow");
  }

  @Override
  public void destroy() {
    dispatcher.interrupt();
    pending.clear();
  }

  private static boolean isAuthorized(Subscription sub, @Nullable String ownerUsername) {
    return sub.principal().admin() || sub.principal().username().equalsIgnoreCase(ownerUsername);
  }

  private void dispatch() {
    while (!Thread.currentThread().isInterrupted()) {
      final Subscription sub;
      try {
        sub = pending.take();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
      // signals raised from now on are retained for a later delivery
      sub.pending().set(false);
      try {
        if (sub.active().get()) send(sub);
      } catch (RuntimeException e) {
        log.warn("dispatch: {}", e.toString());
      }
    }
  }

  private @Nullable TextMessage payload() {
    var message = payload;
    if (message == null) {
      message =
          Try.of(WsSignal::connectionsChanged)
              .mapTry(objectMapper::writeValueAsString)
              .map(TextMessage::new)
              .onFailure(e -> log.warn("payload: {}", e.toString()))
              .getOrNull();
      payload = message;
    }
    return message;
  }

  @SuppressWarnings("resource")
  private void send(Subscription sub) {
    val message = payload();
    if (message == null) return;
    val session = sub.decorated();
    try {
      if (session.isOpen()) session.sendMessage(message);
      else unregister(sub.session());
    } catch (IOException | RuntimeException e) {
      // delivery is best-effort: drop the subscriber on failure
      log.debug("send: dropping subscriber on failure - {}", e.toString());
      unregister(sub.session());
    }
  }

  /** A live WebSocket subscription bound to an authorized principal. */
  private record Subscription(
      WebSocketSession session,
      WebSocketSession decorated,
      WsTicketService.Principal principal,
      AtomicBoolean pending,
      AtomicBoolean active) {

    Subscription(
        WebSocketSession session, WebSocketSession decorated, WsTicketService.Principal principal) {
      this(session, decorated, principal, new AtomicBoolean(), new AtomicBoolean(true));
    }
  }
}
