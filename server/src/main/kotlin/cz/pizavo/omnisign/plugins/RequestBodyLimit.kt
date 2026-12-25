package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.exception.RequestTooSlowException
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.server.application.*
import io.ktor.server.application.hooks.ReceiveRequestBytes
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The largest request body, in bytes, that is no upload: the JSON objects of the session endpoints, which hold a
 * token or two.
 */
private const val MAX_SMALL_BODY_BYTES = 64L * 1024

/**
 * How long a request body that is no upload may take to arrive. A few hundred bytes need far less even over a poor
 * line, and the web app waits for an answer no longer than this either.
 */
private val SMALL_BODY_TIME = 30.seconds

/**
 * Hold every request body the server receives to a limit, an upload to [maxBytes] and any other to
 * [maxSmallBytes]: a larger one fails with Ktor's [PayloadTooLargeException], which the status pages
 * answer with `413 Payload Too Large`. A body that is no upload also has to arrive whole within
 * [smallBodyTime], or it fails with a [RequestTooSlowException], which they answer with
 * `408 Request Timeout`.
 *
 * An upload is a multipart body, whose file goes to the disk as it arrives. Any other body is read
 * into memory as a whole, and the endpoints that take one ask for no sign-in. An upload has no limit
 * for the time it takes in all, since that depends on its size: its reader,
 * [cz.pizavo.omnisign.api.MultipartFormReader], gives it up once it is too slow.
 *
 * A request whose `Content-Length` declares more fails as soon as a route receives its body,
 * before any of it is read. Every body is then handed to the route through a
 * [SizeLimitedByteReadChannel], which counts the bytes as the route reads them and fails once more
 * than its limit have arrived. That holds a body to the limit whether it declared its length or
 * not, as a chunked body, or an HTTP/2 one, need not. The exception keeps its type when it closes
 * another channel, so the multipart parser reading the body passes it on to the route unchanged.
 *
 * The time a small body has begins when the route receives it, and only a route that waits for more
 * of the body finds it over ([TimeLimitedByteReadChannel]). A route that reads none of its body, or
 * stops before the end, answers without waiting for the rest.
 *
 * Nothing else bounds a body as a whole. Ktor's multipart parser reads each form field into
 * memory, so without this one request could hold many file-sized fields in the heap at once.
 * The channel runs no coroutine and reads only what the route asks for. [configureUnreadBodies]
 * discards the rest of a refused or partly read body.
 *
 * @param maxBytes The largest multipart body, in bytes, that a request may carry.
 * @param maxSmallBytes The largest body of any other kind.
 * @param smallBodyTime How long a body of any other kind may take to arrive.
 */
fun Application.configureRequestBodyLimit(
	maxBytes: Long,
	maxSmallBytes: Long = MAX_SMALL_BODY_BYTES,
	smallBodyTime: Duration = SMALL_BODY_TIME,
) {
	install(createApplicationPlugin("RequestBodyLimit") {
		on(ReceiveRequestBytes) { call, body ->
			val isUpload = call.isMultipart()
			val limit = if (isUpload) maxBytes else maxSmallBytes
			val declaredBytes = call.request.contentLength()
			if (declaredBytes != null && declaredBytes > limit) {
				throw PayloadTooLargeException(limit)
			}
			SizeLimitedByteReadChannel(if (isUpload) body else TimeLimitedByteReadChannel(body, smallBodyTime), limit)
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
