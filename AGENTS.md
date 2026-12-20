# AGENTS.md

SOHT2 — Socket Over HTTP Tunnel 2. Java-based service that tunnels socket connections over HTTP so a
client can reach remote hosts (e.g. internal services) without direct exposure.

## Modules (Gradle multi-module, group `net.soht2`)

- `soht2-common` — shared library: DTOs, compression, utilities (used by client and server).
- `soht2-server` — Spring Boot 4.1 server: receives tunnel requests, forwards them to remote hosts.
  Uses Spring Security, Data JPA + H2 (file DB), Flyway, Caffeine cache, springdoc OpenAPI,
  Thymeleaf, and Spring WebSocket (connection change signals). Defaults:
  `src/main/resources/application.yaml`; release/runtime overrides are typically provided via
  external `application-server.yaml` next to the JAR (see root `README.md`). Only the actuator
  `health` endpoint is exposed anonymously; other actuator endpoints require `ADMIN`. CORS is
  disabled unless `soht2.server.cors.allowed-origins` lists the origin; the same origin list also
  governs the WebSocket handshake origin.
- `soht2-client` — Spring Boot 4.1 client: opens local ports, tunnels through the server over HTTP.
  Defaults: `src/main/resources/application.yaml`; release/runtime overrides are typically provided
  via external `application-client.yaml` next to the JAR (see root `README.md`). The default
  `duplex` transport uses separate upload/download HTTP lanes; `simple` remains available for
  proxies that cannot hold long-lived requests, and the client falls back to it when the open response
  does not list duplex in `X-SOHT2-Transports` (older servers and pre-stream clients therefore end
  up on simple; upgrade them together). The opt-in `stream` transport carries a session over one WebSocket
  (`/api/connection/{id}/stream`) and falls back to duplex/simple on the same connection when the
  server does not advertise it in `X-SOHT2-Transports` or the upgrade fails.
  Apache HttpClient 5 is the HTTP transport for REST calls, customized in `config/HttpClientConfig`
  for every mode (direct, proxy, SSL verification disabled). The JDK `java.net.http` client
  (`config/WebSocketClientConfig`) is used only for stream WebSockets; it sets JVM-wide system
  properties for Basic proxy tunneling auth and disabled hostname verification before the first
  `java.net.http` use, so its test runs in the separate `jdkHttpClientTest` Gradle task (part of
  `check`). The app writes a PID file (`spring.pid.file`, default `./soht2-client.pid`).
- `soht2-ui` — React 19 + TypeScript 5 (Vite) admin UI with MUI and react-router. `npm run build`
  also deploys: copies `dist/` to `soht2-server/src/main/resources/public/` and moves `index.html`
  to `soht2-server/src/main/resources/templates/index.html` (served by Thymeleaf server); these
  generated deployment paths are gitignored. `npm run clean` removes both `dist/` and deployed
  server assets, while `npm run deploy` recreates the deployed assets. Gradle wires `server build`
  after `ui build` (root `build.gradle`). The Thymeleaf `index.html` template
  injects `window.__CONTEXT_PATH__` and `window.__SWAGGER_URL__`
  (set by `IndexController`), which the UI reads for its router basename and API base URL;
  `IndexController` also serves the SPA fallback routes (`/`, `/login`, `/admin`, `/user`).

## Stack & versions

- Java 21 (Gradle toolchain), Gradle wrapper 9.9.4, Spring Boot 4.1.2, Lombok, vavr; Node ≥ 20 /
  npm (CI uses Node 23).
- Code style: Spotless for Java (`./gradlew spotlessCheck|spotlessApply`); ESLint + Prettier for the
  UI (`npm run lint|format`). Every Java file must start with the Spotless-enforced header
  `/* SOHT2 © Licensed under MIT $YEAR. */` (UI TS/TSX files use
  `/* SOHT2 © Licensed under MIT 2025. */`);
  `spotlessCheck` fails if it is missing.

## Build & run

