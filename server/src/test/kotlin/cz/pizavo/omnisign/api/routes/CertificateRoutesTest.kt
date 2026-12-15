package cz.pizavo.omnisign.api.routes

import arrow.core.right
import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.LockedTokenInfo
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import java.security.KeyStore
import java.security.cert.X509Certificate
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.inputStream
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.time.Instant

/**
 * Integration tests for the certificate discovery route added by [certificateRoutes]: it lists the certificates
 * token discovery finds, with the warnings and locked tokens discovery reports, followed by those of the server's
 * signing keystore, and holds both to `operations.certificateAliases`.
 *
 * Token discovery is replaced in every test by a [ListCertificatesUseCase] over a mocked [SigningRepository], so the
 * tests neither depend on nor touch the tokens and certificate stores of the machine they run on. The signing
 * keystore is read for real: a copy of the end-to-end signer's PKCS#12, which holds one certificate.
 */
class CertificateRoutesTest : FunSpec({

	val json = Json { ignoreUnknownKeys = true }
	val keystorePassword = "test1234"
	val keystore = createTempFile("omnisign-certificates-", ".p12").also { path ->
		path.outputStream().use { out ->
			CertificateRoutesTest::class.java.getResourceAsStream("/e2e/signer.test.p12")!!.use { it.copyTo(out) }
		}
	}
	val signer = KeyStore.getInstance("PKCS12").run {
		keystore.inputStream().use { load(it, keystorePassword.toCharArray()) }
		getCertificate("key") as X509Certificate
	}
	val warning = TokenDiscoveryWarning(
		tokenId = "pkcs11-reader",
		tokenName = "Reader",
		message = LocalizableText.Literal("The token could not be read."),
	)
	val locked = LockedTokenInfo(tokenId = "pkcs11-card", tokenName = "Card", tokenTypeName = "PKCS#11")

	afterSpec { keystore.deleteIfExists() }

	/** A signing certificate on a token, as discovery reports it, under [alias] and with the common name [name]. */
	fun discovered(alias: String, name: String) = AvailableCertificateInfo(
		alias = alias,
		subjectDN = "CN=$name",
		issuerDN = "CN=Test CA",
		validFrom = Instant.parse("2025-01-01T00:00:00Z"),
		validTo = Instant.parse("2030-01-01T00:00:00Z"),
		tokenType = "PKCS11",
		tokenName = "Test token",
		keyUsages = listOf("nonRepudiation"),
	)

	/**
	 * Start a server that allows the [allowed] operations, with [certificateAliases] as its allowlist and, when
	 * [withKeystore] holds, the copy of the signer's keystore as its signing keystore, and whose token discovery finds
	 * [found] and reports [warning] and [locked]; ask it for its certificates and hand the answer to [check].
	 */
	fun askForCertificates(
		found: List<AvailableCertificateInfo> = emptyList(),
		allowed: Set<AllowedOperation> = setOf(AllowedOperation.SIGN),
		certificateAliases: List<String>? = null,
		withKeystore: Boolean = false,
		check: suspend (HttpResponse) -> Unit,
	) {
		val signingRepository = mockk<SigningRepository>()
		coEvery { signingRepository.listAvailableCertificates(false) } returns
			CertificateDiscoveryResult(found, listOf(warning), listOf(locked)).right()
		testApplication {
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						operations = OperationsConfig(
							allowed = allowed,
							certificateAliases = certificateAliases,
							signingKeystorePath = keystore.toString().takeIf { withKeystore },
						),
						cors = CorsConfig(allowedOrigins = listOf("*")),
					),
					ServerSecrets(
						jwtSecret = null,
						tlsKeystorePassword = null,
						tlsPrivateKeyPassword = null,
						signingKeystorePassword = Sensitive(keystorePassword),
						oidcClientSecrets = emptyMap(),
					),
				)
				getKoin().loadModules(listOf(module { single { ListCertificatesUseCase(signingRepository) } }))
			}
			check(client.get("/api/v1/certificates"))
		}
	}

	/** What a server that allows signing answers, set up as [askForCertificates] describes. */
	fun certificates(
		found: List<AvailableCertificateInfo>,
		certificateAliases: List<String>? = null,
		withKeystore: Boolean = false,
	): CertificateDiscoveryResult {
		lateinit var body: CertificateDiscoveryResult
		askForCertificates(found, certificateAliases = certificateAliases, withKeystore = withKeystore) { response ->
			response.status shouldBe HttpStatusCode.OK
			body = json.decodeFromString(response.bodyAsText())
		}
		return body
	}

	test("GET /api/v1/certificates returns 403 when SIGN is not in operations.allowed") {
		askForCertificates(
			found = listOf(discovered("token-a", "Token A")),
			allowed = setOf(AllowedOperation.VALIDATE, AllowedOperation.TIMESTAMP),
		) { response ->
			response.status shouldBe HttpStatusCode.Forbidden
			json.decodeFromString<ApiError>(response.bodyAsText()).error shouldBe "OPERATION_DISABLED"
		}
	}

	test("GET /api/v1/certificates lists what token discovery found, with its warnings and locked tokens") {
		val body = certificates(listOf(discovered("token-a", "Token A"), discovered("token-b", "Token B")))

		body.certificates.map { it.alias } shouldContainExactly listOf("token-a", "token-b")
		body.tokenWarnings shouldContainExactly listOf(warning)
		body.lockedTokens shouldContainExactly listOf(locked)
	}

	test("GET /api/v1/certificates filters by operations.certificateAliases") {
		val body = certificates(
			found = listOf(discovered("allowed-alias", "Allowed"), discovered("other-alias", "Other")),
			certificateAliases = listOf("allowed-alias"),
		)

		body.certificates.map { it.alias } shouldContainExactly listOf("allowed-alias")
		body.tokenWarnings shouldContainExactly listOf(warning)
		body.lockedTokens shouldContainExactly listOf(locked)
	}

	test("GET /api/v1/certificates lists the certificate of the signing keystore after the discovered ones") {
		val body = certificates(listOf(discovered("token-a", "Token A")), withKeystore = true)

		body.certificates shouldHaveSize 2
		body.certificates[0].alias shouldBe "token-a"
		val fromKeystore = body.certificates[1]
		fromKeystore.tokenType shouldBe "FILE"
		fromKeystore.subjectDN shouldBe signer.subjectX500Principal.toString()
		fromKeystore.alias shouldEndWith "@keystore-${keystore.name}"
	}

	test("GET /api/v1/certificates holds the certificate of the signing keystore to operations.certificateAliases") {
		val found = listOf(discovered("token-a", "Token A"))
		val keystoreAlias = certificates(found, withKeystore = true)
			.certificates.single { it.tokenType == "FILE" }.alias

		certificates(found, listOf("token-a"), withKeystore = true)
			.certificates.map { it.alias } shouldContainExactly listOf("token-a")
		certificates(found, listOf(keystoreAlias), withKeystore = true)
			.certificates.map { it.alias } shouldContainExactly listOf(keystoreAlias)
	}
})
