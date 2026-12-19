/* SOHT2 © Licensed under MIT 2026. */
import { useCallback, useEffect, useRef, useState } from 'react';
import { WsApi, wsUrl, type WsSignal } from '../api/soht2Api';

export type WsConnectionState = 'idle' | 'connecting' | 'open' | 'error';

export type WsSignalHandler = (signal: WsSignal) => void;

function buildTicketUrl(ticket: string): string {
  return wsUrl('/ws/connections', { ticket });
}

/**
 * Manages the shared live WebSocket connection for connection change signals.
 *
 * <p>Connects with a short-lived ticket issued via the authenticated ticket endpoint and exposes
 * the connection state plus typed signal events. Consumers subscribe via {@link WsSignalHandler}.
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
    setState('idle');
  }, []);

  const connect = useCallback(async () => {
    const connectId = ++connectIdRef.current;
    if (connectingRef.current) return;
    connectingRef.current = true;
    setState('connecting');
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
        if (connectId !== connectIdRef.current) return;
        connectingRef.current = false;
        setState('error');
      };
      ws.onerror = () => {
        // the close handler reports the failure
      };
    } catch {
      if (connectId !== connectIdRef.current) return;
      connectingRef.current = false;
      setState('error');
    }
  }, []);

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
