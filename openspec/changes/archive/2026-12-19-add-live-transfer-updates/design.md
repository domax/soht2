# Design

## Context

See `proposal.md` for motivation and the delta spec for behavioral requirements.

- `Soht2Service.open` and `postCloseAction` currently call
  `ConnectionChangeNotifier.notifyConnectionsChanged`. The notifier sends the existing
  `WsSignal.connectionsChanged()` payload to owner/admin subscribers.
- `ServerConnection` owns atomic byte counters. Simple exchange, duplex upload/download, and
  stream transfer already increment these same counters. `listActive` samples them without
  taking socket locks; transfer notifications can use the same source.
- `functions.ts:formatBytes` uses JavaScript numbers, base 1024 logarithmic unit selection,
  `toFixed(2)`, and numeric conversion to remove trailing zeros. Table columns use its defaults.
- `Soht2ServerConfig` binds duration settings, validates them with `Assert`, and enables Spring
  scheduling. `Soht2Service` already has a scheduled abandoned-connection check.
- `ConnectionsTable` calls a resetting 750 ms `useTimeout` debounce on every WebSocket signal.
  Continuous signals can prevent its callback from running. That callback also drops a refresh
  while loading or interacting with controls, even though `load` already supports one follow-up
  for an identical in-flight query.
- There is a pre-existing spec/implementation mismatch unrelated to counter signaling:
  `TabPanel` unmounts inactive children, so switching tabs closes the table-owned WebSocket,
  despite the main spec saying pausing keeps it open. Do not silently claim that invariant is
  implemented or redesign tab/socket ownership here. Preserve remount's initial reload and
  verify the new timer cleans up on unmount; broader tab lifecycle work remains out of scope.
- `ConnectionChangeNotifier.send` writes synchronously under `synchronized (session)` on the
  caller's thread, so today a slow browser can stall the open request or close path. Spring
  Boot's default task scheduler has one thread, shared with the abandoned-connection check.

## Goals / Non-Goals

**Goals:** Keep per-connection state bounded, compare actual displayed values, retain a trailing
update without another byte arriving, and ensure sustained signals produce bounded UI reloads.

**Non-Goals:** No per-chunk formatting, callbacks, timers, new field writes, or WebSocket sends
in transport I/O; transports keep updating only the existing atomic byte counters.
No subscriber-specific baselines, acknowledgements, durable events, generic scheduler framework,
or changes to unrelated debounce consumers.

## Decisions

### 1. Sample active connections on a dedicated fixed-delay thread

Add a small sampler component owning a single-thread `ScheduledExecutorService` (daemon,
named thread) that runs with a fixed delay equal to
`soht2.server.live-transfer-update-interval`. Do not use `@Scheduled`: Spring's shared
one-thread scheduler would couple sampling with abandoned-connection cleanup. Each pass iterates
the existing active connection map (exposed read-only by `Soht2Service`) and samples only
open, initialized connections. Sampling continues after traffic stops without any change to the
transports' byte increments.

Fixed delay avoids catch-up bursts after a slow pass and makes passes non-overlapping. Each pass
catches and logs `RuntimeException`s, because an uncaught exception would silently cancel all
future executions. Never hold target read/write locks or a service-wide lifecycle lock while
formatting. Shut the executor down when the bean is destroyed; no per-connection executors or
queues are added.

The configured duration is a minimum spacing, not an exact deadline. Each eligible change is
reported at the next sampling pass: this can add up to one sampling interval after eligibility,
plus processing and dispatch time. Delay or loss is acceptable for these informational signals.

**Alternatives:** Per-increment checks add work to every transport operation and miss a final
burst unless coupled with timers. Per-connection trailing timers give tighter latency but
require cancellation, scheduling, and callback coordination on hot paths. `@Scheduled` on the
shared scheduler is simpler but lets a slow pass delay abandoned-connection cleanup.

### 2. Dispatch every change signal asynchronously with per-subscriber coalescing

