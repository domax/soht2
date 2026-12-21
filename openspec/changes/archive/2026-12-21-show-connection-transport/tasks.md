# Tasks

## 1. Shared transport value

- [x] 1.1 In `soht2-common`, add `TransportType.wireName()` (returns the matching `TRANSPORT_*` constant). Add a nullable `String transport` to `Soht2Connection` (constructor, builder, and every existing `with*` copy method), plus `withTransport(String)`. Verify by extending `Soht2ConnectionTest` so `with*` methods keep `transport`, and run `./gradlew :soht2-common:test`.

## 2. Server records the observed transport

- [x] 2.1 In `ServerConnection`, add a set-once `transport` (`AtomicReference<@Nullable TransportType>`), a `transport()` getter, and `boolean recordTransport(TransportType)` (compare-and-set from `null`), leaving `Binding` unchanged (design D1). Verify with a unit test that only the first call returns `true` and the value never changes.
- [x] 2.2 Add `Soht2Service.recordTransport(ServerConnection, TransportType)`, which sends `connectionChangeNotifier.notifyConnectionsChanged(owner)` only when the value was newly set. Call it with `SIMPLE` in `exchange` and with `DUPLEX` in `upload` and `download`, each after `findOpenedHttp` succeeds (design D2). Verify in `SimpleTransportTest` (simple → `simple`) and `Soht2ServiceTest` (upload/download → `duplex`; a first `simple` stays `simple` after a later upload).
- [x] 2.3 In `Soht2StreamService.start`, call `soht2Service.recordTransport(sc, STREAM)` after `streamSession.start()`. Verify in `StreamTransportTest` that an attached stream reports `stream` and that a failed upgrade followed by duplex requests reports `duplex`.
- [x] 2.4 Add `.withTransport(...)` from `sc.transport()` at the snapshot sites in `Soht2Service`: the deprecated full list, the active-list capture, and the close/history record. Verify that a test fetching `GET /api/connection/active` and `GET /api/connection` returns `transport` for a bound connection and omits it (or returns `null`) for a new connection.
- [x] 2.5 Verify the binding signal: with a mocked `ConnectionChangeNotifier`, binding a connection triggers exactly one `notifyConnectionsChanged(owner)` and a second data request triggers none. Put the test in `Soht2ServiceTest`, or `StreamTransportTest` for the idle-stream case.

## 3. Active list sort and filter

- [x] 3.1 Add `transport(FieldType.TEXT, Soht2Connection::transport)` to `ActiveSorting`. Verify in `ActiveFilterTest`/`ActiveQueryTest` that `isAnyOf simple,stream`, `equals DUPLEX` (case-insensitive), and `isEmpty` filter correctly, and that `sort=transport:asc` orders `duplex`, `simple`, `stream`, with missing values last. Also extend `ActiveConnectionsApiTest` to accept `sort=transport` and `filterField=transport`.
- [x] 3.2 Update the `sort`/filter field list and the response example in `doc/tips-server.md` to include `transport`, and update the OpenAPI field description in `ConnectionController.listActive` if it enumerates fields. Verify by reading the rendered table and checking that Swagger UI lists `transport`.

## 4. History persistence and query

- [x] 4.1 Add `soht2-server/src/main/resources/db/migration/V4__Transport.sql` (nullable `transport VARCHAR(16)` and index `soht2_history_tr_idx`). Add the `transport` column to `HistoryEntity` (included in `equals` and mapped in `toSoht2Connection`), and set it in `Soht2HistoryService.addHistory`. Verify with `./gradlew :soht2-server:test` (Flyway migrates the test DB) and a `Soht2HistoryServiceTest` case that stores and reads back `duplex` and a `null` transport.
- [x] 4.2 Add `HistorySorting.transport("transport")`. Add the `transports` collection and an `IN` clause to `HistoryEntityRepository.findAll`/`countAll`, and pass the new argument through `Soht2HistoryService.searchHistory`. Verify in `Soht2HistoryServiceTest` that `tr` limits results and totals, that an empty set does not filter, and that sorting by `transport` works.
- [x] 4.3 Add the repeatable `tr` parameter to `ConnectionController.searchHistory`, with an OpenAPI description. Normalize values to lowercase and reject unknown values with `ExceptionHelper.badRequest`. Verify in `ConnectionControllerTest`: `tr=simple&tr=stream` is accepted, `tr=SIMPLE` matches `simple`, and `tr=udp` returns HTTP 400.
- [x] 4.4 Document the History `tr` parameter and the `transport` sort field in `doc/tips-server.md`. Verify the documented request example against the controller signature.

## 5. UI Mode column

- [x] 5.1 In `soht2-ui/src/api/soht2Api.ts`, add `transport` to `Soht2Connection`, `'transport'` to `ActiveSortColumn`/`ACTIVE_COLUMNS` and `HistorySortColumn`, and `tr?: string[]` to `HistoryFilters`, serialized as repeated parameters like `tp`. Verify with `npm run lint` and `npm run build` in `soht2-ui`.
- [x] 5.2 In `ConnectionsTable.tsx`, add a sortable "Mode" `singleSelect` column (`transport`, values `simple`/`duplex`/`stream`, `—` placeholder, `isAnyOf`-only filter). Verify with `npm run lint`/`npm run build`, then check manually against a running server that the Mode filter sends `filterField=transport&filterOperator=isAnyOf&filterValue=...` and sorting sends `sort=transport:<dir>`.
- [x] 5.3 In `HistoryTable.tsx`, add the same "Mode" column. Map its `isAnyOf` filter to `tr` in `getHistoryFilters`, and restore it in the saved-settings-to-filter-model mapping. Verify with `npm run lint`/`npm run build`, then check manually that History requests carry `tr=...` and that the filter is restored after switching tabs.

## 6. Integration check

- [x] 6.1 Run `./gradlew spotlessApply build` (includes the UI build and all module tests). Then run a server and a client with one `simple`, one `duplex`, and one `stream` connection, and confirm in the UI that Connections shows each mode live (including an idle stream). After closing them, confirm that History shows the same modes and that filtering by Mode works on both screens.
- [x] 6.2 Add one sentence to the root `README.md` transport section saying that the admin UI shows each connection's mode on the Connections and History screens. Verify that the README renders correctly.
