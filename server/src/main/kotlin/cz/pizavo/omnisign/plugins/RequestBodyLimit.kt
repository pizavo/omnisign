package cz.pizavo.omnisign.plugins

import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.server.application.*
import io.ktor.server.application.hooks.ReceiveRequestBytes
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType

/**
 * The largest request body, in bytes, that is no upload: the JSON objects of the session endpoints, which hold a
 * token or two.
 */
private const val MAX_SMALL_BODY_BYTES = 64L * 1024

/**
 * Hold every request body the server receives to a limit, an upload to [maxBytes] and any other to
 * [maxSmallBytes]: a larger one fails with Ktor's [PayloadTooLargeException], which the status pages
 * answer with `413 Payload Too Large`.
 *
 * An upload is a multipart body, whose file goes to the disk as it arrives. Any other body is read
 * into memory as a whole, and the endpoints that take one ask for no sign-in.
 *
 * A request whose `Content-Length` declares more fails as soon as a route receives its body,
 * before any of it is read. Every body is then handed to the route through a
 * [SizeLimitedByteReadChannel], which counts the bytes as the route reads them and fails once more
 * than its limit have arrived. That holds a body to the limit whether it declared its length or
 * not, as a chunked body, or an HTTP/2 one, need not. The exception keeps its type when it closes
 * another channel, so the multipart parser reading the body passes it on to the route unchanged.
 *
 * Nothing else bounds a body as a whole. Ktor's multipart parser reads each form field into
 * memory, so without this one request could hold many file-sized fields in the heap at once.
 * The channel runs no coroutine and reads only what the route asks for. [configureUnreadBodies]
 * discards the rest of a refused or partly read body.
 *
 * @param maxBytes The largest multipart body, in bytes, that a request may carry.
 * @param maxSmallBytes The largest body of any other kind.
 */
fun Application.configureRequestBodyLimit(maxBytes: Long, maxSmallBytes: Long = MAX_SMALL_BODY_BYTES) {
	install(createApplicationPlugin("RequestBodyLimit") {
		on(ReceiveRequestBytes) { call, body ->
			val limit = if (call.isMultipart()) maxBytes else maxSmallBytes
			val declaredBytes = call.request.contentLength()
			if (declaredBytes != null && declaredBytes > limit) {
				throw PayloadTooLargeException(limit)
			}
			SizeLimitedByteReadChannel(body, limit)
		}
	})
}

/**
 * Whether the request names a multipart type for its body. The header is read as Ktor reads it to choose what
 * converts the body: of several types in one header the last one counts, so that `multipart/x, application/json`
 * names no multipart body.
 */
private fun ApplicationCall.isMultipart(): Boolean = try {
	request.contentType().match(ContentType.MultiPart.Any)
} catch (_: BadContentTypeFormatException) {
	false
}
