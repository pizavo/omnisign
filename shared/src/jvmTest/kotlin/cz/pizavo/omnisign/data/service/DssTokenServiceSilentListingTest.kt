package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking

/**
 * Verifies that [DssTokenService] closes a PKCS#11 token it lists without prompting, whether its keys can be read or
 * not, so that a listing that fails, as on a stale PIN, leaves no provider or session behind; and that a token that
 * cannot be closed then still reports why its keys could not be read. Closing the listing logs the token out, so a
 * session that an unlock stored meanwhile is dropped from the [Pkcs11SessionCache], even when a JVM error ends the
 * listing; a keystore file's listing drops none, and the error of one that cannot be read names the file and says
 * why. The token is a MockK [AbstractSignatureTokenConnection] that the
 * service opens through its token factory.
 */
class DssTokenServiceSilentListingTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-SILENT", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
	)

	/** A token service that opens [token] for every PKCS#11 token. */
	fun service(token: AbstractSignatureTokenConnection) = DssTokenService(
		mockk<PasswordCallback>(),
		openPkcs11Token = { _, _ -> token },
	)

	test("a token listed without prompting is closed once its keys are read") {
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }

		service(token).loadCertificatesSilent(card, "1234".sensitive()).shouldBeRight().shouldBeEmpty()

		verify(exactly = 1) { token.close() }
	}

	test("a token whose keys cannot be read without prompting is closed, and the error says why") {
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } throws DSSException("Bad password for PKCS11")
		}

		service(token).loadCertificatesSilent(card, "0000".sensitive()).shouldBeLeft().details shouldBe
			"Bad password for PKCS11"

		verify(exactly = 1) { token.close() }
	}

	test("a token that cannot be closed after its keys could not be read still reports why they could not") {
		val token = mockk<AbstractSignatureTokenConnection> {
			every { keys } throws DSSException("Bad password for PKCS11")
			every { close() } throws IllegalStateException("The provider could not be removed")
		}

		val error = service(token).loadCertificatesSilent(card, "0000".sensitive()).shouldBeLeft()

		error.details shouldBe "Bad password for PKCS11"
		error.cause?.suppressed?.map { it.message } shouldBe listOf("The provider could not be removed")
		verify(exactly = 1) { token.close() }
	}

	test("a session an unlock stores while the token is listed without prompting is dropped as the listing closes") {
		val kept = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val listing = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }
		val cache = Pkcs11SessionCache()
		val service = DssTokenService(
			mockk<PasswordCallback>(),
			sessionCache = cache,
			openPkcs11Token = { _, _ ->
				runBlocking { cache.put(card.id, Pkcs11SessionCache.CachedSession(kept, emptyList())) }
				listing
			},
		)

		service.loadCertificatesSilent(card, "1234".sensitive()).shouldBeRight()

		verify(exactly = 1) { listing.close() }
		verify(exactly = 1) { kept.close() }
		cache.get(card.id).shouldBeNull()
	}

	test("a session an unlock stores meanwhile is dropped too when a JVM error ends the listing, which is thrown on") {
		val kept = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val listing = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } throws NoClassDefFoundError("sun/security/pkcs11/P11KeyStore")
		}
		val cache = Pkcs11SessionCache()
		val service = DssTokenService(
			mockk<PasswordCallback>(),
			sessionCache = cache,
			openPkcs11Token = { _, _ ->
				runBlocking { cache.put(card.id, Pkcs11SessionCache.CachedSession(kept, emptyList())) }
				listing
			},
		)

		shouldThrow<NoClassDefFoundError> { service.loadCertificatesSilent(card, "1234".sensitive()) }

		verify(exactly = 1) { listing.close() }
		verify(exactly = 1) { kept.close() }
		cache.get(card.id).shouldBeNull()
	}

	test("a keystore file listed without prompting drops no session from the cache, not even one under its id") {
		val kept = mockk<AbstractSignatureTokenConnection>(relaxed = true)
		val cache = Pkcs11SessionCache().apply {
			put("file-SILENT", Pkcs11SessionCache.CachedSession(kept, emptyList()))
		}
		val keystore = card.copy(id = "file-SILENT", type = TokenType.FILE, path = null)

		DssTokenService(mockk<PasswordCallback>(), sessionCache = cache)
			.loadCertificatesSilent(keystore, "1234".sensitive())

		verify(exactly = 0) { kept.close() }
		cache.get("file-SILENT")?.token shouldBe kept
	}

	test("a keystore file that cannot be read is named in the error's details with the reason") {
		val folder = tempdir().path
		val keystore = card.copy(id = "file-SILENT", type = TokenType.FILE, path = folder)

		val error = DssTokenService(mockk<PasswordCallback>())
			.loadCertificatesSilent(keystore, "1234".sensitive()).shouldBeLeft()

		error.details.shouldNotBeNull() shouldMatch Regex("${Regex.escape(folder)} \\(.+\\)")
	}
})
