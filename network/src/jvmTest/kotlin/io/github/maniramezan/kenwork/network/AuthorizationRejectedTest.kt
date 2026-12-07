package io.github.maniramezan.kenwork.network

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthorizationRejectedTest {
    private val problem = """{"code":"account_disabled"}"""

    /** Records, in order, what the client asked of it. */
    private class RecordingProvider(
        private var token: String? = "old",
        private val onRejected: suspend (AuthorizationRejection) -> Unit = {},
    ) : AuthorizationProvider {
        val events = mutableListOf<String>()
        val rejections = mutableListOf<AuthorizationRejection>()

        override suspend fun currentAuthorization(): AuthorizationType =
            token?.let { AuthorizationType.Bearer(it) } ?: AuthorizationType.None

        override suspend fun onAuthorizationRejected(rejection: AuthorizationRejection) {
            events += "rejected ${rejection.statusCode}"
            rejections += rejection
            onRejected(rejection)
        }

        override suspend fun refreshAuthorizationIfNeeded(): Boolean {
            events += "refresh"
            token = "new"
            return true
        }
    }

    @Test
    fun `the rejected credential, status and body reach the provider before the refresh`(): Unit =
        runBlocking {
            val provider = RecordingProvider()
            var calls = 0
            val client =
                testClient(authorizationProvider = provider) {
                    calls++
                    if (calls == 1) json(problem, HttpStatusCode.Unauthorized) else json("""{"id":1,"name":"a"}""")
                }

            client.request<Sample>(TestEndpoint("x"))

            assertEquals(listOf("rejected 401", "refresh"), provider.events)
            val rejection = provider.rejections.single()
            assertEquals(AuthorizationType.Bearer("old"), rejection.authorization)
            assertContentEquals(problem.encodeToByteArray(), rejection.body)
            assertEquals(listOf("application/json"), rejection.headers["Content-Type"])
        }

    @Test
    fun `the last rejection, after which the client refreshes no more, reaches the provider`(): Unit =
        runBlocking {
            val provider = RecordingProvider()
            val client = testClient(authorizationProvider = provider) { json(problem, HttpStatusCode.Unauthorized) }

            assertFailsWith<NetworkError.Unauthorized> { client.request<Sample>(TestEndpoint("x")) }

            assertEquals(listOf("rejected 401", "refresh", "rejected 401"), provider.events)
            assertEquals(
                listOf(AuthorizationType.Bearer("old"), AuthorizationType.Bearer("new")),
                provider.rejections.map { it.authorization },
            )
            assertContentEquals(problem.encodeToByteArray(), provider.rejections.last().body)
        }

    @Test
    fun `with refreshing turned off the rejection still reaches the provider`(): Unit =
        runBlocking {
            val provider = RecordingProvider()
            val client =
                testClient(authorizationProvider = provider, maxAuthRefreshAttempts = 0) {
                    json(problem, HttpStatusCode.Unauthorized)
                }

            assertFailsWith<NetworkError.Unauthorized> { client.request<Sample>(TestEndpoint("x")) }

            assertEquals(listOf("rejected 401"), provider.events)
        }

    @Test
    fun `a 403 reaches the provider and is never refreshed`(): Unit =
        runBlocking {
            val provider = RecordingProvider()
            val client = testClient(authorizationProvider = provider) { json(problem, HttpStatusCode.Forbidden) }

            assertFailsWith<NetworkError.Forbidden> { client.request<Sample>(TestEndpoint("x")) }

            assertEquals(listOf("rejected 403"), provider.events)
            assertContentEquals(problem.encodeToByteArray(), provider.rejections.single().body)
        }

    @Test
    fun `a request that carries its own authorization is never reported to the provider`(): Unit =
        runBlocking {
            val provider = RecordingProvider()
            val client = testClient(authorizationProvider = provider) { json(problem, HttpStatusCode.Unauthorized) }

            assertFailsWith<NetworkError.Unauthorized> {
                client.request<Sample>(TestEndpoint("x", authorization = AuthorizationType.Bearer("endpoint")))
            }

            assertTrue(provider.events.isEmpty())
        }

    @Test
    fun `a provider that throws from the hook does not fail the request`(): Unit =
        runBlocking {
            val provider = RecordingProvider(onRejected = { error("provider bug") })
            var calls = 0
            val client =
                testClient(authorizationProvider = provider) {
                    calls++
                    if (calls == 1) json(problem, HttpStatusCode.Unauthorized) else json("""{"id":1,"name":"a"}""")
                }

            assertEquals(Sample(1, "a"), client.request<Sample>(TestEndpoint("x")))
        }

    @Test
    fun `a request cancelled while the provider handles the rejection is not refreshed`(): Unit =
        runBlocking {
            lateinit var request: Deferred<Sample>
            val provider = RecordingProvider(onRejected = { request.cancel() })
            val client = testClient(authorizationProvider = provider) { json(problem, HttpStatusCode.Unauthorized) }

            request = async { client.request<Sample>(TestEndpoint("x")) }

            assertFailsWith<CancellationException> { request.await() }

            assertFalse("refresh" in provider.events)
        }

    @Test
    fun `a provider's own timeout in the hook does not fail the request`(): Unit =
        runBlocking {
            val provider = RecordingProvider(onRejected = { withTimeout(1) { delay(10_000) } })
            var calls = 0
            val client =
                testClient(authorizationProvider = provider) {
                    calls++
                    if (calls == 1) json(problem, HttpStatusCode.Unauthorized) else json("""{"id":1,"name":"a"}""")
                }

            assertEquals(Sample(1, "a"), client.request<Sample>(TestEndpoint("x")))
            assertEquals(listOf("rejected 401", "refresh"), provider.events)
        }

    @Test
    fun `a request the provider sent with no credential is not reported`(): Unit =
        runBlocking {
            val provider = RecordingProvider(token = null)
            var calls = 0
            val client =
                testClient(authorizationProvider = provider) {
                    calls++
                    if (calls == 1) json(problem, HttpStatusCode.Unauthorized) else json("""{"id":1,"name":"a"}""")
                }

            assertEquals(Sample(1, "a"), client.request<Sample>(TestEndpoint("x")))
            assertEquals(listOf("refresh"), provider.events)
        }

    @Test
    fun `a rejection of the same credential after the hook returned is reported again`(): Unit =
        runBlocking {
            val provider = RecordingProvider()
            val client =
                testClient(authorizationProvider = provider, maxAuthRefreshAttempts = 0) {
                    json(problem, HttpStatusCode.Unauthorized)
                }

            repeat(2) { assertFailsWith<NetworkError.Unauthorized> { client.request<Sample>(TestEndpoint("x")) } }

            assertEquals(listOf("rejected 401", "rejected 401"), provider.events)
        }

    @Test
    fun `a concurrent rejection of a credential whose hook is running is not reported again`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val provider =
                RecordingProvider(onRejected = { if (entered.complete(Unit)) release.await() })
            val client =
                testClient(authorizationProvider = provider, maxAuthRefreshAttempts = 0) {
                    json(problem, HttpStatusCode.Unauthorized)
                }

            val first = async { runCatching { client.request<Sample>(TestEndpoint("x")) } }
            entered.await()
            assertFailsWith<NetworkError.Unauthorized> { client.request<Sample>(TestEndpoint("x")) }
            release.complete(Unit)
            assertTrue(first.await().exceptionOrNull() is NetworkError.Unauthorized)

            assertEquals(listOf("rejected 401"), provider.events)
        }

    @Test
    fun `a hook's request through another client is reported to that client's provider`(): Unit =
        runBlocking {
            val otherProvider = RecordingProvider()
            val otherClient =
                testClient(authorizationProvider = otherProvider, maxAuthRefreshAttempts = 0) {
                    json(problem, HttpStatusCode.Unauthorized)
                }
            val provider =
                RecordingProvider(onRejected = { runCatching { otherClient.request<Sample>(TestEndpoint("y")) } })
            val client =
                testClient(authorizationProvider = provider, maxAuthRefreshAttempts = 0) {
                    json(problem, HttpStatusCode.Unauthorized)
                }

            assertFailsWith<NetworkError.Unauthorized> { client.request<Sample>(TestEndpoint("x")) }

            assertEquals(listOf("rejected 401"), otherProvider.events)
        }

    @Test
    fun `a rejected request the hook awaits with the same credential does not call it again`(): Unit =
        runBlocking {
            lateinit var client: NetworkClient
            var hookCalls = 0
            val provider =
                RecordingProvider(onRejected = {
                    hookCalls++
                    if (hookCalls == 1) {
                        val signOut = runCatching { client.request<Sample>(TestEndpoint("sign-out")) }
                        assertTrue(signOut.isSuccess)
                    }
                })
            val responses = mutableMapOf("/x" to 0, "/sign-out" to 0)
            client =
                testClient(authorizationProvider = provider) { request ->
                    val path = request.url.encodedPath
                    val count = responses.getValue(path) + 1
                    responses[path] = count
                    if (count == 1) json(problem, HttpStatusCode.Unauthorized) else json("""{"id":1,"name":"a"}""")
                }

            assertEquals(Sample(1, "a"), client.request<Sample>(TestEndpoint("x")))
            assertEquals(1, hookCalls)
            assertEquals(mapOf("/x" to 2, "/sign-out" to 2), responses)
        }

    @Test
    fun `a 403 to a request that carries its own authorization is never reported`(): Unit =
        runBlocking {
            val provider = RecordingProvider()
            val client = testClient(authorizationProvider = provider) { json(problem, HttpStatusCode.Forbidden) }

            assertFailsWith<NetworkError.Forbidden> {
                client.request<Sample>(TestEndpoint("x", authorization = AuthorizationType.Bearer("endpoint")))
            }

            assertTrue(provider.events.isEmpty())
        }

    @Test
    fun `a rejection's header lookup ignores case`() {
        val rejection =
            AuthorizationRejection(
                authorization = AuthorizationType.Bearer("t"),
                statusCode = 401,
                headers = mapOf("www-authenticate" to listOf("Bearer error=\"invalid_token\"")),
                body = ByteArray(0),
            )

        assertEquals("Bearer error=\"invalid_token\"", rejection.header("WWW-Authenticate"))
        assertEquals(null, rejection.header("Retry-After"))
    }

    @Test
    fun `a provider that does not implement the hook refreshes as before`(): Unit =
        runBlocking {
            val provider = TestAuthProvider("stale")
            var calls = 0
            val client =
                testClient(authorizationProvider = provider) {
                    calls++
                    if (calls == 1) json(problem, HttpStatusCode.Unauthorized) else json("""{"id":1,"name":"a"}""")
                }

            assertEquals(Sample(1, "a"), client.request<Sample>(TestEndpoint("x")))
            assertEquals(1, provider.refreshCount)
        }

    @Test
    fun `a rejection's toString leaves out the credential and the body`() {
        val rejection =
            AuthorizationRejection(
                authorization = AuthorizationType.Bearer("secret-token"),
                statusCode = 401,
                headers = mapOf("Content-Type" to listOf("application/json")),
                body = problem.encodeToByteArray(),
            )

        assertFalse("secret-token" in rejection.toString())
        assertFalse("account_disabled" in rejection.toString())
    }
}
