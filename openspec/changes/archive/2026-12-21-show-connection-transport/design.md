# Design

## Context

See `proposal.md` (Why) and the deltas under `specs/` for the required behavior.

Current state:

- `ServerConnection.Binding` (`NONE` / `HTTP` / `STREAM`) guards a connection against mixing
  HTTP requests with a stream WebSocket. It merges `simple` and `duplex` into `HTTP` and is set
  before a stream upgrade succeeds (`bindStream` runs in the handshake; `unbindStream` reverts it
  when no WebSocket attaches). It cannot report the actual transport.
- HTTP data requests enter through `Soht2Service.exchange` (simple), `upload`, and `download`
  (duplex). All three call `findOpenedHttp`. The stream WebSocket is attached in
  `StreamSession.start()`, which `Soht2StreamService.start` calls. `Soht2StreamService` already
  depends on `Soht2Service`.
- Connection snapshots for the active list, the deprecated full list, and the history record are
  built in `Soht2Service` from `sc.soht2().withBytesExchanged(...)`. That code is near lines 159 and
  181, and the close path is near line 641.
- `Soht2Protocol.TransportType` (`DUPLEX`, `SIMPLE`, `STREAM`) and the wire strings
  `TRANSPORT_SIMPLE` / `TRANSPORT_DUPLEX` / `TRANSPORT_STREAM` already exist in `soht2-common`.
- The active-list query works in memory over `ActiveSorting` fields typed `TEXT` / `NUMBER` /
  `DATE`. The History query is a native SQL query in `HistoryEntityRepository`, with short
  parameter names (`un`, `id`, `ch`, `th`, `tp`, `oa`, `ob`, `ca`, `cb`).

## Goals / Non-Goals

**Goals:**

- Record one observed transport per connection, set once, without changing the existing binding
  and conflict rules.
- Reuse the existing query mechanisms: an in-memory text field for the active list, and a native
  SQL `IN` clause matching the existing `tp` pattern for History.

**Non-Goals:**

- Replacing or reshaping `Binding`. It still enforces HTTP versus stream exclusivity.
- Recording intermediate fallbacks or client-declared intent.
- Adding transport to the client's own logs or configuration.

## Decisions

### D1. A separate, set-once `transport` on `ServerConnection`

Add `AtomicReference<@Nullable TransportType> transport` and a method
`boolean recordTransport(TransportType t)`. The method uses `compareAndSet(null, t)` and returns
`true` only for the call that set the value. Keep `Binding` as it is.

- *Why:* `Binding` changes before a stream upgrade succeeds and can revert, while the spec reports
  only what actually carried data. A separate field keeps the conflict logic untouched.
- *Alternative:* split `Binding.HTTP` into `SIMPLE` and `DUPLEX`. This was rejected because it
  ties display data to concurrency control. Today `bindHttp` deliberately accepts a mix of simple
  and duplex requests.

### D2. Record the transport where data first arrives, and send the signal from `Soht2Service`

Add `Soht2Service.recordTransport(ServerConnection sc, TransportType t)`. When
`sc.recordTransport(t)` returns `true`, it calls
`connectionChangeNotifier.notifyConnectionsChanged(getOwnerUsername(sc.soht2()))`. Call sites:

- `exchange`: `SIMPLE`, after `findOpenedHttp` succeeds.
- `upload` and `download`: `DUPLEX`, after `findOpenedHttp` succeeds.
- `Soht2StreamService.start`: `STREAM`, after `streamSession.start()` attaches the WebSocket.

A request that `findOpenedHttp` rejects (gone, or conflict with a stream) does not record a
transport. A failed upgrade never reaches `start`, so the later HTTP request sets the transport,
as the fallback scenario requires.

- *Why:* every call site already has the `ServerConnection`, and the notifier lives in
  `Soht2Service`. The compare-and-set keeps the signal to one per connection even when the first
  upload and download requests race.

### D3. Wire representation is a lowercase string

`Soht2Connection` gains a nullable `String transport`, plus a `withTransport(String)` copy method.
Every existing `with*` method must carry the new field along. The values are the existing
`TRANSPORT_*` constants. Add a `TransportType.wireName()` helper, returning the matching
constant, so no code repeats the string literals. The three snapshot sites in `Soht2Service` add
`.withTransport(...)` from `sc.transport()`.

