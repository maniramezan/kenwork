package io.github.maniramezan.kenwork.network

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RefreshAuthorizationTest {
    /** Hands out `first`, then `second`, and records the credential each refresh was asked to replace. */
    private class RejectionAwareProvider(
        private val refuse: (AuthorizationType) -> Boolean = { false },
    ) : AuthorizationProvider {
        private var token = "first"
        val refreshed = mutableListOf<AuthorizationType>()

        override suspend fun currentAuthorization(): AuthorizationType = AuthorizationType.Bearer(token)

        override suspend fun refreshAuthorizationIfNeeded(): Boolean = error("The client must call refreshAuthorization")

        override suspend fun refreshAuthorization(rejected: AuthorizationType): Boolean {
            refreshed += rejected
            if (refuse(rejected)) return false
            token = "second"
            return true
        }
    }

    @Test
    fun `the client passes the credential the server rejected to the refresh`(): Unit =
        runBlocking {
            val provider = RejectionAwareProvider()
            var calls = 0
            val client =
                testClient(authorizationProvider = provider) {
                    calls++
                    if (calls == 1) json("{}", HttpStatusCode.Unauthorized) else json("""{"id":1,"name":"a"}""")
                }

            client.request<Sample>(TestEndpoint("x"))

            assertEquals(listOf<AuthorizationType>(AuthorizationType.Bearer("first")), provider.refreshed)
        }

    @Test
    fun `each retry's refresh is told the credential that retry carried`(): Unit =
        runBlocking {
            val provider = RejectionAwareProvider()
            val client =
                testClient(authorizationProvider = provider, maxAuthRefreshAttempts = 2) {
                    json("{}", HttpStatusCode.Unauthorized)
                }

            assertFailsWith<NetworkError.Unauthorized> { client.request<Sample>(TestEndpoint("x")) }

            assertEquals(
                listOf<AuthorizationType>(AuthorizationType.Bearer("first"), AuthorizationType.Bearer("second")),
                provider.refreshed,
            )
        }

    @Test
    fun `a refused credential fails the request without a retry`(): Unit =
        runBlocking {
            val provider = RejectionAwareProvider(refuse = { it == AuthorizationType.Bearer("first") })
            var calls = 0
            val client =
                testClient(authorizationProvider = provider) {
                    calls++
                    json("{}", HttpStatusCode.Unauthorized)
                }

            assertFailsWith<NetworkError.AuthorizationRefreshFailed> { client.request<Sample>(TestEndpoint("x")) }

            assertEquals(1, calls)
        }

    @Test
    fun `a provider that supplied no credential is told so`(): Unit =
        runBlocking {
            val refreshed = mutableListOf<AuthorizationType>()
            val provider =
                object : AuthorizationProvider {
                    override suspend fun currentAuthorization(): AuthorizationType = AuthorizationType.None

                    override suspend fun refreshAuthorizationIfNeeded(): Boolean = false

                    override suspend fun refreshAuthorization(rejected: AuthorizationType): Boolean {
                        refreshed += rejected
                        return false
                    }
                }
            val client = testClient(authorizationProvider = provider) { json("{}", HttpStatusCode.Unauthorized) }

            assertFailsWith<NetworkError.AuthorizationRefreshFailed> { client.request<Sample>(TestEndpoint("x")) }

            assertEquals(listOf<AuthorizationType>(AuthorizationType.None), refreshed)
        }

    @Test
    fun `a provider that only implements refreshAuthorizationIfNeeded keeps working`(): Unit =
        runBlocking {
            val provider = TestAuthProvider(token = "old")
            var calls = 0
            val client =
                testClient(authorizationProvider = provider) {
                    calls++
                    if (calls == 1) json("{}", HttpStatusCode.Unauthorized) else json("""{"id":1,"name":"a"}""")
                }

            client.request<Sample>(TestEndpoint("x"))

            assertEquals(1, provider.refreshCount)
            assertEquals(AuthorizationType.Bearer("fresh"), provider.currentAuthorization())
        }
}
