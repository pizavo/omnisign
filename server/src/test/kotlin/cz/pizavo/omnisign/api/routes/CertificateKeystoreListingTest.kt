package cz.pizavo.omnisign.api.routes

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.LockedTokenInfo
import cz.pizavo.omnisign.domain.repository.SigningRepository
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.ListKeystoreCertificatesUseCase
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.time.Instant

/**
 * Verifies that `GET /api/v1/certificates` lists the certificates of the signing keystore alone when
 * `operations.signingKeystorePath` is set, since every sign request then signs from that keystore and
 * finds no other alias, and that it lists what token discovery finds when it is not.
 *
 * The keystore and the tokens are both reached through a mocked [SigningRepository], which Koin hands
 * to both listing use cases in place of the real one, and a mocked [TokenService] stands in for the
 * real one, so the spec neither depends on nor touches the tokens, certificate stores and smart cards
 * of the machine it runs on. The keystore file is an empty placeholder that only the startup check,
 * which wants a regular file, looks at.
 */
class CertificateKeystoreListingTest : FunSpec({

	val json = Json { ignoreUnknownKeys = true }
	val keystorePassword = Sensitive("listing-test")
	val keystore = createTempFile("omnisign-listing-", ".p12")
	val warning = TokenDiscoveryWarning(
		tokenId = "pkcs11-reader",
		tokenName = "Reader",
		message = LocalizableText.of(MessageKey.SIGNING_LOAD_CERTS_FROM_TOKEN_FAILED, "Reader"),
	)
	val locked = LockedTokenInfo(tokenId = "pkcs11-card", tokenName = "Card", tokenTypeName = "PKCS#11")

	afterSpec { keystore.deleteIfExists() }

	/** A signing certificate held under [alias], on a token of type [tokenType]. */
	fun certificate(alias: String, tokenType: String) = AvailableCertificateInfo(
		alias = alias,
		subjectDN = "CN=$alias",
		issuerDN = "CN=Test CA",
		validFrom = Instant.parse("2025-01-01T00:00:00Z"),
		validTo = Instant.parse("2030-01-01T00:00:00Z"),
		tokenType = tokenType,
		tokenName = "Test token",
		keyUsages = listOf("nonRepudiation"),
	)

	val onToken = certificate("token-a", "PKCS11")
	val inKeystore = certificate("seal@keystore-seal.p12", "FILE")

	/**
	 * Start a server that allows signing, with [certificateAliases] as its allowlist and, when
	 * [withKeystore] holds, the placeholder as its signing keystore, over [repository]; ask it for its
	 * certificates and return its status and the listing it answers with, or `null` when it answers
	 * with an error.
	 */
	fun listing(
		repository: SigningRepository,
		withKeystore: Boolean,
		certificateAliases: List<String>? = null,
	): Pair<HttpStatusCode, CertificateDiscoveryResult?> {
		lateinit var answer: Pair<HttpStatusCode, CertificateDiscoveryResult?>
		testApplication {
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						operations = OperationsConfig(
							allowed = setOf(AllowedOperation.SIGN),
							certificateAliases = certificateAliases,
							signingKeystorePath = keystore.toString().takeIf { withKeystore },
						),
						cors = CorsConfig(allowedOrigins = listOf("*")),
					),
					ServerSecrets(
						jwtSecret = null,
						tlsKeystorePassword = null,
						tlsPrivateKeyPassword = null,
						signingKeystorePassword = keystorePassword,
						oidcClientSecrets = emptyMap(),
					),
				)
				getKoin().loadModules(
					listOf(
						module {
							single<TokenService> { mockk() }
							single { repository }
							single { ListCertificatesUseCase(repository) }
							single { ListKeystoreCertificatesUseCase(repository) }
						},
					),
				)
			}
			val response = client.get("/api/v1/certificates")
			answer = response.status to response.bodyAsText().takeIf { response.status == HttpStatusCode.OK }
				?.let { json.decodeFromString<CertificateDiscoveryResult>(it) }
		}
		return answer
	}

	/**
	 * A [SigningRepository] whose tokens hold [onToken], with a warning and a locked token, and whose
	 * keystore holds [inKeystore]. Each listing suspends before it answers, as one that waits for a token
	 * or the disk does.
	 */
	fun repository(): SigningRepository = mockk {
		coEvery { listAvailableCertificates(false) } coAnswers {
			yield()
			CertificateDiscoveryResult(listOf(onToken), listOf(warning), listOf(locked)).right()
		}
		coEvery { listCertificatesFromKeystore(keystore.toString(), keystorePassword) } coAnswers {
			yield()
			listOf(inKeystore).right()
		}
	}

	test("with a signing keystore, the listing holds its certificates alone and looks for no tokens") {
		val repository = repository()

		val (status, body) = listing(repository, withKeystore = true)

		status shouldBe HttpStatusCode.OK
		body!!.certificates shouldContainExactly listOf(inKeystore)
		body.tokenWarnings.shouldBeEmpty()
		body.lockedTokens.shouldBeEmpty()
		coVerify(exactly = 0) { repository.listAvailableCertificates(any()) }
	}

	test("with a signing keystore, a token discovery that would fail does not break the listing") {
		val repository = repository()
		coEvery { repository.listAvailableCertificates(any()) } returns
			SigningError.listCertificatesFailed("no reader").left()

		val (status, body) = listing(repository, withKeystore = true)

		status shouldBe HttpStatusCode.OK
		body!!.certificates shouldContainExactly listOf(inKeystore)
	}

	test("with a signing keystore, the allowlist holds its certificates") {
		listing(repository(), withKeystore = true, certificateAliases = listOf(inKeystore.alias))
			.second!!.certificates shouldContainExactly listOf(inKeystore)
		listing(repository(), withKeystore = true, certificateAliases = listOf(onToken.alias))
			.second!!.certificates.shouldBeEmpty()
	}

	test("with a signing keystore that cannot be read, the listing fails") {
		val repository = repository()
		coEvery { repository.listCertificatesFromKeystore(any(), any()) } returns
			SigningError.listCertificatesFailed("wrong password").left()

		val (status, body) = listing(repository, withKeystore = true)

		status.isSuccess() shouldBe false
		body shouldBe null
	}

	test("without a signing keystore, the listing holds what token discovery finds, with its diagnostics") {
		val repository = repository()

		val (status, body) = listing(repository, withKeystore = false)

		status shouldBe HttpStatusCode.OK
		body!!.certificates shouldContainExactly listOf(onToken)
		body.tokenWarnings shouldContainExactly listOf(warning)
		body.lockedTokens shouldContainExactly listOf(locked)
		coVerify(exactly = 0) { repository.listCertificatesFromKeystore(any(), any()) }
	}
})
