# Architecture

kenwork mirrors [SwiftyNetwork](https://github.com/maniramezan/SwiftyNetwork)'s design in
idiomatic Kotlin. "Parity" means the two libraries expose the same concepts — not a shared
binary. The established endpoint/auth/cache/repository stack targets Android and the desktop JVM
on Ktor + OkHttp.
The separate `:network-core` module shares a small Ktor client policy across Android, JVM/Desktop,
and iOS. Swift applications can keep using SwiftyNetwork; kenwork does not contain Swift APIs.

## Layering

```
Consumer code
      │
      ▼
Repository  (GenericRepository)            ← :repository
      │            coordinates
      ├──────────────┬───────────────┐
      ▼              ▼               ▼
NetworkClient   Cache / LayeredCache LocalDataSource
 (:network)        (:cache)          (:repository)
      │
      ▼
Ktor HttpClient → OkHttp engine (interceptors, disk cache, CertificatePinner)
```

- `:network` has no dependency on `:cache` or `:repository`.
- `:cache` is independent.
- `:repository` depends on both.
- `:mutations` depends on `:network` and accepts a caller-owned coroutine scope and persistence store.
- `:testing` supplies test doubles over `:network`.
- `:samples` (not published) wires every module into a small feature; its tests keep the samples
  compiling and correct.
- `:network-core` is independent of this stack. It configures JSON and redirect policy on a
  consumer-supplied Ktor engine; it does not implement endpoint, OAuth, cache, or repository APIs.

### Inside `:network`

`NetworkClient` only orchestrates (client lifecycle, the retry loop, the 401 loop, and request
building). Its collaborators are internal and unit-tested on their own:

| File | Responsibility |
|---|---|
| `HttpClientFactory.kt` | Builds the Ktor client: explicit engine, or OkHttp with interceptors, disk cache, and pinning |
| `ResponseHandling.kt` | 2xx validation, `Retry-After` parsing, body decoding (`Unit`/`EmptyResponse` skip the decoder), exception → `NetworkError` mapping |
| `HttpStatus.kt` | Status constants and the single "is this failure transient?" rule shared by `DefaultRetryPolicy` and telemetry |
| `NetworkTelemetry.kt` | `NetworkEvent` construction and low-cardinality `endpointId`s |

`:repository` splits the same way: `Repository.kt` holds the interface, `GenericRepository.kt` the
default implementation. In `:mutations`, `MutationQueue` is the public API, while `KeyWorker.kt`
holds the per-key coalescing and retry state machine.

## Concurrency model

Everything is `suspend`-based; there are no callbacks. Swift Concurrency constructs map to Kotlin
coroutines as follows:

| SwiftyNetwork (Swift) | kenwork (Kotlin) |
|---|---|
| `actor` (isolated mutable state) | `Mutex` guarding the state (`InMemoryCache`, `OAuthAuthorizationProvider`, `NetworkClient`) |
| `async`/`await` | `suspend` functions |
| `Task<Bool, Never>` (coalesced refresh) | `Deferred<Boolean>` stored under a `Mutex` |
| `AsyncStream<T>` | `StateFlow<T>` (`NetworkMonitor.updates`); `SharedFlow<CacheChange>` (`Cache.changes`) |
| `Task.sleep` | `delay` |
| `Sendable` | immutable data classes / `Mutex`-guarded state |

### Coalesced repository loads (single-flight)

`GenericRepository` deduplicates concurrent cache-miss loads for the same `CacheKey`: the first
caller starts a single `Deferred` on the repository's scope, registered under a `Mutex`; the rest
await it. One network request serves the whole burst — the same pattern as the auth refresh above.
Pass your own `CoroutineScope` to tie those loads to a lifecycle you own (otherwise an internal
`SupervisorJob` is created and `close()` cancels it). A load reports its failure as a `Result`
rather than throwing, so the failure reaches only the callers awaiting it and never cancels a
caller-supplied scope. When the loading scope is cancelled under a caller that is still active,
that caller gets an `IllegalStateException`, never a stray `CancellationException`.

### Cache tiers

`InMemoryCache` (volatile, LRU) and `FileSystemCache` (durable `PersistentCache`, one file per key,
size-bounded LRU by file mtime with an in-memory running total so only over-limit writes rescan)
both implement `TimestampedCache`, so `LayeredCache(memory, disk)` reads through memory → disk and
promotes a disk hit into memory **without losing its age**. `FileSystemCache` keeps `:cache` free of
a serialization dependency by taking caller-supplied `encode`/`decode` lambdas (e.g. wrap
`kotlinx.serialization`), runs file I/O on an injectable context, and reads a corrupt file back as
`null` rather than throwing. `LayeredCache.setValue` writes the persistent layer **before** memory,
so a failed durable write (disk full, IO error) can't leave memory holding a value the disk layer
never actually persisted. Its lock is striped by key: operations on one key stay serialized across
both tiers, while a slow disk read for one key does not block memory hits for other keys.

### Atomic cache reads

`Cache.entry(key)` / `LocalDataSource.entry(key)` return value **and** timestamp under a single lock
so a freshness check can't observe a value and a timestamp written by two different operations. The
default composes `value`/`timestamp` (non-atomic); `InMemoryCache`, `LayeredCache`, and
`FileSystemCache` override it.

### Reactive data layer

Beyond `NetworkMonitor`, the data layer is observable: `Cache.changes()` /
`LocalDataSource.changes()` emit a `CacheChange` (`Updated`/`Removed`/`Cleared`) on every mutation
(read-time LRU promotion does **not** emit). `Repository.stream(endpoint, key, policy)` subscribes
to `changes()` *before* running its initial `fetch` (so a mutation landing in between isn't
missed), then re-reads the observed key on every local notification (`distinctUntilChanged`),
giving an offline-first single-source-of-truth stream for UIs. Notifications are conflated before
reading so a write burst does not cause a read per event. Key filtering would miss dropped updates
and evictions caused by writes to other keys, so all notifications invalidate the read. If a
change is emitted while the initial `fetch` is still running, the fetch result is dropped: the
change was read after it landed, so it is at least as fresh, and emitting the fetch result after it
could leave a stale value as the stream's latest emission. If the initial `fetch` fails, the flow
fails with that error.

## Resilience: retry policy

Retry is governed by a pluggable `RetryPolicy` (`config.retryPolicy`): after each failed attempt
`NetworkClient` asks it for the next delay, or `null` to give up. The default `DefaultRetryPolicy`
retries `Timeout`, `NoInternetConnection`, `429`, and `5xx` up to `maxRetries` (default 2) with
exponential backoff + full jitter, and **honors a `Retry-After` header** (delta-seconds or HTTP
date) over the computed backoff when present. Only **idempotent** methods are retried unless
`retryNonIdempotent` is set, so a `POST`/`PATCH` is never transparently replayed by default. Supply
your own `RetryPolicy` for custom logic, or `RetryPolicy.None` to disable. This is distinct from the
`401` refresh-and-retry path above.

Each attempt emits a `NetworkEvent` carrying its 0-based `attempt` index (one per failed attempt,
then a final success/failure event), so telemetry can observe retry behavior.

**Reachability-aware retry.** When a `reachabilityGate` is configured (e.g.
`networkMonitor.asReachabilityGate()`), the client waits up to `reachabilityWaitMillis` for
connectivity *before* each retry's backoff — so retries park while offline instead of burning
attempts, then resume promptly when the network returns. `ReachabilityGate` is a one-method
interface, so `NetworkClient` stays decoupled from any concrete connectivity source (and testable
without one). `NetworkMonitor.awaitReachable()` exposes the same wait standalone.

`MutationQueue` owns transient retries and suppresses the client's policy with `withRetryPolicy`.
It opts into waiting on the client's configured gate before each queue attempt, retaining the
client's time bound without multiplying retry counts. Queue admission, restoration, and
cancellation serialize persistence under the workers mutex; cancellation removes stored records
for the key even when no worker has been restored yet.

`updateConfiguration` reference-counts the active `HttpClient`, so a config swap never closes a
client out from under an in-flight request; the superseded client closes once its last request
drains.

### Coalesced auth refresh

`OAuthAuthorizationProvider` is the choke point. When several requests `401` concurrently, the
first acquires the mutex and starts a single refresh `Deferred`; the rest observe the in-flight
`Deferred` and await the same result. `refreshTokenHandler` therefore runs **once** per burst.
This mirrors SwiftyNetwork's in-flight `Task` and ExampleApp's Firebase sign-in mutex.

`NetworkClient` refreshes through `refreshAuthorization(rejected)`, passing the exact credential the
server rejected, like SwiftyNetwork's `refreshAuthorization(rejecting:)`. Its default calls
`refreshAuthorizationIfNeeded()`, so a provider that doesn't override it keeps its behavior. The
built-in OAuth provider overrides it and compares the rejected token with its current token under
that mutex. A late rejection of an already-replaced token reuses the new credential without
starting another refresh; it still joins a refresh that is currently in flight. A custom provider
can do the same, or refuse a credential it knows can never work again.

### Authorization the provider cannot supply

A provider that has no usable credential throws from `currentAuthorization()`. `NetworkClient` then
fails the request with `NetworkError.AuthorizationUnavailable` carrying that error, without sending
it, and lets a `CancellationException` through unchanged. `AuthorizationType.None` stays reserved for
requests that need no credential. Before this, a provider that returned `None` because it had nothing
to send let the request go out anonymously, so the server saw a signed-out caller instead of the
client reporting the real problem.

### 401 refresh-and-retry

`NetworkClient` resolves authorization (endpoint-level first, else the provider), sends the
request, and on `401` calls `refreshAuthorization(rejected)`, waits `retryDelayMillis`, and retries
up to `maxAuthRefreshAttempts` (default 1). If refresh fails it throws
`NetworkError.AuthorizationRefreshFailed`.

Before that, for every `401` or `403` to a request carrying a credential the provider supplied, it
suspends on `onAuthorizationRejected` with an `AuthorizationRejection`: the credential it sent, the
status, the headers and the body, read before the client drains it. This runs before the attempts
check, so the provider also sees the last rejection, and a `403`, which is never refreshed. A request
with no credential is not reported, and while the hook runs for a credential, the client does not
report that credential again (a sign-out the hook awaits, or a concurrent rejection); those still go
through the refresh flow. A request cancelled meanwhile is not refreshed; any exception from the hook,
including a cancellation of the provider's own, is logged and ignored.

## Platform boundaries and shared code

The OkHttp engine lets kenwork reuse a mature ecosystem directly: `Interceptor`s (e.g. an APITrace
recorder), the 304-aware disk `Cache`, and `CertificatePinner` for pinning. Those integrations remain
in `:network`. `:network`, `:cache`, `:repository`, `:mutations`, and `:testing` are KMP modules
with Android and JVM targets that share `commonMain`. Because both targets are JVM-based,
`commonMain` uses JDK APIs (`java.io.File`, `MessageDigest`) directly; only Android SDK code
(`NetworkMonitor`, `AndroidLogSink`) lives in `androidMain`, and `KenworkLogger`'s default sink is
an internal `expect`/`actual`. `:network-core` provides a smaller KMP surface, including iOS, with
no fixed engine dependency.
Moving more behavior into shared code requires an explicit contract for platform-specific
connectivity, persistence, TLS, and lifecycle management. See [platforms.md](docs/platforms.md)
for the current boundary and guidance for extending it without duplicating public APIs.

## Zero dependency injection

Like SwiftyNetwork (plain initializers + a `Configuration`), kenwork ships **no DI framework
dependency**. Consumers construct objects directly or wire them with their own DI (Hilt/Koin).
`NetworkClient.shared` offers a process-wide default.

## Testing

`MockEngine` (via the `:testing` module) drives `NetworkClient` with no sockets. Shared code is tested
in `jvmTest`; Android host tests (`androidHostTest`, under Robolectric) cover `NetworkMonitor` and
`AndroidLogSink`. The build enforces a JaCoCo line-coverage gate on `jvmTest` for `:network`,
`:cache`, `:repository`, and `:mutations`, so `androidMain`-only code is outside it, as is the KMP
core. ABI dumps are checked per target (`api/android`, `api/jvm`).
Unit tests run on a Java 21 toolchain (Robolectric + compileSdk 37 require it).

The `:testing` module ships doubles for consumers: `mockNetworkClient` (a `NetworkClient` over
`MockEngine`, with `retryPolicy` / `reachabilityGate` / observability hooks), `jsonResponse`,
`FakeApiClient` (a scriptable `NetworkDataSource` for testing repositories, mutation queues, and
ViewModels without HTTP), `RecordingNetworkEventListener`, `FakeAuthorizationProvider`,
`FakeReachabilityGate` (a controllable `ReachabilityGate`), `RecordingRetryPolicy` (records retry
decisions while delegating), and `RecordingLogSink` / `withRecordedLogs` (captures `KenworkLogger`
output, restoring the previous logger afterwards).
