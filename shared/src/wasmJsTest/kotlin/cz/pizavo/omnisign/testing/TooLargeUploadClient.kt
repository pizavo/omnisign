package cz.pizavo.omnisign.testing

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf

/**
 * A [mockApiClient] whose server refuses every upload as larger than it accepts, with `FILE_TOO_LARGE` and wording
 * of its own that must not reach the user, and reports through `GET /api/v1/capabilities` that it accepts files of
 * at most [maxFileSize] bytes.
 */
fun tooLargeUploadClient(maxFileSize: Long): HttpClient = mockApiClient { request ->
	val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
	if (request.url.encodedPath.endsWith("api/v1/capabilities")) {
		respond(
			content = """{"allowedOperations":["VALIDATE","SIGN","TIMESTAMP"],"profiles":[],""" +
				""""maxFileSize":$maxFileSize,"authEnabled":false}""",
			headers = json,
		)
	} else {
		respond(
			content = """{"error":"FILE_TOO_LARGE","message":"the server's own wording"}""",
			status = HttpStatusCode.PayloadTooLarge,
			headers = json,
		)
	}
}
