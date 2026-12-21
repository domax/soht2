/* SOHT2 © Licensed under MIT 2026. */
import { useCallback, useEffect, useRef, useState } from 'react';
import { WsApi, wsUrl, type WsSignal } from '../api/soht2Api';

export type WsConnectionState = 'idle' | 'connecting' | 'open' | 'error';

export type WsSignalHandler = (signal: WsSignal) => void;

// Reconnection policy for an established connection closed by the server side (e.g. a
// reverse-proxy idle timeout): one immediate attempt plus one attempt after the delay.
const RECONNECT_MAX_ATTEMPTS = 2;
const RECONNECT_RETRY_DELAY_MS = 5000;

function buildTicketUrl(ticket: string): string {
  return wsUrl('/ws/connections', { ticket });
}

/**
 * Manages the shared live WebSocket connection for connection change signals.
 *
 * <p>Connects with a short-lived ticket issued via the authenticated ticket endpoint and exposes
 * the connection state plus typed signal events. Consumers subscribe via {@link WsSignalHandler}.
 *
 * <p>Once a connection has been established and is subsequently closed by the server side or the
 * network, the hook tries to re-establish it immediately and, on failure, once more after
 * {@link RECONNECT_RETRY_DELAY_MS}; only the final failure is reported as `error`. A connection
 * that never reached `open` fails without retrying, and an intentional {@link close} never
 * reconnects.
 */
export default function useWebSocket(
  enabled: boolean,
  onSignal: WsSignalHandler
): Readonly<{ state: WsConnectionState; connect: () => Promise<void>; close: () => void }> {
  const [state, setState] = useState<WsConnectionState>('idle');
  const onSignalRef = useRef(onSignal);
  useEffect(() => {
    onSignalRef.current = onSignal;
  }, [onSignal]);
  const wsRef = useRef<WebSocket | null>(null);
  const connectingRef = useRef(false);
  const connectIdRef = useRef(0);
  // True once the current connection has been established; drives reconnection after an
  // established connection is closed. Reset by an intentional close or a fresh connect.
  const establishedRef = useRef(false);
  const reconnectAttemptsRef = useRef(0);
  const reconnectTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const clearReconnectTimer = useCallback(() => {
    if (reconnectTimerRef.current !== null) {
      clearTimeout(reconnectTimerRef.current);
      reconnectTimerRef.current = null;
    }
  }, []);

  const close = useCallback(() => {
    connectIdRef.current += 1;
    const ws = wsRef.current;
    wsRef.current = null;
    if (ws) {
      try {
        ws.close();
      } catch {
        // best-effort: a failing close must not break the caller
      }
    }
    connectingRef.current = false;
    establishedRef.current = false;
    reconnectAttemptsRef.current = 0;
    clearReconnectTimer();
    setState('idle');
  }, [clearReconnectTimer]);

  // Latest connect implementation, so the reconnect scheduler can re-enter it without a
  // circular useCallback dependency.
  const connectRef = useRef<() => Promise<void>>(async () => {});

  const scheduleReconnect = useCallback(() => {
    if (reconnectAttemptsRef.current >= RECONNECT_MAX_ATTEMPTS) {
      setState('error');
      return;
    }
    reconnectAttemptsRef.current += 1;
    if (reconnectAttemptsRef.current === 1) {
      void connectRef.current();
      return;
    }
    setState('connecting');
    reconnectTimerRef.current = setTimeout(() => {
      reconnectTimerRef.current = null;
      void connectRef.current();
    }, RECONNECT_RETRY_DELAY_MS);
  }, []);

  const connect = useCallback(async () => {
    const connectId = ++connectIdRef.current;
    if (connectingRef.current) return;
    connectingRef.current = true;
    setState('connecting');
    // Shared failure path: a stale generation is ignored; an established connection is
    // reconnected, a connection that never opened simply fails.
    const fail = () => {
      if (connectId !== connectIdRef.current) return;
      connectingRef.current = false;
      if (establishedRef.current) {
        scheduleReconnect();
      } else {
        setState('error');
      }
    };
    try {
      const ticket = await WsApi.issueTicket();
      if (connectId !== connectIdRef.current) {
        connectingRef.current = false;
        return;
      }
      const ws = new WebSocket(buildTicketUrl(ticket.ticket));
      wsRef.current = ws;
      ws.onopen = () => {
        if (connectId !== connectIdRef.current) return;
        connectingRef.current = false;
        establishedRef.current = true;
        reconnectAttemptsRef.current = 0;
        setState('open');
      };
      ws.onmessage = (event: MessageEvent) => {
        if (connectId !== connectIdRef.current) return;
        try {
          onSignalRef.current(JSON.parse(event.data) as WsSignal);
        } catch {
          // ignore malformed frames; the next signal retries delivery
        }
      };
      ws.onclose = () => {
        // the close handler reports the failure (or schedules a reconnection)
        fail();
      };
      ws.onerror = () => {
        // the close handler reports the failure
      };
    } catch {
      fail();
    }
  }, [scheduleReconnect]);

  useEffect(() => {
    connectRef.current = connect;
  }, [connect]);

  useEffect(() => {
    if (!enabled) {
      close();
      return;
    }
    void connect();
    return () => {
      close();
    };
  }, [enabled, connect, close]);

  return { state, connect, close };
}