- `./gradlew build` — builds all modules (UI builds before server; runs tests).
- Run server: `./gradlew :soht2-server:bootRun` (for release-style config, place
  `application-server.yaml` next to the runnable JAR; defaults live in
  `soht2-server/src/main/resources/application.yaml`).
- Run client: `./gradlew :soht2-client:bootRun` (for release-style config, place
  `application-client.yaml` next to the runnable JAR; defaults live in
  `soht2-client/src/main/resources/application.yaml`, and at least one `connections` entry is
  required).
- UI dev: `cd soht2-ui && npm install && npm run dev`.
- UI checks/tools: `npm run lint`, `npm run format`, and `npm run preview`; there is no UI test
  script. Gradle UI builds run `npm install && npm run build`, and `npm run clean` also removes the
  generated server-side UI assets.
- Tests: `./gradlew test` (per-module: `./gradlew :soht2-server:test`).
- By default, server has no context path, so API is at `/api/...`, UI at `/`, and Swagger UI at
  `/swagger-ui` (if a context path is set via config, these are prefixed accordingly).
- Duplex sessions use up to two concurrent HTTP requests per connection. Keep
  `soht2.client.max-http-connections` (default `100`) at least twice the expected concurrent
  sessions, and keep `spring.http.clients.read-timeout` longer than
  `soht2.server.download-hold-timeout` (default `PT25S`); reverse proxies must also allow the
  held download request to last that long. Simple sessions use one in-flight exchange each; when
  idle, the client's local-read wait is `soht2.client.socket-read-timeout` plus the current
  `soht2.client.poll` backoff (a 1 ms probe is used while actively draining).
- API testing: `requests.http` (IntelliJ HTTP client) at the root, with vars in the gitignored
  `http-client.private.env.json`.
- Client launcher: `doc/soht2-client` bash script (`start|stop|restart|status|log`) for running the
  client as a background service (see `doc/tips-client.md`).
- CI: `.github/workflows/gradle-publish.yml` builds and publishes to GitHub Packages on release.

## Conventions

- The project version lives in the root `VERSION` file (single source of truth). It is consumed by
  Gradle (sets the version for all subprojects), the server's OpenAPI info (baked into
  `version.properties` at build time), and the UI build (syncs `package.json` before `npm install`,
  which regenerates `package-lock.json`). To bump the version, edit only `VERSION` and rebuild.
- Server/client config properties are namespaced `soht2.server.*` / `soht2.client.*`; keep
  `@ConfigurationProperties` classes in sync with `README.md` config examples for
  `application-server.yaml` / `application-client.yaml`.
- Client startup validation in `Soht2ClientProperties.afterPropertiesSet()` requires the server URL,
  username, password, and at least one connection; it also resolves each local bind host, rejects
  negative compression minimum sizes and nonpositive `max-http-connections`, and rejects negative
  idle-disconnect timeouts. `disable-ssl-verification` is for development/testing only, and proxy
  authentication is Basic-only.
- API auth is HTTP Basic; roles are `USER` and `ADMIN` (see `SecurityConfig`,
  `UserEntity.ROLE_ADMIN`). Browser requests use CSRF protection; tunnel requests must preserve
  `X-SOHT2-Client: soht2-client` so the server can distinguish the client transport.
- Active connections are queried by the UI through `GET /api/connection/active`, which returns a
  page envelope and supports `pg`, `sz`, one `sort`, and one filter using `filterField`,
  `filterOperator`, and repeated `filterValue`; administrators see all connections and other users
  see only their own. The older unbounded `GET /api/connection` remains deprecated but supported for
  compatibility. See `ConnectionController.listActive` and `doc/tips-server.md` for the supported
  fields/operators and response shape.
