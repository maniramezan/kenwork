package io.github.maniramezan.kenwork.network

/**
 * A server's rejection of authorization that an [AuthorizationProvider] supplied, passed to
 * [AuthorizationProvider.onAuthorizationRejected]. Mirrors SwiftyNetwork's `AuthorizationRejection`.
 *
 * It pairs the exact credential the request carried with the `401` or `403` response that rejected
 * it, so a provider can act on the server's verdict about that credential. For example, a provider
 * can end its session when the server rejects, with a code in the response body, a credential the
 * provider refreshed moments earlier.
 *
 * [toString] is redacted, so logging a rejection never writes the credential or the body.
 *
 * @property authorization the authorization the rejected request carried.
 * @property statusCode the response status: `401` or `403`.
 * @property headers the response headers, keyed by name as the transport delivered them; HTTP/2
 *   delivers names in lowercase, so look a header up with [header].
 * @property body the response body; empty when the server sent none.
 */
public class AuthorizationRejection(
    public val authorization: AuthorizationType,
    public val statusCode: Int,
    public val headers: Map<String, List<String>>,
    public val body: ByteArray,
) {
    /**
     * The first value of the response header [name], matched without regard to case, or `null`
     * when the response has none.
     */
    public fun header(name: String): String? =
        headers.entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.firstOrNull()

    /** A redacted summary: the status, the header names and the body size. */
    override fun toString(): String =
        "AuthorizationRejection(statusCode=$statusCode, headers=${headers.keys.sorted()}, body=${body.size} bytes)"
}
