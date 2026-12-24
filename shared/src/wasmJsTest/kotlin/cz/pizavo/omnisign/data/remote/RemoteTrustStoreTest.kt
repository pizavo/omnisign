package cz.pizavo.omnisign.data.remote

import cz.pizavo.omnisign.api.model.responses.TrustedCertificateResponse
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.testing.mockApiClient
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.time.Instant
import kotlinx.serialization.json.Json

/**
 * Verifies [RemoteTrustStore] presents the server's trust as a read-only view: [RemoteTrustStore.list]
 * reads the scoped route and maps the sanitized DTOs into domain read models, while every mutating
 * operation fails rather than pretending to write to a provider-authored store.
 */
class RemoteTrustStoreTest : FunSpec({

	val certificate = TrustedCertificateResponse(
		fingerprint = "a1b2c3",
		subjectDN = "CN=OmniSign Free Root CA",
		notBefore = Instant.parse("2025-01-01T00:00:00Z"),
		notAfter = Instant.parse("2035-01-01T00:00:00Z"),
		type = TrustedCertificateType.CA,
	)

	test("is read-only") {
		RemoteTrustStore(mockApiClient { respond(content = "[]") }).readOnly shouldBe true
	}

	test("lists the global scope without a profile query parameter") {
		var url = ""
		var profileParameter: String? = "unset"
		val store = RemoteTrustStore(
			mockApiClient { request ->
				url = request.url.toString()
				profileParameter = request.url.parameters["profile"]
				respond(
					content = Json.encodeToString(listOf(certificate)),
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		val certificates = store.list(TrustScope.Global).shouldBeRight()

		url shouldContain "api/v1/config/trusted-certificates"
		profileParameter shouldBe null
		certificates shouldBe listOf(
			TrustedCertificate(
				fingerprint = "a1b2c3",
				subjectDN = "CN=OmniSign Free Root CA",
				notBefore = Instant.parse("2025-01-01T00:00:00Z"),
				notAfter = Instant.parse("2035-01-01T00:00:00Z"),
				type = TrustedCertificateType.CA,
			),
		)
	}

	test("scopes the listing to a profile by query parameter") {
		var profileParameter: String? = null
		val store = RemoteTrustStore(
			mockApiClient { request ->
				profileParameter = request.url.parameters["profile"]
				respond(
					content = "[]",
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		store.list(TrustScope.Profile("qualified")).shouldBeRight() shouldBe emptyList()

		profileParameter shouldBe "qualified"
	}

	test("lists a profile the server no longer has as empty, but no other refusal") {
		var code = "PROFILE_NOT_FOUND"
		val store = RemoteTrustStore(
			mockApiClient {
				respond(
					content = """{"error":"$code","message":"Profile 'qualified' does not exist"}""",
					status = HttpStatusCode.NotFound,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		store.list(TrustScope.Profile("qualified")).shouldBeRight() shouldBe emptyList()

		code = "NOT_FOUND"
		store.list(TrustScope.Profile("qualified")).shouldBeLeft()
	}

	test("maps a listing that failed for no reason the user can act on to the generic message") {
		val store = RemoteTrustStore(
			mockApiClient { respond(content = "boom", status = HttpStatusCode.InternalServerError) },
		)

		val error = store.list(TrustScope.Global).shouldBeLeft()

		error.shouldBeInstanceOf<TrustStoreError.StorageFailed>()
		error.text shouldBe LocalizableText.of(MessageKey.TRUSTSTORE_OPERATION_FAILED)
	}

	test("sends the user to the administrator when the server cannot read its trusted certificates") {
		val store = RemoteTrustStore(
			mockApiClient {
				respond(
					content = """{"error":"TRUST_STORE_FAILED","message":"the server's own wording"}""",
					status = HttpStatusCode.InternalServerError,
					headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			},
		)

		for (scope in listOf(TrustScope.Global, TrustScope.Profile("qualified"))) {
			val error = store.list(scope).shouldBeLeft()

			error.shouldBeInstanceOf<TrustStoreError.StorageFailed>()
			error.text shouldBe LocalizableText.of(MessageKey.SERVER_TRUST_STORE_FAILED)
			error.details shouldBe null
		}
	}

	test("refuses every mutating operation because the server's trust is provider-authored") {
		var requests = 0
		val store = RemoteTrustStore(
			mockApiClient {
				requests++
				error("no mutating operation may reach the network")
			},
		)

		val refusals = listOf(
			store.add(TrustScope.Global, byteArrayOf(1), TrustedCertificateType.CA, source = null),
			store.remove(TrustScope.Global, "a1b2c3"),
			store.inspect(byteArrayOf(1)),
			store.setType(TrustScope.Global, "a1b2c3", TrustedCertificateType.TSA),
			store.clearProfileScope("qualified"),
			store.resolve(TrustScope.Global),
			store.resolveReadable(TrustScope.Global),
			store.reference(TrustScope.Global, "a1b2c3", TrustedCertificateType.CA),
			store.findBySource("lotl"),
			store.scopes(),
		).map { it.shouldBeLeft() }

		requests shouldBe 0
		refusals.forEach { refusal ->
			refusal.shouldBeInstanceOf<TrustStoreError.StorageFailed>()
			refusal.text shouldBe LocalizableText.of(MessageKey.TRUSTSTORE_OPERATION_FAILED)
			refusal.cause shouldBe null
			refusal.details.shouldNotBeNull() shouldContain "read-only"
		}
	}
})
