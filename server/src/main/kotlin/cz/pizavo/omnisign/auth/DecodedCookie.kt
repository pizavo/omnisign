package cz.pizavo.omnisign.auth

import io.ktor.http.URLDecodeException
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.ApplicationRequest

/**
 * Return the value of this request's cookie [name], decoded, or `null` when the request has none.
 *
 * Read the server's cookies through this rather than from [ApplicationRequest.cookies], whose
 * [URLDecodeException] for a `%` that begins no escape counts as a fault of the server and is answered
 * with `500`. The server writes no such value, so the mistake is the request's.
 *
 * @throws BadRequestException when the value cannot be decoded, answered with `400`. Its message does
 *   not repeat the value, which may be a refresh token. Ktor's exception, which quotes the value, is
 *   not its cause.
 */
internal fun ApplicationRequest.decodedCookie(name: String): String? = try {
    cookies[name]
} catch (_: URLDecodeException) {
    throw BadRequestException("A cookie of the request is not URL-encoded correctly")
}
