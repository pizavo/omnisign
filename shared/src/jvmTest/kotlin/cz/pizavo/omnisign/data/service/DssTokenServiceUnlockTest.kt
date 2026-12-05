package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.security.KeyStore

/**
 * Verifies how [DssTokenService] unlocks a PKCS#11 token: it reads the token's keys in one login with the PIN, holds
 * the logged-in session in the [Pkcs11SessionCache], lists the token again from that session, and wipes its copy of
 * the PIN once the keys are read; a token that refuses the PIN is closed, and no session is held for it. The token is
 * a MockK [AbstractSignatureTokenConnection] that the service opens through its token factory, which hands the test
 * the PIN protection the service logs in with.
 */
class DssTokenServiceUnlockTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-UNLOCK", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
	)

	/**
	 * A token service that opens [token] for every PKCS#11 token, adding the PIN protection it logs in with to
	 * [protections], and holds unlocked sessions in [cache].
	 */
	fun service(
		token: AbstractSignatureTokenConnection,
		cache: Pkcs11SessionCache,
		protections: MutableList<KeyStore.PasswordProtection>,
	) = DssTokenService(
		mockk<PasswordCallback>(),
		sessionCache = cache,
		openPkcs11Token = { _, protection -> token.also { protections += protection } },
	)

	test("unlocking reads the keys with the PIN, holds the session, and then wipes the PIN") {
		val protections = mutableListOf<KeyStore.PasswordProtection>()
		val pinsAtRead = mutableListOf<String>()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } answers {
				pinsAtRead += protections.single().password.concatToString()
				emptyList()
			}
		}
		val cache = Pkcs11SessionCache()

		service(token, cache, protections).loadCertificates(card, "1234").shouldBeRight()

		pinsAtRead shouldBe listOf("1234")
		protections.single().isDestroyed shouldBe true
		cache.get(card.id)?.token shouldBe token
		verify(exactly = 0) { token.close() }
	}

	test("an unlocked token is listed again from its session, with no second login") {
		val protections = mutableListOf<KeyStore.PasswordProtection>()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }
		val service = service(token, Pkcs11SessionCache(), protections)

		service.loadCertificates(card, "1234").shouldBeRight()
		service.loadCertificates(card, "1234").shouldBeRight()

		protections.size shouldBe 1
		verify(exactly = 1) { token.keys }
	}

	test("a token that refuses the PIN is closed, holds no session, and its PIN is wiped") {
		val protections = mutableListOf<KeyStore.PasswordProtection>()
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } throws DSSException("Bad password for PKCS11")
		}
		val cache = Pkcs11SessionCache()

		service(token, cache, protections).loadCertificates(card, "0000").shouldBeLeft().details shouldBe
			"Bad password for PKCS11"

		verify(exactly = 1) { token.close() }
		cache.get(card.id).shouldBeNull()
		protections.single().isDestroyed shouldBe true
	}

	test("a token that cannot be closed after refusing the PIN still reports why it refused") {
		val protections = mutableListOf<KeyStore.PasswordProtection>()
		val token = mockk<AbstractSignatureTokenConnection> {
			every { keys } throws DSSException("Bad password for PKCS11")
			every { close() } throws IllegalStateException("The provider could not be removed")
		}

		val error = service(token, Pkcs11SessionCache(), protections).loadCertificates(card, "0000").shouldBeLeft()

		error.details shouldBe "Bad password for PKCS11"
		error.cause?.suppressed?.map { it.message } shouldBe listOf("The provider could not be removed")
		protections.single().isDestroyed shouldBe true
	}
})