Change `ConnectionChangeNotifier.notifyConnectionsChanged` so it never serializes or sends on
the caller's thread. It only sets a pending flag (`AtomicBoolean`) on each authorized
subscription and wakes one dedicated dispatcher thread; this is O(subscribers) with no I/O and
no locks shared with sending. The dispatcher sends the precomputed constant
`connections-changed` payload to each pending subscription after clearing its flag, so signals
raised during a send coalesce into at most one later delivery. Bounded state is one flag per
subscriber; there is no queue to overflow.

Wrap registered sessions in Spring's `ConcurrentWebSocketSessionDecorator` with a send-time
limit and buffer-size limit so a stuck browser is dropped instead of stalling the dispatcher
indefinitely; keep the existing drop-on-failure behavior and owner/admin scoping. All three
callers (open, close, sampler) use this path, so tunnel threads never wait for a browser.
Shut the dispatcher down with the bean; undelivered signals are discarded.

**Alternatives:** A bounded per-signal queue adds overflow policy without benefit, because the
payload carries no data. Using `@Async`/the shared task executor couples delivery to unrelated
work and gives no coalescing.

### 3. Keep the baseline and cooldown with the connection

Store a small notification state alongside `ServerConnection`: the two raw counters sampled at
the previous signal, their formatted strings, a monotonic timestamp, and an initialization flag.
Only the sampler thread reads or mutates it after initialization; transports never touch it.
Retain the raw baseline to bypass formatting when both raw counters are unchanged, but compare
formatted values for the actual emission decision.

Initialize the state from the opening sample and start its cooldown when the connection opens
and its opening signal is queued; opening never waits for delivery. A sampler observing an
uninitialized connection skips it, avoiding a transfer notification racing ahead of opening. Do
not reset this baseline on reads, list calls, subscriber registration, unrelated connection
signals, or suppressed comparisons.

For an eligible connection, read each atomic counter once, format that sample, and compare both
strings. If either differs, queue one change signal using the connection's current owner.
Advance both baseline values to exactly that sample, not a later reread, and start the next
cooldown when the signal is queued. Bytes arriving afterwards remain detectable next time.
Use monotonic elapsed time rather than wall-clock time for cooldowns.

Notification state must be safely published to the sampler; keep its mutation serialized and
expose a narrow sampling decision that can be exercised with explicit elapsed times in tests.
There is no need for an atomic pair of byte counters: these are observational snapshots just
like the current active-connections response.

Closing removes the connection as today. Later passes skip closed/removed instances, so state
is reclaimed with the connection and no trailing task remains to cancel. A transfer signal
already queued when close races with a sampling pass can still be delivered; it is a payload-free
invalidation, not a stale counter update, and the coalesced close signal follows. Verify that no
*later comparison* originates a signal for a closed connection.

The baseline means the last queued notification, not a delivery acknowledgement from each
browser. Signals may be coalesced or dropped; do not claim reliable delivery or add silent
catches that hide sampling failures from logs.

**Alternative:** A service-level map keyed by connection ID duplicates lifecycle bookkeeping and
requires explicit cleanup. Subscriber-specific snapshots multiply state and change the meaning
of the requested per-connection throttle.

### 4. Match the existing UI formatter rather than approximate its thresholds

Add a small, package-local server formatter used by the notification logic. Its domain is the
existing nonnegative long counters interpreted as JavaScript numbers on the UI. Match zero,
base 1024 unit selection, default two-decimal rounding, trailing-zero removal, and unit labels.
Do not change `formatBytes()` or introduce a configurable precision.

Java decimal and formatting defaults are not automatically equivalent to JavaScript:
round-trip decimal conversion can erase binary rounding details, printf-style formatting can
retain zeros or localize separators, and the browser cannot represent every long exactly.
Convert counters consistently with browser number semantics and validate Java results against
fixtures obtained from the actual TypeScript formatter. Do not substitute raw-byte deltas or a
percentage threshold for display-string equality.

Focused parity cases include zero; 1 and 1023 bytes; 1024, 1029, and 1030 bytes; 1152 bytes
(`1.13 KiB`); 1048575 (`1024 KiB`) versus 1048576 (`1 MiB`); neighboring rounding boundaries in
larger units; and values around JavaScript's safe-integer limit and the largest server counter.
Check neighboring unit boundaries as well as exact powers of 1024.

