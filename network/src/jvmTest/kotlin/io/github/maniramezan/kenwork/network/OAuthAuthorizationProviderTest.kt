package io.github.maniramezan.kenwork.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OAuthAuthorizationProviderTest {
    @Test
    fun `a stale rejection joins a newer refresh that is still running`() =
        runTest {
            val refreshing = CompletableDeferred<Unit>()
            val allowRefresh = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val provider =
                OAuthAuthorizationProvider("old") {
                    if (calls.incrementAndGet() == 1) {
                        "new"
                    } else {
                        refreshing.complete(Unit)
                        allowRefresh.await()
                        "newest"
                    }
                }

            try {
                assertTrue(provider.refreshAuthorizationIfNeeded())
                val refresh = async { provider.refreshAuthorizationIfNeeded() }
                refreshing.await()
                val staleRejection =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        provider.refreshAuthorization(AuthorizationType.Bearer("old"))
                    }
                assertFalse(staleRejection.isCompleted)

                allowRefresh.complete(Unit)

                assertTrue(refresh.await())
                assertTrue(staleRejection.await())
                assertEquals("newest", provider.currentAccessToken())
                assertEquals(2, calls.get())
            } finally {
                provider.close()
            }
        }

    @Test
    fun `closing a provider rejects stale-token reuse as well as refresh`() =
        runTest {
            val calls = AtomicInteger()
            val provider =
                OAuthAuthorizationProvider("old") {
                    calls.incrementAndGet()
                    "new"
                }

            assertTrue(provider.refreshAuthorizationIfNeeded())
            provider.close()

            assertFalse(provider.refreshAuthorization(AuthorizationType.Bearer("old")))
            assertEquals(1, calls.get())
        }

    @Test
    fun `cancelling a waiter does not start a competing token refresh`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val provider =
                OAuthAuthorizationProvider("old") {
                    calls.incrementAndGet()
                    entered.complete(Unit)
                    gate.await()
                    "new"
                }
            try {
                val first = async { provider.refreshAuthorizationIfNeeded() }
                entered.await()
                first.cancelAndJoin()
                val second = async(start = CoroutineStart.UNDISPATCHED) { provider.refreshAuthorizationIfNeeded() }
                gate.complete(Unit)
                assertTrue(second.await())
                assertEquals(1, calls.get())
                assertEquals("new", provider.currentAccessToken())
            } finally {
                provider.close()
            }
        }

    @Test
    fun `a rejection without a bearer token refreshes unconditionally`() =
        runTest {
            val calls = AtomicInteger()
            val provider =
                OAuthAuthorizationProvider("old") {
                    calls.incrementAndGet()
                    "new"
                }

            assertTrue(provider.refreshAuthorization(AuthorizationType.None))
            assertEquals(1, calls.get())
            assertEquals("new", provider.currentAccessToken())
        }

    @Test
    fun `a rejection of the current token refreshes it`() =
        runTest {
            val calls = AtomicInteger()
            val provider =
                OAuthAuthorizationProvider("old") {
                    calls.incrementAndGet()
                    "new"
                }

            assertTrue(provider.refreshAuthorization(AuthorizationType.Bearer("old")))
            assertTrue(provider.refreshAuthorization(AuthorizationType.Bearer("old")))
            assertEquals(1, calls.get())
        }

    @Test
    fun `currentAuthorization returns the bearer token`() =
        runTest {
            val provider = OAuthAuthorizationProvider("abc") { "never" }
            assertEquals(AuthorizationType.Bearer("abc"), provider.currentAuthorization())
        }

    @Test
    fun `refresh updates the access token`() =
        runTest {
            val provider = OAuthAuthorizationProvider("old") { "new" }
            assertTrue(provider.refreshAuthorizationIfNeeded())
            assertEquals(AuthorizationType.Bearer("new"), provider.currentAuthorization())
        }

    @Test
    fun `failed refresh reports false and keeps the old token`() =
        runTest {
            val provider = OAuthAuthorizationProvider("old") { null }
            assertTrue(!provider.refreshAuthorizationIfNeeded())
            assertEquals(AuthorizationType.Bearer("old"), provider.currentAuthorization())
        }

    @Test
    fun `coalesces concurrent refreshes into a single handler call`() =
        runTest {
            val handlerCalls = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val provider =
                OAuthAuthorizationProvider("old") {
                    handlerCalls.incrementAndGet()
                    gate.await()
                    "new"
                }

            val jobs = List(12) { async { provider.refreshAuthorizationIfNeeded() } }
            // Let every coroutine reach the shared in-flight refresh before it completes.
            repeat(5) { yield() }
            gate.complete(Unit)
            val results = jobs.awaitAll()

            assertEquals(1, handlerCalls.get())
            assertTrue(results.all { it })
            assertEquals(AuthorizationType.Bearer("new"), provider.currentAuthorization())
        }

    @Test
    fun `refresh after close reports false without calling the handler`() =
        runTest {
            val calls = AtomicInteger()
            val provider =
                OAuthAuthorizationProvider("old") {
                    calls.incrementAndGet()
                    "new"
                }
            provider.close()
            assertFalse(provider.refreshAuthorizationIfNeeded())
            assertEquals(0, calls.get())
            assertEquals("old", provider.currentAccessToken())
        }

    @Test
    fun `closing mid-refresh fails the waiting caller instead of cancelling it`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val provider =
                OAuthAuthorizationProvider("old") {
                    entered.complete(Unit)
                    CompletableDeferred<String>().await() // never completes on its own
                }
            val waiter = async { provider.refreshAuthorizationIfNeeded() }
            entered.await()
            provider.close()
            assertFalse(waiter.await())
        }
}
