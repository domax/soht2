# Design

## Context

See `proposal.md` for motivation and `specs/active-connections/spec.md` for acceptance behavior.

- `ConnectionsTable.tsx` calls `ConnectionApi.list()`, retains the entire array, uses client sorting/filtering, hides the footer, and sets the page size to the number of rows. Refresh, a five-second interval, and `ConnectionChangedEvent` all repeat that full request.
- `HistoryTable.tsx` already uses server sorting/filtering/pagination, `rowCount`, a default size of 50, and sizes `[20, 50, 100]`. Its restricted filters are not identical to Connections' existing MUI filters.
- `AdminPage.tsx` and `UserPage.tsx` preserve Connections settings in parent state across tab unmounts, but those settings do not include paging.
- `ConnectionController.list()` returns an array. `Soht2Service.list()` reads a concurrent map, scopes by current user, enriches users, and reads live byte counters. Calling this method and slicing its result would still eagerly enrich every active connection.
- The server's `Page`, `Paging`, and sorting DTOs provide History's wire conventions; `Page` and `Paging` are sealed. History queries use database fields and must not accidentally become the query implementation for live connections.
- Existing controller tests use MockMvc; server service tests use JUnit/Mockito and some real sockets. The UI has lint/build scripts but no established automated component-test runner.

## Goals / Non-Goals

**Goals:**
- Bound transferred and browser-retained rows independently of active tunnel count.
- Preserve whole-dataset sorting/filtering rather than accidentally applying controls only to a loaded page.
- Keep request metadata internally consistent while allowing normal concurrent connection churn.
- Reuse paging shapes and existing table/event patterns without changing History behavior.

**Non-Goals:**
- Constant-memory or sublinear server queries, cross-request snapshots, or new database infrastructure.
- A new reusable table framework, a UI-test framework migration, or changes to client transport.

## Decisions

### 1. Add a dedicated paginated endpoint

Use `GET /api/connection/active`; retain the runtime behavior of `GET /api/connection` but mark it deprecated. A dedicated static route avoids returning different JSON shapes from the same operation and avoids a breaking migration for unknown legacy consumers.

Set `@Operation(deprecated = true)` on the legacy controller list method only, add Java `@Deprecated` with a Javadoc `@deprecated` replacement note, and add a JSDoc `@deprecated` note to `ConnectionApi.list`. Do not deprecate the controller class, shared service helpers, or other HTTP methods on `/api/connection`. Keep the legacy return type, status codes, and authorization unchanged; no redirect, response-header change, removal date, or `forRemoval = true` is needed. Update `requests.http` and `doc/tips-server.md` to label legacy usage and explain migration from an array to the paginated `data` envelope with `pg`/`sz` and totals. Verify generated OpenAPI marks the legacy GET operation deprecated and names the replacement, while the new active-list operation remains nondeprecated.

Request contract:

| Parameter | Meaning |
| --- | --- |
| `pg` | Zero-based integer page; default 0; minimum 0 |
| `sz` | Integer size; default 50; minimum 1; maximum 1000, matching History's maximum |
| `sort` | One `field:asc` or `field:desc`; default `openedAt:desc` |
| `filterField` | Optional single field from the active sort-field allowlist |
| `filterOperator` | Operation appropriate for the selected field |
| `filterValue` | Repeated query value for multi-value operations; one value for scalar operations; omitted for empty/not-empty operations |

The current community DataGrid exposes one active filter criterion and one sort criterion. This change retains that capability, not a new multi-filter query language. No filter parameters means no filter. A partially supplied filter is invalid at the API; the UI omits incomplete input until it becomes a complete criterion. Reject repeated scalar parameters and unsupported multi-column sorting rather than silently ignoring them.

Return the existing page shape: `paging: {pageNumber, pageSize, sorting}`, `totalItems`, `totalPages`, and `data: Soht2Connection[]`. Add active-specific DTOs using the existing generic paging/sorting bases and extend sealed permits where required. Do not repurpose `HistoryPage` or admit `closedAt` into active queries. Use the established `ExceptionHelper` HTTP 400 path for query parsing failures; do not inherit reflection-parser failures that become HTTP 500.

**Alternatives rejected:** changing the array response is breaking; client-side pagination still downloads the huge payload; a query flag on the legacy route creates ambiguous response types. Returning History DTOs would couple active queries to historical/database-only fields.

### 2. Query a request-local view before enriching the selected page

Within the active service query:

1. Resolve the authenticated user using existing helpers and apply the same owner/admin scope as the legacy list.
2. Traverse the concurrent connection map and capture authorized immutable connection metadata with a single sample of each byte counter. Do not acquire socket read/write locks or wait for network I/O.
3. Apply the validated filter to those captured values, sort, compute the matching count, and slice using overflow-safe arithmetic (`long` page offset).
4. Enrich user information only for usernames on the selected page using the existing user lookup path, without changing membership or ordering of the captured result.
5. Return data and totals derived from this one captured view, including empty data for an out-of-range page.

Default order is `openedAt DESC, id ASC`. A selected field replaces the primary order; append ascending ID unless ID itself is the primary key. Comparators operate on captured values, not changing atomic counters. Specify nulls last in either direction; compare numbers numerically and text case-insensitively. ID comparisons use a single canonical string representation consistently.

Concurrent-map traversal is weakly consistent, not a globally atomic snapshot. Connections opened or closed during a query may appear in either adjacent request's view; this is acceptable. Stable data and sort values yield deterministic adjacent pages. Never promise no movement across pages while records or sort keys are changing.

**Alternatives rejected:** slicing `list()` retains full-list enrichment cost; independently traversing for totals and data produces inconsistent responses; locking the tunnel map or sockets for a browsing request risks blocking traffic.

