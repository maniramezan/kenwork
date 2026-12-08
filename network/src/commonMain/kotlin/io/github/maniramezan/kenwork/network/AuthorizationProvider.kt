package io.github.maniramezan.kenwork.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Supplies (and refreshes) the authorization applied to requests that don't carry their own.
 * Mirrors SwiftyNetwork's `AuthorizationProvider`.
 */
public interface AuthorizationProvider {
    /**
     * The authorization to attach to the next request.
     *
     * Throw when no usable authorization exists, for example when the user is signed out or a
     * token could not be minted. [NetworkClient] then fails the request with
     * [NetworkError.AuthorizationUnavailable] without sending it, except that a
     * [kotlinx.coroutines.CancellationException] propagates unchanged. Return
     * [AuthorizationType.None] only when the request needs no credential.
     */
    public suspend fun currentAuthorization(): AuthorizationType

    /**
     * Attempts to refresh the credential after a `401`. Returns `true` if a fresh credential is
     * now available (and the request should be retried), `false` otherwise.
     *
     * [NetworkClient] calls [refreshAuthorization] instead, whose default calls this.
     */
    public suspend fun refreshAuthorizationIfNeeded(): Boolean

    /**
     * Refreshes the credential after the server answered [rejected], the exact authorization a
     * request carried, with a `401`. Mirrors SwiftyNetwork's `refreshAuthorization(rejecting:)`.
     *
     * [NetworkClient] calls this, not [refreshAuthorizationIfNeeded], after
     * [onAuthorizationRejected] returns for the request. Use [rejected] to skip redundant refreshes:
     * when several requests fail with the same expired token, only the first needs to refresh, and
     * the rest can return `true` once the current credential differs from [rejected]. That matters
     * for servers that rotate refresh tokens, where a second refresh with a consumed refresh token
     * fails and signs the user out. Concurrent requests call this concurrently, so compare and
     * refresh under one lock, or two requests that failed together both refresh; and treat a
     * differing credential as a replacement only when it is usable, not a signed-out placeholder.
     *
     * It also lets a provider refuse a credential it knows can never work again, such as one whose
     * rejection ended the session. A request rejected concurrently with the same credential is not
     * reported to [onAuthorizationRejected] while that hook runs for it, and can reach this before
     * the hook has decided: a provider that must refuse such a credential should mark it before the
     * hook's first suspension point, or wait here for the hook's verdict on [rejected].
     *
     * Returns `true` if a fresh credential is now available (and the request should be retried),
     * `false` otherwise. The default calls [refreshAuthorizationIfNeeded], so a provider that
     * doesn't override this keeps its behavior.
     *
     * @param rejected the authorization the rejected request carried; [AuthorizationType.None] when
     *   the provider supplied no credential.
     */
    public suspend fun refreshAuthorization(rejected: AuthorizationType): Boolean = refreshAuthorizationIfNeeded()

    /**
     * Tells the provider that the server rejected authorization it supplied. Mirrors SwiftyNetwork's
     * `authorizationRejected(_:)`.
     *
     * [NetworkClient] calls this for every `401`, and every `403`, to a request carrying a credential
     * this provider supplied (never for [AuthorizationType.None]), and suspends until it returns, before anything else: before checking
     * [NetworkClientConfiguration.maxAuthRefreshAttempts] and before [refreshAuthorization].
     * So it also sees the last rejection, after which the client refreshes no more and fails the
     * request; and a `403`, which the client never refreshes. It is the only place that sees the
     * exact credential the server rejected together with the response, whose body the client
     * otherwise discards ([NetworkError.Unauthorized] and [NetworkError.Forbidden] carry none).
     *
     * A request sent before a refresh can be rejected after it, carrying a credential the provider
     * already replaced: compare [AuthorizationRejection.authorization] with the credential you care
     * about before acting. A provider that ends its session here should make
     * [refreshAuthorization] return `false`, so the client stops retrying.
     *
     * While this runs for a credential, the client does not report that credential again, neither
     * for a request awaited from here that carries it, such as a sign-out, nor for one rejected
     * concurrently; those still go through the refresh flow, and may reach [refreshAuthorization]
     * while this is still running. Everything else is reported: a newer
     * credential, and any rejection after this returns, including one of a request launched from here
     * in another scope. Keep the chain finite yourself: act once per credential, and once the session
     * has ended, make [refreshAuthorization] return `false`.
     *
     * This runs in the request's coroutine: when the request is cancelled, suspending work here is
     * cancelled with it, so run work that must survive the request's cancellation in a scope of your
     * own, whose requests are reported like any other. A cancelled request is then not refreshed. An
     * exception thrown from here, a cancellation of the provider's own such as a `withTimeout`
     * included, is logged and the request continues. The default does nothing.
     *
     * @param rejection the credential the request carried and the response that rejected it.
     */
    public suspend fun onAuthorizationRejected(rejection: AuthorizationRejection) {}
}

