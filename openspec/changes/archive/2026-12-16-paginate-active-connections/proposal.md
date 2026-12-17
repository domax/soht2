# Proposal

## Why

Proxy workloads can create enough simultaneous tunnels that the Connections screen's unbounded JSON response overwhelms the browser. Paginating only the rendered rows would not solve this: the server must return only the requested page, following the History screen's server-side paging pattern.

## What Changes

- Add an authenticated, paginated active-connections API with bounded page sizes, matching totals, and server-side sorting and filtering.
- Switch Connections to server-side pagination with History's default of 50 rows and page-size choices of 20, 50, and 100.
- Preserve existing columns, filter operations, visibility settings, manual/automatic refresh, and close-connection actions for both admin and regular-user screens.
- Keep the current page during refresh, recover when closures make it invalid, and prevent older responses from overwriting newer requests.
- Mark the existing unpaginated `GET /api/connection` endpoint as deprecated while retaining it for compatibility. OpenAPI and developer documentation will direct consumers to `GET /api/connection/active`; the Connections screen will no longer call the deprecated endpoint.

### Assumptions

- “As in History” means bounded server responses plus the same pagination controls, not just client-side slicing.
- Existing API consumers should not be broken by changing the list response from an array to an object; an additive endpoint is appropriate.
- Active connections form a changing, in-memory dataset. Each response describes one request-local view, not a durable snapshot across pages.
- Existing Connections sorting and filtering remain available; History's narrower filter set is not a reason to remove Connections features.

### Out of Scope

- Changes to tunnel protocols, proxy behavior, History queries, or connection lifecycle.
- Database persistence or indexing of active connections, cursor pagination, live push updates, and an absolute browser latency/memory guarantee.
- Removing the legacy list API, setting a removal date, or changing settings persistence beyond the current tab/session lifetime.

## Capabilities

### New Capabilities

- `active-connections`: Authorized browsing and management of active connections using bounded, server-paginated results and a resilient Connections table.

### Modified Capabilities

None. Existing history persistence, authentication, and tunnel-transport requirements remain unchanged.

## Impact

- Server: `ConnectionController`, `Soht2Service`, active-list query/page DTOs using the existing paging conventions, and focused controller/service tests.
- UI: `ConnectionsTable`, the typed `ConnectionApi`, and Connections settings in `AdminPage` and `UserPage`.
- API: additive `GET /api/connection/active`; existing `GET /api/connection` becomes deprecated but retains its runtime contract. History and tunnel endpoints remain unchanged and are not deprecated.
- Documentation: OpenAPI annotations, `requests.http`, and a short explanation of paginated Connections in server/UI usage documentation.
- No database migration, client-module change, or new production dependency is expected.
