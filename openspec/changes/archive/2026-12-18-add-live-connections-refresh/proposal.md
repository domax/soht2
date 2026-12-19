# Proposal

## Why

The Connections screen only learns about server-side connection changes by polling: a manual
refresh or a five-second automatic refresh. Polling delays visibility of new and closed
connections, keeps issuing requests even when nothing changed, and cannot react instantly.
A server-pushed WebSocket channel lets the screen update pro-actively, with polling kept only
as a fallback.

## What Changes

- Add a WebSocket endpoint on the server that pushes lightweight "connections changed"
  change signals (no connection data) to subscribed browsers, scoped by the subscriber's
  authorization (administrators see all-connection changes, regular users only their own).
- Add a short-lived, single-use ticket endpoint so the browser can authenticate the WebSocket
  handshake without exposing Basic credentials in the URL (browsers cannot set an
  `Authorization` header on a WebSocket connection).
- Extend the Connections screen refresh modes from two (manual, automatic) to three:
  manual, automatic, and a new **live** mode driven by WebSocket change signals.
- Live mode becomes the default when a WebSocket connection can be established; when the
  WebSocket cannot be established or fails, the screen falls back to manual mode and the
  live option is disabled.
- Pause live updates while the Connections screen is inactive (tab not shown), while the user
  interacts with grid controls (menus, filter editing, sorting, paging), and coalesce
  bursts of change signals into a reasonable refresh frequency.
- Keep the design extensible so History and Users screens can adopt the same change-signal
  channel later without rework.

## Capabilities

### New Capabilities

- `live-connection-updates`: Server-pushed WebSocket change signals for active connections,
  including ticket-based handshake authentication, role-scoped fan-out, and the client-side
  live refresh mode (default-on when available, manual fallback, pause conditions, and
  coalescing).

### Modified Capabilities

- `active-connections`: The "Refresh and close actions remain page-aware" requirement changes
  from two refresh modes (manual, five-second automatic) to three (manual, automatic, live),
  with live as the default when the WebSocket is available and manual as the fallback when it
  is not.

## Impact

- **Server (`soht2-server`)**: new WebSocket dependency
  (`spring-boot-starter-websocket`), WebSocket handler + configuration, ticket issue/consume
  service (Caffeine-backed, single-use, short TTL), change-signal fan-out hooked into the
  existing connection lifecycle points in `Soht2Service` (`open`, close/post-close,
  abandoned-connection cleanup), and Spring Security wiring for the ticket endpoint and the
  WebSocket handshake.
- **UI (`soht2-ui`)**: `ConnectionsTable` refresh-mode state machine (manual/automatic/live),
  WebSocket client with reconnect and fallback handling, change-signal coalescing and pause
  conditions, header-menu updates. New API client functions for the ticket endpoint.
- **Docs**: README config reference if server-side tunables are added (ticket TTL, WebSocket
  path); `doc/tips-*.md` only if behavior warrants.
- **Out of scope**: pushing connection data over the WebSocket (signals only), live updates
  for History and Users screens (design for extensibility, but not implemented now),
  changes to the polling endpoints, and any change to tunnel transport behavior.

## Assumptions

- The WebSocket runs on the same origin as the UI/server (no separate host), so the ticket
  handshake is same-origin and CSRF-exempt handling follows the existing pattern for
  non-browser clients only where required.
- Change signals carry no sensitive data; they only indicate that the authorized connection
  set changed for the subscriber's scope.
- A single WebSocket connection per browser tab is sufficient; no multi-tab multiplexing is
  required.