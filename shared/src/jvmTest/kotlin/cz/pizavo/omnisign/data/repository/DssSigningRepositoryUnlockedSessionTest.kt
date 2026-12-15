package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.pkcs11CertAlias
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.ToBeSigned
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import eu.europa.esig.dss.token.DSSPrivateKeyEntry
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.ECGenParameterSpec
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * Verifies what [DssSigningRepository.signDocument] does with the unlocked session of a PKCS#11
 * token it signs with: a session whose token signs is handed back to the [Pkcs11SessionCache] and
 * stays open, while one whose token fails to sign, as a token unplugged and plugged back in unseen
 * does, is closed and dropped from the cache, so that the next signature opens the token again
 * instead of failing the same way.
 *
 * The session holds the key of a PKCS#12 file, so that everything up to the token's signature runs
 * for real; the session's token is a MockK [AbstractSignatureTokenConnection] that signs through the
 * file or fails to sign.
 */
class DssSigningRepositoryUnlockedSessionTest : FunSpec({

	val password = "test1234"
	val card = TokenInfo(
		id = "pkcs11-USB", name = "USB token", type = TokenType.PKCS11,
		path = "/lib/middleware.so", requiresPin = true, pkcs11SlotId = 1L,
	)

	/** A PKCS#12 file holding an EC key and a self-signed certificate for it. */
	fun keystore(): File {
		val keyPair = KeyPairGenerator.getInstance("EC")
			.apply { initialize(ECGenParameterSpec("secp256r1")) }
			.generateKeyPair()
		val subject = X500Name("CN=OmniSign Test USB")
		val now = Clock.System.now()
		val holder = JcaX509v3CertificateBuilder(
			subject,
			BigInteger.ONE,
			Date(now.minus(1.days).toEpochMilliseconds()),
			Date(now.plus(365.days).toEpochMilliseconds()),
			subject,
			keyPair.public,
		).build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private))
		val certificate = JcaX509CertificateConverter().getCertificate(holder)
		val store = KeyStore.getInstance("PKCS12").apply {
			load(null, null)
			setKeyEntry("usb", keyPair.private, password.toCharArray(), arrayOf(certificate))
		}
		return File(tempdir(), "usb.p12").also { file ->
			file.outputStream().use { store.store(it, password.toCharArray()) }
		}
	}

	val fileToken = Pkcs12SignatureToken(keystore(), KeyStore.PasswordProtection(password.toCharArray()))
	val key = fileToken.keys.single()
	val trustStore = FileTrustStore(tempdir().toPath())
	val dssServiceFactory = mockk<DssServiceFactory>(relaxed = true)
	every { dssServiceFactory.buildPdfObjectFactory() } answers { PdfBoxNativeObjectFactory() }
	every { dssServiceFactory.buildSigningCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(CommonCertificateVerifier())
	}

	/** A repository that discovers [card] alone, present, and borrows unlocked sessions from [sessionCache]. */
	fun repository(sessionCache: Pkcs11SessionCache): DssSigningRepository {
		val tokenService = mockk<TokenService>()
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(any()) } returns true
		return DssSigningRepository(
			tokenService, mockk(), mockk(relaxed = true), dssServiceFactory,
			AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
			trustStore, DocumentInputErrorDetector(), sessionCache, SignatureSpaceErrorDetector(), DssLogCapture(),
			TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
		)
	}

	/** A cache that holds an unlocked session of [card] whose token is [token] and whose key is [key]. */
	suspend fun unlockedWith(token: AbstractSignatureTokenConnection) = Pkcs11SessionCache().apply {
		put(card.id, Pkcs11SessionCache.CachedSession(token, listOf(key)))
	}

	/** A one-page PDF with nothing on it. */
	fun plainPdf(): ByteArray {
		val out = ByteArrayOutputStream()
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(out)
		}
		return out.toByteArray()
	}

	/** Sign a fresh PDF at PAdES-B with the key of [card]'s session, through [repository]. */
	suspend fun sign(repository: DssSigningRepository): OperationResult<SigningResult> = repository.signDocument(
		SigningParameters(
			inputBytes = plainPdf(),
			inputName = "input.pdf",
			certificateAlias = pkcs11CertAlias(key.certificate.certificate, card),
			certificateSlotId = card.pkcs11SlotId,
			addTimestamp = false,
			resolvedConfig = ResolvedConfig.resolve(
				GlobalConfig(
					defaultHashAlgorithm = HashAlgorithm.SHA256,
					defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B,
				),
				profile = null,
				operationOverrides = null,
			).shouldBeRight(),
		)
	)

	test("a session whose token signs is handed back and stays open") {
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { sign(any<ToBeSigned>(), any<SignatureAlgorithm>(), any<DSSPrivateKeyEntry>()) } answers {
				fileToken.sign(firstArg<ToBeSigned>(), secondArg<SignatureAlgorithm>(), thirdArg<DSSPrivateKeyEntry>())
			}
		}
		val sessionCache = unlockedWith(token)

		sign(repository(sessionCache)).shouldBeRight()

		sessionCache.get(card.id)?.token shouldBe token
		verify(exactly = 0) { token.close() }
	}

	test("a session whose token fails to sign is closed and dropped, so the next signature opens the token again") {
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { sign(any<ToBeSigned>(), any<SignatureAlgorithm>(), any<DSSPrivateKeyEntry>()) } throws
				DSSException("Token has been removed")
		}
		val sessionCache = unlockedWith(token)

		sign(repository(sessionCache)).shouldBeLeft().shouldBeInstanceOf<SigningError.SigningFailed>()

		sessionCache.get(card.id).shouldBeNull()
		verify(exactly = 1) { token.close() }
	}
})
