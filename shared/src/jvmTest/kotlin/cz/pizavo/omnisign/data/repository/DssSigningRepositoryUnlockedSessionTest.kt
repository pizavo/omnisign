package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.DssTokenService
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
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.service.SigningToken
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.platform.PasswordCallback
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
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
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
 * instead of failing the same way. A session that holds no key for the chosen certificate gives way
 * to a connection opened to the token for that signature alone, and is dropped, PIN refused or not, as that connection
 * closes, which logs the token out, even when it fails to close or the session was stored only meanwhile, so that
 * the next signature asks for the PIN instead of signing with a session no longer logged in. That connection is
 * opened with the token's stored PIN or one the user enters, never with an empty PIN, which SunPKCS11 would send
 * to `C_Login` on a slot not logged in. An unlock of the token that such a signature ends while it
 * logs in keeps no session either. A JVM error, such as a class the packaged Java runtime lacks, closes
 * and drops as an exception does, and a session whose keys cannot be read is handed back.
 *
 * The session holds the key of a PKCS#12 file, so that everything up to the token's signature runs
 * for real; the session's token is a MockK [AbstractSignatureTokenConnection] that signs through the
 * file or fails to sign, and so is the connection opened for one signature.
 */
class DssSigningRepositoryUnlockedSessionTest : FunSpec({

	val password = "test1234"
	val card = TokenInfo(
		id = "pkcs11-USB", name = "USB token", type = TokenType.PKCS11,
		path = "/lib/middleware.so", requiresPin = true, pkcs11SlotId = 1L,
	)

	/** A PKCS#12 file holding an EC key and a self-signed certificate for it, issued to [commonName]. */
	fun keystore(commonName: String = "OmniSign Test USB"): File {
		val keyPair = KeyPairGenerator.getInstance("EC")
			.apply { initialize(ECGenParameterSpec("secp256r1")) }
			.generateKeyPair()
		val subject = X500Name("CN=$commonName")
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

	/**
	 * A repository that discovers [card] alone, present, through [tokenService], reads stored PINs from
	 * [credentialStore], and borrows unlocked sessions from [sessionCache].
	 */
	fun repository(
		sessionCache: Pkcs11SessionCache,
		tokenService: TokenService = mockk(),
		credentialStore: CredentialStore = mockk(relaxed = true),
	): DssSigningRepository {
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(any()) } returns true
		coEvery { tokenService.hasOwnPinPad(any()) } returns false
		return DssSigningRepository(
			tokenService, mockk(), credentialStore, dssServiceFactory,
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

	/** Sign a fresh PDF at PAdES-B with the key of [card]'s session, held at [slotId], through [repository]. */
	suspend fun sign(
		repository: DssSigningRepository,
		slotId: Long? = card.pkcs11SlotId,
	): OperationResult<SigningResult> = repository.signDocument(
		SigningParameters(
			inputBytes = plainPdf(),
			inputName = "input.pdf",
			certificateAlias = pkcs11CertAlias(key.certificate.certificate, card),
			certificateSlotId = slotId,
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

	test("a session whose token stops signing with a JVM error is closed and dropped") {
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { sign(any<ToBeSigned>(), any<SignatureAlgorithm>(), any<DSSPrivateKeyEntry>()) } throws
				NoClassDefFoundError("sun/security/pkcs11/P11Signature")
		}
		val sessionCache = unlockedWith(token)

		sign(repository(sessionCache)).shouldBeLeft().shouldBeInstanceOf<SigningError.SigningFailed>()

		sessionCache.get(card.id).shouldBeNull()
		verify(exactly = 1) { token.close() }
	}

	test("a session is handed back once by each signature, whether its token signs or its keys cannot be read") {
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { sign(any<ToBeSigned>(), any<SignatureAlgorithm>(), any<DSSPrivateKeyEntry>()) } answers {
				fileToken.sign(firstArg<ToBeSigned>(), secondArg<SignatureAlgorithm>(), thirdArg<DSSPrivateKeyEntry>())
			}
		}
		val unreadable = mockk<DSSPrivateKeyEntry> {
			every { certificate } throws NoClassDefFoundError("sun/security/pkcs11/P11Key")
		}
		val sessionCache = mockk<Pkcs11SessionCache> {
			coEvery { borrow(card.id) } returnsMany listOf(
				Pkcs11SessionCache.CachedSession(token, listOf(unreadable)),
				Pkcs11SessionCache.CachedSession(token, listOf(key)),
			)
			coEvery { release(any(), any()) } just Runs
		}
		val repository = repository(sessionCache)

		sign(repository).shouldBeLeft()

		coVerify(exactly = 1) { sessionCache.release(card.id, token) }

		sign(repository).shouldBeRight()

		coVerify(exactly = 2) { sessionCache.release(card.id, token) }
	}

	test("a session is dropped as a connection opened to its token for one signature closes, and the PIN is asked") {
		val otherKey = Pkcs12SignatureToken(
			keystore("OmniSign Other USB"),
			KeyStore.PasswordProtection(password.toCharArray()),
		).keys.single()
		val kept = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val sessionCache = Pkcs11SessionCache().apply {
			put(card.id, Pkcs11SessionCache.CachedSession(kept, listOf(otherKey)))
		}
		val opened = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } returns listOf(key)
			every { sign(any<ToBeSigned>(), any<SignatureAlgorithm>(), any<DSSPrivateKeyEntry>()) } answers {
				fileToken.sign(firstArg<ToBeSigned>(), secondArg<SignatureAlgorithm>(), thirdArg<DSSPrivateKeyEntry>())
			}
		}
		val tokenService = mockk<TokenService> {
			coEvery { openSigningToken(card, any()) } returns mockk<SigningToken> {
				every { getDssToken() } returns opened
			}.right()
			coEvery { requestPin(card) } returns "1234".sensitive()
		}
		val credentialStore = mockk<CredentialStore> { every { getPassword(any(), any()) } returns null }
		val repository = repository(sessionCache, tokenService, credentialStore)

		sign(repository).shouldBeRight()

		verify(exactly = 1) { opened.close() }
		verify(exactly = 1) { kept.close() }
		sessionCache.get(card.id).shouldBeNull()

		sign(repository).shouldBeRight()

		coVerify(exactly = 2) { tokenService.requestPin(card) }
		coVerify(exactly = 2) { tokenService.openSigningToken(card, "1234".sensitive()) }
	}

	test("a session is dropped when its token refuses the PIN of a connection opened to it for one signature") {
		val otherKey = Pkcs12SignatureToken(
			keystore("OmniSign Other USB"),
			KeyStore.PasswordProtection(password.toCharArray()),
		).keys.single()
		val kept = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val sessionCache = Pkcs11SessionCache().apply {
			put(card.id, Pkcs11SessionCache.CachedSession(kept, listOf(otherKey)))
		}
		val refusing = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } throws DSSException("Bad password for PKCS11")
		}
		val tokenService = mockk<TokenService> {
			coEvery { openSigningToken(card, any()) } returns mockk<SigningToken> {
				every { getDssToken() } returns refusing
			}.right()
			coEvery { requestPin(card) } returns "0000".sensitive()
		}
		val credentialStore = mockk<CredentialStore> { every { getPassword(any(), any()) } returns null }

		sign(repository(sessionCache, tokenService, credentialStore)).shouldBeLeft()

		verify(exactly = 1) { refusing.close() }
		verify(exactly = 1) { kept.close() }
		sessionCache.get(card.id).shouldBeNull()
	}

	test("a session is dropped even when the connection opened to its token for one signature fails to close") {
		val otherKey = Pkcs12SignatureToken(
			keystore("OmniSign Other USB"),
			KeyStore.PasswordProtection(password.toCharArray()),
		).keys.single()
		val kept = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val sessionCache = Pkcs11SessionCache().apply {
			put(card.id, Pkcs11SessionCache.CachedSession(kept, listOf(otherKey)))
		}
		val opened = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } returns listOf(key)
			every { sign(any<ToBeSigned>(), any<SignatureAlgorithm>(), any<DSSPrivateKeyEntry>()) } answers {
				fileToken.sign(firstArg<ToBeSigned>(), secondArg<SignatureAlgorithm>(), thirdArg<DSSPrivateKeyEntry>())
			}
			every { close() } throws DSSException("Token has been removed")
		}
		val tokenService = mockk<TokenService> {
			coEvery { openSigningToken(card, any()) } returns mockk<SigningToken> {
				every { getDssToken() } returns opened
			}.right()
			coEvery { requestPin(card) } returns "1234".sensitive()
		}
		val credentialStore = mockk<CredentialStore> { every { getPassword(any(), any()) } returns null }

		sign(repository(sessionCache, tokenService, credentialStore)).shouldBeLeft()

		verify(exactly = 1) { kept.close() }
		sessionCache.get(card.id).shouldBeNull()
	}

	test("an unlock keeps no session when a signature closes a connection it opened to the token while it logs in") {
		val sessionCache = Pkcs11SessionCache()
		val opened = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } returns listOf(key)
			every { sign(any<ToBeSigned>(), any<SignatureAlgorithm>(), any<DSSPrivateKeyEntry>()) } answers {
				fileToken.sign(firstArg<ToBeSigned>(), secondArg<SignatureAlgorithm>(), thirdArg<DSSPrivateKeyEntry>())
			}
		}
		val tokenService = mockk<TokenService> {
			coEvery { openSigningToken(card, any()) } returns mockk<SigningToken> {
				every { getDssToken() } returns opened
			}.right()
			coEvery { requestPin(card) } returns "1234".sensitive()
		}
		val credentialStore = mockk<CredentialStore> { every { getPassword(any(), any()) } returns null }
		val repository = repository(sessionCache, tokenService, credentialStore)
		val unlocked = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns listOf(key) }
		val unlocking = DssTokenService(
			mockk<PasswordCallback>(),
			sessionCache = sessionCache,
			openPkcs11Token = { _, _ ->
				runBlocking { sign(repository).shouldBeRight() }
				unlocked
			},
		)

		unlocking.loadCertificates(card, "1234".sensitive()).shouldBeRight()

		verify(exactly = 1) { opened.close() }
		verify(exactly = 1) { unlocked.close() }
		sessionCache.get(card.id).shouldBeNull()
	}

	test("a session stored while a connection opened to its token for one signature closes is dropped") {
		val sessionCache = Pkcs11SessionCache()
		val stored = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val opened = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } returns listOf(key)
			every { sign(any<ToBeSigned>(), any<SignatureAlgorithm>(), any<DSSPrivateKeyEntry>()) } answers {
				fileToken.sign(firstArg<ToBeSigned>(), secondArg<SignatureAlgorithm>(), thirdArg<DSSPrivateKeyEntry>())
			}
			every { close() } answers {
				val session = Pkcs11SessionCache.CachedSession(stored, listOf(key))
				runBlocking { sessionCache.put(card.id, session, sessionCache.generation(card.id)) }
			}
		}
		val tokenService = mockk<TokenService> {
			coEvery { openSigningToken(card, any()) } returns mockk<SigningToken> {
				every { getDssToken() } returns opened
			}.right()
			coEvery { requestPin(card) } returns "1234".sensitive()
		}
		val credentialStore = mockk<CredentialStore> { every { getPassword(any(), any()) } returns null }

		sign(repository(sessionCache, tokenService, credentialStore)).shouldBeRight()

		verify(exactly = 1) { opened.close() }
		verify(exactly = 1) { stored.close() }
		sessionCache.get(card.id).shouldBeNull()
	}

	/**
	 * A cache that holds an unlocked session of [card] whose key is not [key], and a token service that opens a
	 * connection holding [key] at any slot and asks for the PIN `1234`.
	 */
	suspend fun sessionWithoutTheKey(): Pair<Pkcs11SessionCache, TokenService> {
		val otherKey = Pkcs12SignatureToken(
			keystore("OmniSign Other USB"),
			KeyStore.PasswordProtection(password.toCharArray()),
		).keys.single()
		val sessionCache = Pkcs11SessionCache().apply {
			put(card.id, Pkcs11SessionCache.CachedSession(mockk(relaxed = true), listOf(otherKey)))
		}
		val opened = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } returns listOf(key)
			every { sign(any<ToBeSigned>(), any<SignatureAlgorithm>(), any<DSSPrivateKeyEntry>()) } answers {
				fileToken.sign(firstArg<ToBeSigned>(), secondArg<SignatureAlgorithm>(), thirdArg<DSSPrivateKeyEntry>())
			}
		}
		val tokenService = mockk<TokenService> {
			coEvery { openSigningToken(any(), any()) } returns mockk<SigningToken> {
				every { getDssToken() } returns opened
			}.right()
			coEvery { requestPin(card) } returns "1234".sensitive()
		}
		return sessionCache to tokenService
	}

	test("a token whose session lacks the certificate is opened with the PIN the user enters, never an empty one") {
		val (sessionCache, tokenService) = sessionWithoutTheKey()
		val credentialStore = mockk<CredentialStore> { every { getPassword(any(), any()) } returns null }

		sign(repository(sessionCache, tokenService, credentialStore), slotId = 2L).shouldBeRight()

		coVerify(exactly = 0) { tokenService.openSigningToken(any(), null) }
		coVerify(exactly = 1) { tokenService.requestPin(card) }
		coVerify(exactly = 1) { tokenService.openSigningToken(card.copy(pkcs11SlotId = 2L), "1234".sensitive()) }
	}

	test("a token whose session lacks the certificate is opened with its stored PIN, and no PIN is asked") {
		val (sessionCache, tokenService) = sessionWithoutTheKey()
		val credentialStore = mockk<CredentialStore> {
			every { getPassword(any(), card.id) } returns "4321".sensitive()
		}

		sign(repository(sessionCache, tokenService, credentialStore), slotId = 2L).shouldBeRight()

		coVerify(exactly = 0) { tokenService.openSigningToken(any(), null) }
		coVerify(exactly = 0) { tokenService.requestPin(any()) }
		coVerify(exactly = 1) { tokenService.openSigningToken(card.copy(pkcs11SlotId = 2L), "4321".sensitive()) }
	}

	test("a session is dropped when a JVM error stops a connection opened to its token from reading the keys") {
		val (sessionCache, tokenService) = sessionWithoutTheKey()
		val kept = checkNotNull(sessionCache.get(card.id)).token
		val opened = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } throws NoClassDefFoundError("sun/security/pkcs11/P11KeyStore")
		}
		coEvery { tokenService.openSigningToken(any(), any()) } returns mockk<SigningToken> {
			every { getDssToken() } returns opened
		}.right()
		val credentialStore = mockk<CredentialStore> { every { getPassword(any(), any()) } returns null }

		sign(repository(sessionCache, tokenService, credentialStore)).shouldBeLeft()

		verify(exactly = 1) { opened.close() }
		verify(exactly = 1) { kept.close() }
		sessionCache.get(card.id).shouldBeNull()
	}
})
