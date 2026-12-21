# Proposal

## Why

Clients now tunnel connections with three transports (`simple`, `duplex`, `stream`), and a single
connection may fall back from one to another, but neither the Connections nor the History screen
shows which transport a connection actually used. Administrators cannot see how clients behave
behind proxies or confirm that an upgrade or fallback happened. The server also cannot tell `simple`
from `duplex` today, because both bind a connection as plain HTTP.

## What Changes

- The server records the transport each connection actually uses. It sets the transport once, from
  the first data request or the first attached stream WebSocket: `simple` for an exchange request,
  `duplex` for an upload or download request, and `stream` for a stream WebSocket. A connection with
  no data yet has no transport.
- The connection record returned by the connection APIs (active list, deprecated full list, History,
  open response) gains an optional `transport` field with values `simple`, `duplex`, or `stream`.
  This is an additive field; existing consumers are unaffected.
- The active-connections query (`GET /api/connection/active`) supports `transport` as a sort field
  and as a filter field (text semantics, including `isAnyOf`).
- History records persist the transport. A database migration adds a nullable column, so history
  rows created before this change have no transport. The History query supports sorting by
  `transport` and a new repeatable filter parameter for transport values.
- When a connection's transport becomes known, the server emits a live change signal, so the
  Connections screen updates even if no bytes have moved yet.
- Both the Connections and History screens show a new **Mode** column. It is sortable and can be
  filtered by one or more transport values. A connection with no transport shows a placeholder.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `active-connections`: connection records expose their transport, and the active list sorts and
  filters by it.
- `connection-history`: history records persist the transport, and the History query and screen
  sort and filter by it.
- `live-connection-updates`: binding a connection to its transport emits a change signal.

## Impact

- **Common DTO**: `Soht2Connection` (`soht2-common`) gains a nullable `transport`. The client uses
  this record too; the client's JSON mapping ignores unknown fields, so old clients still work with
  a newer server.
- **Server**: `ServerConnection` / `Soht2Service` (record the transport on the first exchange,
  upload, download, or stream attach), `Soht2StreamService` / `StreamWebSocketHandler` (stream
  attach), `ActiveSorting`, `HistoryEntity`, `HistorySorting`, `HistoryEntityRepository`,
  `Soht2HistoryService`, `ConnectionController` (new History filter parameter and OpenAPI docs),
  `ConnectionChangeNotifier` usage, and the new Flyway migration `V4__Transport.sql`.
- **UI**: `src/api/soht2Api.ts` (DTO, sort columns, History filter), `ConnectionsTable.tsx`, and
  `HistoryTable.tsx` (new Mode column with value-list filter).
- **Docs**: `doc/tips-server.md` (active-list sort/filter fields, History parameters) and the root
  `README.md` if it lists connection fields.
- **Assumptions**: The first data request or attached WebSocket determines the transport, and it
  does not change afterwards (simple and duplex requests do not mix in practice). A stream upgrade
  that fails without attaching a WebSocket does not set the transport. Clients keep the transport
  they negotiated and need no changes.
- **Out of scope**: Clients declaring their intended transport, recording fallback history (for
  example, "stream then duplex"), per-transport statistics, and backfilling transport for old
  History rows.
