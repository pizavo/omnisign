package cz.pizavo.omnisign.data.remote

import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.testing.mockApiClient
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf

/**
 * Verifies [RemoteConfigArchive] downloads the server's configuration ZIP verbatim and refuses to
 * import one, the web target having no write surface against a provider-authored configuration.
 */
class RemoteConfigArchiveTest : FunSpec({

	test("downloads the archive bytes from api/v1/config/export") {
		val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
		var method: HttpMethod? = null
		var url = ""
		val archive = RemoteConfigArchive(
			mockApiClient { request ->
				method = request.method
				url = request.url.toString()
				respond(content = zip)
			},
		)

		val exported = archive.exportFullConfig().shouldBeRight()

		method shouldBe HttpMethod.Get
		url shouldContain "api/v1/config/export"
		exported.toList() shouldBe zip.toList()
	}

	test("maps a download that failed for no reason the user can act on to the generic message") {
		val archive = RemoteConfigArchive(
			mockApiClient { respond(content = "boom", status = HttpStatusCode.ServiceUnavailable) },
		)

		val error = archive.exportFullConfig().shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.LoadFailed>()
		error.text shouldBe ConfigurationError.loadFromServerFailed().text
	}

	test("sends the user to the administrator when the server cannot read its trusted certificates for the archive") {
		val archive = RemoteConfigArchive(
			mockApiClient {
				respond(
					content = """{"error":"TRUST_STORE_FAILED","message":"the server's own wording"}""",
					status = HttpStatusCode.InternalServerError,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val error = archive.exportFullConfig().shouldBeLeft()

		error.shouldBeInstanceOf<ConfigurationError.LoadFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.SERVER_TRUST_STORE_FAILED)
		error.details shouldBe null
	}

	test("refuses to import without touching the network") {
		var requests = 0
		val archive = RemoteConfigArchive(
			mockApiClient {
				requests++
				error("import must not issue a request")
			},
		)

		val error = archive.importFullConfig(byteArrayOf(1, 2, 3)).shouldBeLeft()

		requests shouldBe 0
		error.shouldBeInstanceOf<ConfigurationError.SaveFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.CONFIG_SAVE_NOT_SUPPORTED_WEB)
	}
})
