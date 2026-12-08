# SwiftyNetwork ↔ kenwork parity

kenwork is the Kotlin counterpart of [SwiftyNetwork](https://github.com/maniramezan/SwiftyNetwork).
This table maps each public type/behavior between the two libraries. It also serves as a checklist
for the parity tests in `:network`, `:cache`, and `:repository`.

| Concept | SwiftyNetwork (Swift) | kenwork (Kotlin) |
|---|---|---|
| HTTP methods | `HTTPMethod` | `HttpMethod` |
| Endpoint | `NetworkEndpoint` protocol | `NetworkEndpoint` interface |
| Authorization kinds | `AuthorizationType` | `AuthorizationType` (sealed) |
| Auth provider | `AuthorizationProvider` (throwing `currentAuthorization()` → `authorizationUnavailable(underlying:)`) | `AuthorizationProvider` (throwing `currentAuthorization()` → `NetworkError.AuthorizationUnavailable`) |
| Rejected credential | `AuthorizationProvider.authorizationRejected(_:)` with `AuthorizationRejection` (credential + `HTTPResponse`), every `401`/`403` incl. the last | `AuthorizationProvider.onAuthorizationRejected(rejection)` with `AuthorizationRejection` (credential, status, headers, body), every `401`/`403` incl. the last |
| Refresh after a `401` | `AuthorizationProvider.refreshAuthorization(rejecting:)`, told the rejected credential; throws when it can't refresh | `AuthorizationProvider.refreshAuthorization(rejected)`, told the rejected credential; returns `false` when it can't refresh. Its default calls `refreshAuthorizationIfNeeded()`, which kenwork keeps and SwiftyNetwork 2.0 removed |
| OAuth provider | `OAuthAuthorizationProvider` (actor) | `OAuthAuthorizationProvider` (`Mutex` + `Deferred`) |
| Client | `NetworkClient` (actor) | `NetworkClient` (`Mutex`-guarded) |
| Client config | `NetworkClientConfiguration` | `NetworkClientConfiguration` |
| Shared instance | `NetworkClient.shared` | `NetworkClient.shared` |
| Error model | `NetworkError` | `NetworkError` |
| Empty body | `EmptyResponse` | `EmptyResponse` |
| Remote source marker | `NetworkDataSource` | `NetworkDataSource` |
| Cache protocol | `Cache` / `TimestampedCache` / `PersistentCache` | same names |
| In-memory cache | `InMemoryCache` (LRU) | `InMemoryCache` (LRU) |
| Layered cache | `LayeredCache` | `LayeredCache` |
| Type erasure helper | `AnyCache` | `AnyCache` (convenience; not required in Kotlin) |
| Cache policy | `CachePolicy` | `CachePolicy` |
| Cache key | `CacheKey` | `CacheKey` |
| Local source | `LocalDataSource` / `CacheBasedLocalDataSource` | same names |
| Repository | `Repository` / `GenericRepository` | same names |
| Connectivity | `NetworkMonitor` (`NWPathMonitor`, `AsyncStream`) | `NetworkMonitor` (`ConnectivityManager`, `StateFlow`) |
| Reachability | `NetworkReachability` | `NetworkReachability` |
| TLS pinning | `SSLPinningConfiguration` | `SslPinningConfiguration` (OkHttp `CertificatePinner`) |
| Logging | `Logger` / `LogLevel` | `KenworkLogger` / `LogLevel` / `LogSink` |

## Intentional differences

- **Telemetry:** kenwork adds `NetworkEventListener`/`NetworkEvent` (ported from ExampleApp's
  network telemetry) so analytics can be wired without a DI framework. `NetworkEvent.attempt` gives
  per-attempt visibility into retries.
- **Timestamps:** kenwork uses epoch-millisecond `Long` where SwiftyNetwork uses `Date`.
- **Reified requests:** kenwork exposes `request<T>()` / `request<B, T>(body)` extensions instead of
  passing a `responseType:` argument.
- **`AnyCache`:** kept for symmetry, but Kotlin generics don't require Swift-style type erasure.

## Additions beyond parity

These leverage Kotlin/coroutines idioms and have no required SwiftyNetwork counterpart:

- **Pluggable retry:** `RetryPolicy` / `DefaultRetryPolicy` (timeouts, lost connectivity, `429`,
  `5xx`; jittered exponential backoff; honors `Retry-After`; idempotent-only by default), and
  `withRetryPolicy` / `RetryPolicyOverride` to swap the policy for a block of calls, optionally
  retaining a bounded connectivity wait before every request in an outer retry loop.
- **Reachability-aware retry:** `ReachabilityGate` + `NetworkMonitor.asReachabilityGate()` /
  `awaitReachable()` — retries park while offline and resume on reconnect.
- **Concrete persistent cache:** `FileSystemCache` (file-per-key `PersistentCache`; caller-supplied
  value codec so `:cache` carries no serialization dependency).
- **Reactive data layer:** `Cache.changes()` / `LocalDataSource.changes()` (`Flow<CacheChange>`)
  and `Repository.stream(...)` (`Flow<E>`) for offline-first, single-source-of-truth UIs.
- **Single-flight repository loads:** concurrent cache-miss `fetch`es for one key coalesce into a
  single network call.
- **Background mutations:** `:mutations` (`MutationQueue`, `MutationKey`, `MutationStatus`,
  `MutationCodec`, `MutationStore`) queues fire-and-forget writes with coalescing, retry, and
  optional persistence across process death. `MutationQueue.cancel` stops work for a key and
  `maxStatuses` bounds retained idle statuses.
- **Observability hooks:** `RequestInterceptor`, `RequestHeaderProvider`, and `StructuredLogSink`
  for tracing, context propagation, and structured logs without an OpenTelemetry dependency.
- **Error helpers:** `NetworkError.httpStatusCode` exposes the status carried by any error case.
- **KMP core:** `:network-core` (`KenworkHttpClient`) shares a JSON/redirect client policy across
  Android, JVM/Desktop, and iOS.
- **Desktop JVM:** every module except `:samples` also publishes a JVM artifact; only
  `NetworkMonitor` remains Android-only.