- *Why:* lowercase matches `X-SOHT2-Transports` and the UI labels. A string also lets
  `ActiveSorting.transport` be a plain `TEXT` field, with sorting, nulls-last, and text operators
  already implemented. Older readers do not fail on an unknown value.
- *Alternative:* an enum field with `@JsonValue`. This was rejected because it complicates the
  `TEXT` getter and makes the JSON contract depend on enum evolution.

### D4. History column and `tr` filter

- Migration `V4__Transport.sql` runs
  `ALTER TABLE soht2_history ADD COLUMN transport VARCHAR(16)` (nullable, no default) and creates
  the index `soht2_history_tr_idx`. Existing rows remain `NULL`.
- `HistoryEntity.transport` (nullable, not updatable) is set by `Soht2HistoryService.addHistory`
  and mapped in `toSoht2Connection`. It is included in `equals`.
- Add `HistorySorting.transport("transport")`.
- `HistoryEntityRepository` adds `Collection<String> transports` and the clause
  `AND (:#{#transports.isEmpty()} = true OR h.transport IN :transports)` to both `findAll` and
  `countAll`, mirroring `targetPorts`.
- `ConnectionController.searchHistory` adds `@RequestParam(name = "tr", required = false)
  Set<String>`, documented in OpenAPI. It normalizes the values to lowercase and maps each one
  through `TransportType`. Unknown values fail with `ExceptionHelper.badRequest`. The result goes
  to `Soht2HistoryService.searchHistory` as a new `transports` argument.
- *Alternative:* the active-list style `filterField`/`filterOperator` parameters for History.
  These were rejected because History deliberately uses its own short-parameter filter model.

### D5. UI Mode column

- `soht2Api.ts`: add `transport?: 'simple' | 'duplex' | 'stream' | null` to `Soht2Connection`,
  add `'transport'` to `ActiveSortColumn`, `ACTIVE_COLUMNS`, and `HistorySortColumn`, and add
  `tr?: string[]` to `HistoryFilters`. Serialize `tr` as repeated parameters, as `tp` is.
- `ConnectionsTable.tsx` / `HistoryTable.tsx`: add a `transport` column titled "Mode", of
  `type: 'singleSelect'`, with `valueOptions: ['simple', 'duplex', 'stream']`, a
  `valueFormatter` that shows `—` for missing values, and `filterOperators` limited to the
  singleSelect `isAnyOf` operator.
  - Connections: an `isAnyOf` item on `transport` becomes an active filter on `transport`; no new
    mapping code is needed beyond allowing the column.
  - History: `getHistoryFilters` maps the item to `tr`, and the reverse mapping restores it from
    saved settings.
- Column visibility and settings retention need no change, because new columns join the existing
  visibility model.

### D6. Documentation

`doc/tips-server.md` lists `transport` among the active-list sort and filter fields, documents the
History `tr` parameter, and adds `transport` to the response example. The README's transport
section gains one sentence saying the admin UI shows each connection's mode.

## Risks / Trade-offs

- [The first upload and download requests of a duplex session arrive concurrently] → The
  compare-and-set in D1 keeps the result deterministic (`DUPLEX` either way) and sends one signal.
- [A misbehaving client sends `simple` and then `duplex` requests] → The connection keeps the first
  transport. This is acceptable because the spec defines the first one as authoritative.
- [An older client deserializes `Soht2Connection` with the new field from a newer server] → Spring
  Boot's default JSON mapper ignores unknown properties. The client has no custom mapper (checked:
  no `ObjectMapper` configuration in `soht2-client`).
- [Live screens refresh one extra time per new connection] → The signal coalesces with the
  open-connection signal in `ConnectionChangeNotifier`, so the extra cost is negligible.
- [History sort places `NULL` rows by database default] → This is acceptable: the spec only
  requires ordering among records that have a transport.

## Migration Plan

The Flyway migration `V4__Transport.sql` adds a nullable column, so it is backward-compatible.
Rolling back the application leaves an unused column that the old entity ignores. No data backfill
is planned.
