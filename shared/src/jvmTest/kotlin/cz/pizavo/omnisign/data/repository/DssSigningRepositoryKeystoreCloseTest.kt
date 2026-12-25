package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.SigningToken
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import eu.europa.esig.dss.token.DSSPrivateKeyEntry
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.math.BigInteger
import java.security.cert.X509Certificate
import javax.security.auth.x500.X500Principal
import kotlin.time.Instant

/**
 * Verifies that [DssSigningRepository.signDocument] closes a PKCS#12 keystore it cannot sign with: one that, once
 * opened, holds no key for the certificate chosen from its listing, or two that the alias names, as when the file
 * was replaced meanwhile, and one whose keys cannot be read.
 *
 * The [TokenService] is a mock, and the keystore an empty file, which nothing reads.
 */
class DssSigningRepositoryKeystoreCloseTest : FunSpec({

	val file = File(tempdir(), "seal.p12").apply { writeText("") }
	val password = "test1234".sensitive()

	/** An open keystore that gives [readKeys] for its keys, and that counts how often it is closed. */
	class OpenKeystore(
		private val closeFailure: Exception? = null,
		private val readKeys: () -> List<DSSPrivateKeyEntry>,
	) : AbstractSignatureTokenConnection() {
		var closed = 0
		override fun getKeys(): List<DSSPrivateKeyEntry> = readKeys()
		override fun close() {
			closed++
			closeFailure?.let { throw it }
		}
	}

	/** A key whose certificate for `CN=Seal` with the serial number 7 is from [issuer]. */
	fun key(issuer: String): DSSPrivateKeyEntry {
		val x509 = mockk<X509Certificate> {
			every { subjectX500Principal } returns X500Principal("CN=Seal")
			every { issuerX500Principal } returns X500Principal("CN=$issuer")
			every { serialNumber } returns BigInteger.valueOf(7)
			every { encoded } returns issuer.encodeToByteArray()
		}
		val token = mockk<CertificateToken> { every { certificate } returns x509 }
		return mockk<DSSPrivateKeyEntry> { every { certificate } returns token }
	}

	/** Sign with the certificate `Seal-7` of the keystore, listed alone in it, which then opens as [keystore]. */
	suspend fun refusalOf(keystore: OpenKeystore): OperationError {
		val fileToken = TokenInfo(
			id = "keystore-${file.name}", name = file.name, type = TokenType.FILE, path = file.absolutePath,
			requiresPin = true,
		)
		val listed = CertificateEntry(
			alias = "Seal-7@${fileToken.id}", subjectDN = "CN=Seal", issuerDN = "CN=CA", serialNumber = "7",
			validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2030-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = fileToken,
		)
		val tokenService = mockk<TokenService> {
			coEvery { loadCertificatesSilent(any(), password) } returns listOf(listed).right()
			coEvery { getSigningToken(listed, password) } returns
				mockk<SigningToken> { every { getDssToken() } returns keystore }.right()
		}
		val repository = DssSigningRepository(
			tokenService, mockk(), mockk(), mockk(relaxed = true), AlgorithmExpirationChecker(), DssWarningSanitizer(),
			TspErrorDetector(), FileTrustStore(tempdir().toPath()), DocumentInputErrorDetector(), Pkcs11SessionCache(),
			SignatureSpaceErrorDetector(), DssLogCapture(), TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
			Pkcs11TokenLocks(), signingKeyCheckerAt(),
		)
		return repository.signDocument(
			SigningParameters(
				inputBytes = "%PDF-1.7".encodeToByteArray(), inputName = "input.pdf", certificateAlias = listed.alias,
				keystoreFile = file.absolutePath, keystorePassword = password, addTimestamp = false,
				resolvedConfig = ResolvedConfig.resolve(
					GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B),
					profile = null, operationOverrides = null,
				).shouldBeRight(),
			),
		).shouldBeLeft()
	}

	test("a keystore that holds no key for the chosen certificate is closed") {
		val keystore = OpenKeystore { emptyList() }

		refusalOf(keystore) shouldBe SigningError.noCertificateFound()

		keystore.closed shouldBe 1
	}

	test("a keystore that holds two keys which the alias names is closed") {
		val keystore = OpenKeystore { listOf(key("First CA"), key("Second CA")) }

		refusalOf(keystore).shouldBeInstanceOf<SigningError.InvalidParameters>().text
			.shouldBeInstanceOf<LocalizableText.Keyed>().key shouldBe MessageKey.SIGNING_ALIAS_NOT_UNIQUE

		keystore.closed shouldBe 1
	}

	listOf(DSSException("the keys cannot be read"), NoClassDefFoundError("sun/security/pkcs12")).forEach { failure ->
		test("a keystore whose keys cannot be read for ${failure::class.simpleName} is closed, and that is the error") {
			val keystore = OpenKeystore { throw failure }

			refusalOf(keystore).shouldBeInstanceOf<SigningError.SigningFailed>().cause shouldBe failure

			keystore.closed shouldBe 1
		}
	}

	test("a keystore that fails to close as well leaves the first failure as the error, with its own added to it") {
		val unreadable = DSSException("the keys cannot be read")
		val unclosable = IllegalStateException("the keystore cannot be closed")
		val keystore = OpenKeystore(closeFailure = unclosable) { throw unreadable }

		refusalOf(keystore).shouldBeInstanceOf<SigningError.SigningFailed>().cause shouldBe unreadable

		keystore.closed shouldBe 1
		unreadable.suppressedExceptions shouldContainExactly listOf(unclosable)
	}
})
