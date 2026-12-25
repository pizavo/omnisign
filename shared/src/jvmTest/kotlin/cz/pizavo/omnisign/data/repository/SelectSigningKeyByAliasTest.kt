package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.service.fingerprintOf
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.service.TokenInfo
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.token.DSSPrivateKeyEntry
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import java.math.BigInteger
import java.security.cert.X509Certificate
import javax.security.auth.x500.X500Principal

/**
 * Verifies which of a token's keys [selectSigningKeyByAlias] picks: the one whose certificate the alias names, never
 * the first one in its place, and none when the alias names the certificates of two; or the one with the fingerprint
 * given, whatever the alias names.
 */
class SelectSigningKeyByAliasTest : FunSpec({

	val card = TokenInfo(id = "pkcs11-XYZ", name = "Card", type = TokenType.PKCS11)

	/** A key whose certificate [issuer] issued to `CN=User` with the serial number [serial]. */
	fun key(issuer: String, serial: Long): DSSPrivateKeyEntry {
		val x509 = mockk<X509Certificate> {
			every { subjectX500Principal } returns X500Principal("CN=User")
			every { issuerX500Principal } returns X500Principal("CN=$issuer")
			every { serialNumber } returns BigInteger.valueOf(serial)
			every { encoded } returns "$issuer $serial".encodeToByteArray()
		}
		val token = mockk<CertificateToken> { every { certificate } returns x509 }
		return mockk<DSSPrivateKeyEntry> { every { certificate } returns token }
	}

	val expired = key("CA", 100)
	val valid = key("CA", 200)
	val ofOtherIssuer = key("Other CA", 200)

	test("the serial number picks the key of a renewed certificate beside its predecessor") {
		selectSigningKeyByAlias(listOf(expired, valid), "User-c8@pkcs11-XYZ", card).shouldBeRight() shouldBe valid
	}

	test("an alias that names no certificate picks no key rather than the first one") {
		selectSigningKeyByAlias(listOf(expired), "User-ff@pkcs11-XYZ", card).shouldBeRight() shouldBe null
	}

	test("without an alias, the first key is picked, or none of a token without keys") {
		selectSigningKeyByAlias(listOf(expired, valid), null, card).shouldBeRight() shouldBe expired
		selectSigningKeyByAlias(emptyList(), null, card).shouldBeRight() shouldBe null
	}

	test("an alias that names the certificates of two issuers picks neither key") {
		val error = selectSigningKeyByAlias(listOf(valid, ofOtherIssuer), "User-c8@pkcs11-XYZ", card).shouldBeLeft()

		error.shouldBeInstanceOf<SigningError.InvalidParameters>().text.shouldBeInstanceOf<LocalizableText.Keyed>()
			.key shouldBe MessageKey.SIGNING_ALIAS_NOT_UNIQUE
	}

	test("a fingerprint picks its certificate's key whatever the alias names, and no key when it is not there") {
		val fingerprint = fingerprintOf(ofOtherIssuer.certificate.certificate)

		for (alias in listOf("User-c8@pkcs11-XYZ", "User-64@pkcs11-XYZ", null)) {
			selectSigningKeyByAlias(listOf(expired, valid, ofOtherIssuer), alias, card, fingerprint)
				.shouldBeRight() shouldBe ofOtherIssuer
			selectSigningKeyByAlias(listOf(expired, valid), alias, card, fingerprint).shouldBeRight() shouldBe null
		}
	}
})