### 3. Preserve Connections filters explicitly

Mirror the existing column operators on the server using an allowlist, not arbitrary property access or expressions. The wire field names are `id`, `username`, `clientHost`, `targetHost`, `targetPort`, `openedAt`, `bytesRead`, and `bytesWritten`.

| Field type | Operators |
| --- | --- |
| Text, including ID | `contains`, `doesNotContain`, `equals`, `doesNotEqual`, `startsWith`, `endsWith`, `isEmpty`, `isNotEmpty`, `isAnyOf` |
| Numeric | `=`, `!=`, `>`, `>=`, `<`, `<=`, `isEmpty`, `isNotEmpty`, `isAnyOf` |
| Opened date/time | `is`, `not`, `after`, `onOrAfter`, `before`, `onOrBefore`, `isEmpty`, `isNotEmpty` |

Use literal, case-insensitive text matching (no SQL wildcard translation). Represent missing text as empty as the grid currently does; preserve the grid's numeric/date empty-value semantics. `isAnyOf` uses repeated values. Numeric values must be finite and representable without truncation; counters remain long values and comparisons must not lose precision. Empty operators require no value; all other operations require appropriately typed input, with at least one member for `isAnyOf`.

The server currently returns timezone-less `LocalDateTime`; the grid interprets it as browser-local wall time. Serialize date input back to a timezone-less local value rather than blindly using UTC `toISOString()`. Match the current date-time operators' minute precision for equality and boundaries. Add focused examples around minute boundaries and differing browser/server zones to prevent an incidental date semantics change.

Retain the current filter UI and `DateTimeGridFilter`. Correct the filter value TypeScript model to represent actual grid values (including arrays and date inputs), and normalize at the API boundary with type guards. Do not keep client filtering enabled on paged rows or silently remove unsupported controls. Use the existing 700 ms debounce convention for filter requests.

**Alternative rejected:** copying History's filter parameter subset would lose negative text operations, numeric comparisons, and byte-counter filters already present in Connections.

### 4. Model the grid as one server query

Add a typed active request/page API beside the legacy `ConnectionApi.list`. Configure Connections with server pagination, sorting, and filtering; controlled pagination/filter/sort models; `rowCount`; and the History-style footer/options.

Extend `ConnectionSettings` with pagination while retaining visibility, sorting, filters, and auto-refresh. Initialize page 0/size 50 in both parent pages; absent pagination in supplied settings gets the same defaults. Preserve the existing username flattening and row actions.

Changing sort, a complete filter, or page size resets the page to 0 in the same query update, avoiding a transient fetch of the old page with new criteria. Clearing sorting selects the deterministic server default. Tab remounts restore saved settings.

Unify initial load, manual refresh, interval refresh, and connection-change reloads around the current query. Preserve existing menu/preference-panel interval pauses. After a successful response, if `pg >= totalPages`, select `max(0, totalPages - 1)` and fetch that page when totals are nonzero. For zero totals, set page 0 and empty rows without a pointless second fetch. Only the current response may correct the page.

Use a monotonically increasing request generation held in a ref so superseded or unmounted requests cannot update rows, totals, loading, or errors. Query changes supersede earlier work; repeated interval ticks for an already-running identical query should not create unbounded overlapping requests. A close/change event during an identical in-flight query must schedule a follow-up refresh rather than disappear. Keep current-query failures on `dispatchAppErrorEvent`, retaining known data/totals instead of synthesizing success.

**Alternatives rejected:** client sorting/filtering would only affect the current page; unconditional reset on refresh makes later pages unusable; copying History's loader verbatim does not handle out-of-order requests or active-list shrinkage.

### 5. Verify bounds directly

Use synthetic/mocked active connections rather than thousands of real sockets. Cover the real service query and controller JSON contract with a 10,000-record fixture: size 50 yields 50 rows and total 10,000; size 1000 yields at most 1000; size 1001 is rejected. Verify selected-page-only user enrichment and authorization before totals.

Parameterize filter and sort cases, including duplicate keys, malformed queries, empty values, array values, numeric comparisons, and minute boundaries. Test mutations during querying without asserting an impossible cross-request snapshot.

For UI verification, use lint/type-check/build and focused browser exercises with bounded API responses, delayed/reordered requests, and shrinking totals. Record evidence in the implementation handoff; do not introduce an unrelated test framework solely for this change. Verify the network contains no legacy full-list request and no all-page prefetch.

## Risks / Trade-offs

- [Server still scans and sorts matching connections] -> Browser and response size are bounded; keep snapshots lightweight and enrich only the page. Indexing/cursor work requires separate evidence and scope.
- [Deprecated legacy API remains unbounded] -> Keep it only for compatibility, expose deprecation in OpenAPI and source documentation, and direct consumers to `/active`; no fallback to the legacy API on errors.
- [Offsets shift during proxy churn] -> Use deterministic ordering, per-request counts, current-page refresh, and last-page recovery; no historical paging guarantee.
- [Filters accidentally change meaning] -> Preserve operator families and test typed values, nulls, text case, and timezone-less minute boundaries rather than reusing History's narrower filter mapping.
- [Slow requests overlap auto-refresh] -> Coalesce identical refreshes, supersede old query generations, and never let stale responses alter current state.

## Migration Plan

1. Implement and verify the additive server API, then wire the bundled UI to it.
2. Deploy server and UI together through the existing build pipeline; a separately hosted UI needs the updated server first.
3. Deprecate but preserve the legacy endpoint, publish migration guidance to `/active`, and leave existing tunnel protocols unchanged. No removal date, data migration, or settings-storage migration is required.
4. Roll back the bundled release if needed. An older UI remains compatible with the new server; a new UI against an older server shows the normal API error, never downloads the full list as a fallback.