/**
 * An [AuthorizationProvider] that holds an OAuth bearer access token and refreshes it via
 * [refreshTokenHandler]. Mirrors SwiftyNetwork's `OAuthAuthorizationProvider`.
 *
 * Concurrent refreshes are **coalesced**: if several requests 401 at once, [refreshTokenHandler]
 * runs exactly once and all callers await the same result — the Kotlin analog of SwiftyNetwork's
 * in-flight refresh `Task`, and of ExampleApp's sign-in mutex choke point.
 * When a late `401` rejects a token another request has already replaced, [NetworkClient] reuses
 * the current token without refreshing it again. This check and refresh admission share the mutex.
 *
 * @param initialAccessToken the token to start with.
 * @param refreshTokenHandler mints a fresh access token, or returns `null` if refresh failed.
 */
public class OAuthAuthorizationProvider(
    initialAccessToken: String,
    private val refreshTokenHandler: suspend () -> String?,
) : AuthorizationProvider {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var accessToken: String = initialAccessToken
    private var inFlight: Deferred<Boolean>? = null

    @Volatile
    private var closed: Boolean = false

    /** The current access token. */
    public suspend fun currentAccessToken(): String = mutex.withLock { accessToken }

    override suspend fun currentAuthorization(): AuthorizationType = AuthorizationType.Bearer(mutex.withLock { accessToken })

    override suspend fun refreshAuthorizationIfNeeded(): Boolean = refresh(rejectedAccessToken = null)

    /**
     * Refreshes only if [rejected] is still the current token, joining any in-flight refresh; a
     * rejection of an already-replaced token returns `true` and the request retries with the new one.
     * A [rejected] that is not a bearer token refreshes unconditionally.
     */
    override suspend fun refreshAuthorization(rejected: AuthorizationType): Boolean =
        refresh(rejectedAccessToken = (rejected as? AuthorizationType.Bearer)?.token)

    private suspend fun refresh(rejectedAccessToken: String?): Boolean {
        val deferred =
            mutex.withLock {
                if (closed) return false
                inFlight?.let { return@withLock it }
                if (rejectedAccessToken != null && rejectedAccessToken != accessToken) return true
                scope
                    .async(start = CoroutineStart.LAZY) {
                        try {
                            performRefresh()
                        } finally {
                            withContext(NonCancellable) { mutex.withLock { inFlight = null } }
                        }
                    }.also {
                        // Publish before execution, including on an immediately completing dispatcher.
                        inFlight = it
                        it.start()
                    }
            }
        @Suppress("SwallowedException")
        return try {
            deferred.await()
        } catch (cancelled: CancellationException) {
            // Rethrow if *this caller* was cancelled; otherwise the provider was closed mid-refresh,
            // which must surface as a failed refresh rather than a stray cancellation.
            currentCoroutineContext().ensureActive()
            false
        }
    }

    private suspend fun performRefresh(): Boolean {
        val newToken = refreshTokenHandler() ?: return false
        mutex.withLock { accessToken = newToken }
        return true
    }

    /**
     * Cancels the internal coroutine scope used to coalesce refreshes. Call when the provider is
     * discarded (e.g. on sign-out): any in-flight refresh is cancelled, and it and every subsequent
     * [refreshAuthorizationIfNeeded] and [refreshAuthorization] report `false`, a rejection of an
     * already-replaced token included, so requests fail with
     * [NetworkError.AuthorizationRefreshFailed] instead of refreshing.
     */
    public fun close() {
        closed = true
        scope.cancel()
    }
}
