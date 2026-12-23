package cz.pizavo.omnisign.data.remote

import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.testing.mockApiClient
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.core.spec.style.FunSpec
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.HttpHeaders
import io.ktor.http.ContentType
import kotlinx.serialization.json.Json

/**
 * Verifies [RemoteCapabilitiesRepository] fetches the server's capability advertisement from the
 * documented route and hands back the deserialized response, including the branding fields the web
 * client composes its title from and whether the server's CORS settings allow credentials, and that a
 * server that does not answer with them is an error to read rather than an exception.
 */
class RemoteCapabilitiesRepositoryTest : FunSpec({

	test("gets the capabilities from api/v1/capabilities") {
		var method: HttpMethod? = null
		var url = ""
		val repository = RemoteCapabilitiesRepository(
			mockApiClient { request ->
				method = request.method
				url = request.url.toString()
				respond(
					content = Json.encodeToString(
						CapabilitiesResponse(
							allowedOperations = listOf("VALIDATE", "SIGN"),
							profiles = listOf("qualified"),
							maxFileSize = 20_971_520,
							authEnabled = true,
							organizationName = "Acme",
						),
					),
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val capabilities = repository.get().shouldBeRight()

		method shouldBe HttpMethod.Get
		url shouldContain "api/v1/capabilities"
		capabilities.allowedOperations shouldBe listOf("VALIDATE", "SIGN")
		capabilities.profiles shouldBe listOf("qualified")
		capabilities.maxFileSize shouldBe 20_971_520
		capabilities.authEnabled shouldBe true
		capabilities.organizationName shouldBe "Acme"
	}

	test("defaults organizationName to null when the operator set no branding") {
		val repository = RemoteCapabilitiesRepository(
			mockApiClient {
				respond(
					content = """{"allowedOperations":["VALIDATE"],"profiles":[],"maxFileSize":1024,"authEnabled":false}""",
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		repository.get().shouldBeRight().organizationName shouldBe null
	}

	test("reads whether the server's CORS settings allow credentials, as false from a server that does not say") {
		val fields = """"allowedOperations":["VALIDATE"],"profiles":[],"maxFileSize":1024,"authEnabled":true"""
		for ((body, allowed) in listOf("{$fields,\"corsAllowsCredentials\":true}" to true, "{$fields}" to false)) {
			val repository = RemoteCapabilitiesRepository(
				mockApiClient {
					respond(
						content = body,
						headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
					)
				},
			)

			withClue(body) { repository.get().shouldBeRight().corsAllowsCredentials shouldBe allowed }
		}
	}

	test("reports a server that refuses, that cannot be reached or that answers with something else as an error") {
		val clients = mapOf(
			"a 502 of a proxy" to mockApiClient { respond(content = "nope", status = HttpStatusCode.BadGateway) },
			"no connection" to mockApiClient { throw RuntimeException("connection refused") },
			"a page instead of JSON" to mockApiClient {
				respond(
					content = "<html/>",
					headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
				)
			},
		)

		for ((case, client) in clients) {
			withClue(case) {
				RemoteCapabilitiesRepository(client).get().shouldBeLeft()
					.shouldBeInstanceOf<ConfigurationError.LoadFailed>()
			}
		}
	}
})
