package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlin.time.Instant

/**
 * Verifies which certificates [allowedBy] leaves in a listing, and that each stands there under the alias the
 * server allows, which is the only one a sign request may name.
 */
class AllowedCertificatesTest : FunSpec({

	/** A certificate listed under [alias], which [others] name too. */
	fun certificate(alias: String, vararg others: String) = AvailableCertificateInfo(
		alias = alias,
		subjectDN = "CN=Seal",
		issuerDN = "CN=CA",
		validFrom = Instant.parse("2024-01-01T00:00:00Z"),
		validTo = Instant.parse("2027-01-01T00:00:00Z"),
		tokenType = "PKCS11",
		otherAliases = others.toSet(),
	)

	test("a certificate is listed when its alias is allowed, and left out when it is not") {
		val seal = certificate("Seal-1f@pkcs11-A")

		listOf(seal, certificate("Personal-2@windows-my")).allowedBy(listOf("Seal-1f@pkcs11-A")) shouldBe listOf(seal)
	}

	test("a certificate allowed by an alias that names it too is listed under that one") {
		val seal = certificate("certificate-1f@pkcs11-A", "-1f@pkcs11-A", "certificate-1f.3fa9c0d1@pkcs11-A")

		listOf(seal).allowedBy(listOf("-1f@pkcs11-A")) shouldBe listOf(seal.copy(alias = "-1f@pkcs11-A"))
		listOf(seal).allowedBy(listOf("certificate-1f.3fa9c0d1@pkcs11-A")).map { it.alias } shouldBe
			listOf("certificate-1f.3fa9c0d1@pkcs11-A")
	}

	test("a certificate allowed by both keeps the alias it is listed under") {
		val seal = certificate("certificate-1f@pkcs11-A", "-1f@pkcs11-A")

		listOf(seal).allowedBy(listOf("-1f@pkcs11-A", "certificate-1f@pkcs11-A")) shouldBe listOf(seal)
	}

	test("an alias that two certificates share, and that so names neither, allows none of them") {
		listOf(certificate("Seal-1f.3fa9c0d1@pkcs11-A"), certificate("Seal-1f.77b2e04c@pkcs11-A"))
			.allowedBy(listOf("Seal-1f@pkcs11-A")).shouldBeEmpty()
	}
})
