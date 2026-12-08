package io.github.maniramezan.kenwork.testing

import io.github.maniramezan.kenwork.network.AuthorizationProvider
import io.github.maniramezan.kenwork.network.AuthorizationRejection
import io.github.maniramezan.kenwork.network.AuthorizationType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A scriptable [AuthorizationProvider] for tests. Tracks how many times a refresh was requested
 * and can simulate refresh success or failure.
 *
 * @param initialToken the token returned before any refresh, or `null` for no authorization.
 * @param refreshedToken the token to switch to on a successful refresh.
 * @param refreshSucceeds whether a refresh reports success.
 */
public class FakeAuthorizationProvider(
    initialToken: String? = "token",
    private val refreshedToken: String? = "refreshed-token",
    private val refreshSucceeds: Boolean = true,
) : AuthorizationProvider {
    private val mutex = Mutex()

    /** The token currently handed out. */
    @Volatile
    public var currentToken: String? = initialToken
        private set

    private val recordedRejections = mutableListOf<AuthorizationRejection>()

    /**
     * Every rejection passed to [onAuthorizationRejected], in order, including a last one after
     * which the client did not refresh.
     */
    public val rejections: List<AuthorizationRejection>
        get() = synchronized(recordedRejections) { recordedRejections.toList() }

    private val recordedRefreshes = mutableListOf<AuthorizationType>()

    /**
     * The rejected credential each [refreshAuthorization] call was given, in order: the credential
     * a refresh was asked to replace, not the one it produced.
     */
    public val refreshRejectedCredentials: List<AuthorizationType>
        get() = synchronized(recordedRefreshes) { recordedRefreshes.toList() }

    /** How many times a refresh has been invoked, through either refresh method. */
    @Volatile
    public var refreshCount: Int = 0
        private set

    override suspend fun currentAuthorization(): AuthorizationType =
        currentToken?.let { AuthorizationType.Bearer(it) } ?: AuthorizationType.None

    /** Records [rejection] in [rejections]. */
    override suspend fun onAuthorizationRejected(rejection: AuthorizationRejection) {
        synchronized(recordedRejections) { recordedRejections += rejection }
    }

    /** Records [rejected] in [refreshRejectedCredentials], then refreshes like [refreshAuthorizationIfNeeded]. */
    override suspend fun refreshAuthorization(rejected: AuthorizationType): Boolean {
        synchronized(recordedRefreshes) { recordedRefreshes += rejected }
        return refreshAuthorizationIfNeeded()
    }

    override suspend fun refreshAuthorizationIfNeeded(): Boolean =
        mutex.withLock {
            refreshCount++
            if (refreshSucceeds && refreshedToken != null) {
                currentToken = refreshedToken
                true
            } else {
                false
            }
        }
}
