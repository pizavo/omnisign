package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import eu.europa.esig.dss.token.DSSPrivateKeyEntry
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * Verifies how [DssTokenService] unlocks a PKCS#11 token: it reads the token's keys in one login with the PIN, holds
 * the logged-in session in the [Pkcs11SessionCache], lists the token again from that session without asking for a
 * PIN, and wipes its copy of the PIN once the keys are read; a token that refuses the PIN is closed, and no session
 * is held for it. The token is a MockK [AbstractSignatureTokenConnection] that the service opens through its token
 * factory, which hands the test the PIN protection the service logs in with.
 */
class DssTokenServiceUnlockTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-UNLOCK", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
	)

	/**
	 * A token service that opens [token] for every PKCS#11 token, adding the PIN protection it logs in with to
	 * [protections], holds unlocked sessions in [cache], and asks [passwordCallback] for a PIN.
	 */
	fun service(
		token: AbstractSignatureTokenConnection,
		cache: Pkcs11SessionCache,
		protections: MutableList<KeyStore.PasswordProtection>,
		passwordCallback: PasswordCallback = mockk(),
	) = DssTokenService(
		passwordCallback,
		sessionCache = cache,
		openPkcs11Token = { _, protection -> token.also { protections += protection } },
	)

	/** A private-key entry whose certificate is a self-signed one for [commonName]. */
	fun keyOf(commonName: String): DSSPrivateKeyEntry {
		val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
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
		val certificateToken = CertificateToken(JcaX509CertificateConverter().getCertificate(holder))
		return mockk<DSSPrivateKeyEntry> { every { certificate } returns certificateToken }
	}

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

	test("a token already unlocked is listed from its session with no PIN asked for, as none would be checked") {
		val protections = mutableListOf<KeyStore.PasswordProtection>()
		val key = keyOf("Card Holder")
		val token = mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns listOf(key) }
		val passwordCallback = mockk<PasswordCallback> { every { requestPassword(any(), any()) } returns "0000" }
		val service = service(token, Pkcs11SessionCache(), protections, passwordCallback)

		service.loadCertificates(card, "1234").shouldBeRight()
		val listed = service.loadCertificates(card, null).shouldBeRight()

		listed.map { it.alias } shouldBe listOf(pkcs11CertAlias(key.certificate.certificate, card))
		verify(exactly = 0) { passwordCallback.requestPassword(any(), any()) }
		protections.size shouldBe 1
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