**Alternative:** Sending every counter change and comparing strings only in the browser would
not moderate the server's event stream. A generic byte-size library would add a dependency
without guaranteeing identical JavaScript semantics.

### 5. Add one validated duration property

Add `liveTransferUpdateInterval` to `Soht2ServerConfig`, default `Duration.ofSeconds(1)`, and
`live-transfer-update-interval: PT1S` to the bundled YAML and README server example. Reject null,
nonpositive, and durations shorter than one millisecond with a named configuration error.
The sampling delay and per-connection eligibility check must use the same configured duration,
without rounding a fractional-millisecond value down into an earlier notification.

This setting applies to transfer notifications only. Keep ticket TTL, lifecycle signals, and
transport timeouts independent. Runtime changes to this property are not supported.

### 6. Use a non-resetting, pending-aware live refresh window

Change only the table's live-refresh scheduling, retaining its 750 ms window. Keep one pending
invalidation and at most one timer. The first signal schedules a window; subsequent signals
mark it pending without moving the deadline. Once a reload starts, subsequent signal-driven
reloads cannot start until the next window and completion of the current same-query request.

If a window expires during menu/filter interaction or an in-flight request, retain pending work.
When the gate clears, schedule the pending work against the same minimum-spacing rule; no new
WebSocket signal is necessary. Consume pending work only when starting a reload with
`queryRef.current`. Signals arriving during that reload create a single later invalidation.

Integrate with `load`'s current deduplication/generation handling rather than starting a second
request path. Ensure its immediate `entry.followUp` mechanism cannot bypass live scheduling's
750 ms spacing; preserve existing manual/query-change behavior. Cancel timers and discard
live-only pending state on unmount, leaving live mode, or WebSocket failure. Remount's initial
load obtains current data. Do not modify `useTimeout` globally.

No event type changes are needed in `soht2Api.ts` or `useWebSocket.ts`. Manual/automatic modes,
error fallback, current filter/sort/page, and page correction remain unchanged.

**Alternative:** Keeping trailing debounce is inadequate because independent connections can
produce a continuous aggregate event stream even with a one-second per-connection interval.
Simply removing the loading guard without retaining pending work through pause conditions
would still lose the final signal of a burst.

## Risks / Trade-offs

- **O(active connections) scans and formatting cost** -> Skip uninitialized, closed, cooling-down,
  and raw-unchanged connections; format only eligible samples and retain bounded state.
- **Java/JavaScript formatting drift** -> Pin observable parity fixtures to the unchanged UI
  formatter, including binary rounding and large-counter boundaries.
- **Slow subscribers delay other subscribers** -> Sends run only on the dispatcher thread, never
  on tunnel or sampler threads; decorator send-time/buffer limits drop stuck sessions.
- **Sampler or dispatcher thread stops silently** -> Catch and log per-pass/per-send failures so
  executions continue; cover a failing pass and a failing send in tests.
- **Open/close vs transfer signal ordering** -> Not guaranteed and not needed: every signal is the
  same payload-free invalidation, and the UI always reloads current state.
- **Lifecycle signals are now asynchronous** -> Browsers may see open/close a few milliseconds
  later than before; accepted in exchange for never blocking open or close on a browser.
- **Concurrent traffic/open/close** -> Safely publish initial state, use monotonic timing, compare
  one sampled pair, skip closed connections, and cover interleavings with focused tests.
- **More frequent table requests** -> Use non-resetting coalescing, one retained invalidation,
  request deduplication, and current-query reads; no reload on every signal.
- **Raw counter filters can cross a threshold before display changes** -> Deliberate consequence
  of display-based signaling; existing manual/automatic refresh remains available.
- **No UI test script currently exists** -> Use existing lint/build and an explicit browser
  verification matrix for timing, slow requests, pauses, and mode changes; do not add an
  unrelated testing framework as part of this change.

## Migration Plan

Deploy the server and rebuilt UI together for transfer signaling and non-starving refresh.
The setting defaults to one second without configuration changes; no database or protocol
migration is needed. Existing UI clients understand the reused signal but retain their current
debounce limitations. Roll back both artifacts to restore lifecycle-only signals; remove the
optional interval override when rolling back configuration.
