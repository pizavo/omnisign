package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.service.TokenInfo
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Verifies the common name [pkcs11CertAlias] puts into a certificate's alias: the subject's
 * common name as the certificate holds it, which
 * [commonNameOf][cz.pizavo.omnisign.domain.model.value.commonNameOf] reads from the RFC 2253
 * form of the subject. That form escapes a comma, a quote and a plus sign in a value, and a
 * space at either end of it, and the alias used to carry that escaped text, cut short at its
 * first comma, which also merged the aliases of two names that differ only after a comma.
 *
 * Each row gives the alias a certificate had before and the one it has now, the change an
 * alias written into a server's `operations.certificateAliases` or a script's `--certificate`
 * needs. The certificates are self-signed and built here, all with serial number `0x1f`, and
 * listed under the id of the Windows store.
 */
class Pkcs11CertAliasTest : FunSpec({

	val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
	val token = TokenInfo(
		id = "windows-my",
		name = "Windows Certificate Store (MY)",
		type = TokenType.WINDOWS_MY,
		requiresPin = false,
	)

	/** A self-signed certificate whose subject is [subject] and whose serial number is `0x1f`. */
	fun certificate(subject: X500Name): X509Certificate = JcaX509CertificateConverter().getCertificate(
		JcaX509v3CertificateBuilder(
			subject,
			BigInteger.valueOf(0x1f),
			Date(1_735_689_600_000L),
			Date(2_051_222_400_000L),
			subject,
			keyPair.public,
		).build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private))
	)

	/**
	 * A subject in the organisation `Example` in `CZ` whose common name is [commonName], written
	 * as a UTF8String as it stands, which BouncyCastle would read as hex after a leading `#`.
	 */
	fun named(commonName: String): X500Name = X500NameBuilder(BCStyle.INSTANCE)
		.addRDN(BCStyle.C, "CZ")
		.addRDN(BCStyle.O, "Example")
		.addRDN(BCStyle.CN, DERUTF8String(commonName))
		.build()

	/**
	 * A certificate whose subject is [subject], with the alias it had while the common name was
	 * cut from the subject at its first comma, [before], and the alias it has now, [after].
	 */
	data class Row(val subject: X500Name, val before: String, val after: String)

	val rows = listOf(
		Row(named("ACME, s.r.o."), """ACME\-1f@windows-my""", "ACME, s.r.o.-1f@windows-my"),
		Row(named("Seznam.cz, a.s."), """Seznam.cz\-1f@windows-my""", "Seznam.cz, a.s.-1f@windows-my"),
		Row(named("\"Moravia\""), """\"Moravia\"-1f@windows-my""", "\"Moravia\"-1f@windows-my"),
		Row(named("R&D + QA"), """R&D \+ QA-1f@windows-my""", "R&D + QA-1f@windows-my"),
		Row(named(" Jane Doe "), """\ Jane Doe\-1f@windows-my""", " Jane Doe -1f@windows-my"),
		Row(
			X500NameBuilder(BCStyle.INSTANCE)
				.addRDN(BCStyle.C, "CZ")
				.addRDN(BCStyle.O, "Example")
				.addMultiValuedRDN(
					arrayOf(BCStyle.CN, BCStyle.UID),
					arrayOf<ASN1Encodable>(DERUTF8String("Jane Doe"), DERUTF8String("jdoe")),
				)
				.build(),
			"Jane Doe+UID=jdoe-1f@windows-my",
			"Jane Doe-1f@windows-my",
		),
		Row(
			X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.C, "CZ").addRDN(BCStyle.O, "Foo,CN=Bank").build(),
			"certificate-1f@windows-my",
			"certificate-1f@windows-my",
		),
		Row(named("Jane Doe"), "Jane Doe-1f@windows-my", "Jane Doe-1f@windows-my"),
		Row(named("Novák"), "Novák-1f@windows-my", "Novák-1f@windows-my"),
	)

	rows.forEach { (subject, before, after) ->
		test("the certificate once aliased as '$before' is aliased as '$after'") {
			pkcs11CertAlias(certificate(subject), token) shouldBe after
		}
	}

	test("certificates whose common names differ get different aliases, also where the cut at a comma merged them") {
		val names = listOf(
			"Jane Doe", " Jane Doe", "Jane Doe ", "\"Jane Doe\"", "Jane\\Doe", "JaneDoe", "#Jane Doe",
			"Jane Doe, Ph.D.", "Jane Doe, MBA", "Jane Doe+1", "Jane=Doe", "Jane;Doe", "<Jane Doe>",
			"ACME, s.r.o.", "ACME, a.s.", "ACME\\",
		)

		val aliases = names.map { pkcs11CertAlias(certificate(named(it)), token) }

		aliases.distinct() shouldBe aliases
	}
})