- The Connections UI can refresh live over WebSocket: the browser requests a short-lived,
  single-use ticket from `POST /api/ws-ticket` (`soht2.server.ws-ticket-ttl`, default `PT30S`)
  and opens `/ws/connections?ticket=...`. Signals are scoped to the subscriber's role (admins see
  all changes, other users only their own) and carry no connection data. Server side:
  `WebSocketConfig`, `WsTicketHandshakeInterceptor`, `WsTicketService`,
  `ConnectionChangeNotifier`; UI side: `src/hooks/useWebSocket.ts`. See
  `openspec/specs/live-connection-updates/` and `doc/tips-server.md`; reverse proxies in front of
  the server must allow WebSocket upgrades.
- Duplex protocol constants (header names `X-SOHT2-Transports` / `X-SOHT2-Seq` / `X-SOHT2-EOS`,
  `upload`/`download` path suffixes, `TransportType` enum) live in
  `soht2-common/src/main/java/net/soht2/common/dto/Soht2Protocol.java`; both sides import them, so
  change them there, never as string literals.
- Stream transport: frames are encoded by `StreamMessage` (`soht2-common`, DATA /
  DATA_COMPRESSED / WINDOW with credit-based flow control). Server side: `StreamHandshakeInterceptor`,
  `StreamWebSocketHandler`, `Soht2StreamService`, server `StreamSession`; client side:
  `Soht2Client.stream`, client `StreamSession`, wired in `ConnectionService.serve`. Covered by
  `StreamTransportTest` (server) and `StreamSessionTest` (client, against `StreamServerStub`). Client
  tests run with `-Djdk.tracePinnedThreads=full`, which can hang the JVM when virtual threads pin, so
  test stubs use platform threads. See `openspec/changes/add-stream-transport/` (or
  `openspec/specs/` after archive), `doc/tips-client.md`, and `doc/tips-server.md`.
- Simple transport terminal states (`Soht2Service.exchange`, client `ConnectionService`): final
  target bytes are returned before EOF; target EOF or target I/O failure closes the connection and
  answers HTTP 410 (`gone`), while an ordinary target read timeout returns an empty 200. The client
  closes its local socket before the cleanup DELETE and never retries/replays a failed exchange.
  Covered by `SimpleTransportTest` in both `soht2-server` and `soht2-client`.
- Server-side HTTP errors are raised through `ExceptionHelper` factory methods (e.g. `gone`,
  `conflict`, `contentTooLarge`) so responses stay consistent; connection history is persisted
  best-effort off the close path via the async `Soht2HistoryWriter` (bounded queue, drops records
  with a warning when full).
- UI code follows a fixed layout: typed API client and DTOs in `src/api/soht2Api.ts`,
  cross-component notifications as custom events in `src/api/appEvents.ts`, shared hooks in
  `src/hooks/`, lazy-loaded pages in `src/pages/`, MUI components in `src/components/` and
  `src/controls/`.
- The server enables virtual threads because duplex downloads may be held while waiting for remote
  data (`soht2-server/src/main/resources/application.yaml`).
- Non-trivial changes follow the OpenSpec workflow configured in `openspec/config.yaml`: plan with
  `/opsx-propose` or `/opsx-update`, implement with `/opsx-apply`, and archive with
  `/opsx-archive` (plus `/opsx-explore` and `/opsx-sync` for exploration and spec syncing). The
  corresponding skills live in `.agents/skills/`; use the repository's `openspec` CLI to inspect
  changes (`openspec list --json`, `openspec status --change "<name>" --json`) and validate specs
  (`openspec validate --specs`). Approved changes include
  `proposal.md`, `specs/`, `tasks.md`, and `design.md` when architectural decisions are needed;
  implementation follows `tasks.md` in order. Completed changes move to `openspec/changes/archive/`
  and their capabilities are reflected in `openspec/specs/` (e.g. `tunnel-transport`,
  `csrf-protection`, `connection-history`, `live-connection-updates`).
- README docs: root README for config reference; `doc/tips-server.md`, `doc/tips-client.md` for
  tips.
- Change admin password right after first server start; never commit H2 DB files (`soht2.mv.db`,
  `soht2.trace.db`).
- Do not put secrets in code; placeholders like `${SOHT2_USR}` / env vars are the convention.
