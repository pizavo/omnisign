package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.service.TokenInfo
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.asn1.DERUniversalString
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date

/**
 * Verifies the aliases [CertificateAliases] gives the certificates of one token: the one each has always had,
 * unless another certificate of the token has it too, in which case each of the two has a fingerprint in it; and
 * which certificate an alias saved earlier names among them ([namedBy]), a shared one being refused with an error
 * that lists the certificates that have it.
 *
 * The certificates are built here, all with serial number `0x1f` where none is given, and signed with one key.
 */
class CertificateAliasesTest : FunSpec({

	val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
	val card = TokenInfo(id = "pkcs11-5A3C", name = "Card", type = TokenType.PKCS11, path = "/lib/middleware.so")

	/** A name with the common name [commonName], or with none when it is null, in the organisation [organisation]. */
	fun name(commonName: ASN1Encodable?, organisation: String): X500Name = X500NameBuilder(BCStyle.INSTANCE)
		.addRDN(BCStyle.O, organisation)
		.apply { commonName?.let { addRDN(BCStyle.CN, it) } }
		.build()

	/** A certificate for the holder [commonName], issued by the authority [issuer] with the serial number [serial]. */
	fun certificate(commonName: ASN1Encodable?, issuer: String, serial: Long = 0x1f): X509Certificate =
		JcaX509CertificateConverter().getCertificate(
			JcaX509v3CertificateBuilder(
				name(DERUTF8String(issuer), "Authority"),
				BigInteger.valueOf(serial),
				Date(1_735_689_600_000L),
				Date(2_051_222_400_000L),
				name(commonName, "Example"),
				keyPair.public,
			).build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private))
		)

	/** The SHA-256 fingerprint of [encoded], in hexadecimal digits. */
	fun wholeFingerprintOf(encoded: ByteArray): String =
		MessageDigest.getInstance("SHA-256").digest(encoded).toHexString()

	/** The first eight digits of the SHA-256 fingerprint of [certificate]. */
	fun fingerprintOf(certificate: X509Certificate): String = wholeFingerprintOf(certificate.encoded).take(8)

	/**
	 * [encoded], a certificate issued by `CA 000000`, with [number] in the place of these six digits. Its signature is
	 * not valid any more, which no alias depends on.
	 */
	fun variantOf(encoded: ByteArray, number: Int): ByteArray = encoded.copyOf().also {
		val digits = String(encoded, Charsets.ISO_8859_1).indexOf("CA 000000") + "CA ".length
		number.toString().padStart(6, '0').encodeToByteArray().copyInto(it, digits)
	}

	/** Two certificates for `Jan` from two issuers whose fingerprints begin with the same eight digits. */
	fun certificatesWithFingerprintsAlike(): List<X509Certificate> {
		val encoded = certificate(DERUTF8String("Jan"), "CA 000000").encoded
		val seen = HashMap<String, Int>()
		val (first, second) = (0 until 1_000_000).firstNotNullOf { number ->
			seen.put(wholeFingerprintOf(variantOf(encoded, number)).take(8), number)?.let { it to number }
		}
		val factory = CertificateFactory.getInstance("X.509")
		return listOf(first, second)
			.map { factory.generateCertificate(variantOf(encoded, it).inputStream()) as X509Certificate }
	}

	/** The text "Jan" as a UniversalString. */
	val universalJan = DERUniversalString("0000004a000000610000006e".hexToByteArray())
	val janOfFirst = certificate(DERUTF8String("Jan"), "First CA")
	val janOfSecond = certificate(DERUTF8String("Jan"), "Second CA")

	test("certificates whose aliases differ keep them as they have always been") {
		val renewed = certificate(DERUTF8String("Jan"), "First CA", serial = 0x20)

		val aliases = CertificateAliases.of(listOf(janOfFirst, renewed), card)

		aliases.map { it.listed } shouldBe listOf("Jan-1f@pkcs11-5A3C", "Jan-20@pkcs11-5A3C")
		aliases.flatMap { it.shared }.shouldBeEmpty()
	}

	test("two certificates of different issuers that share an alias get a fingerprint each, and no other one does") {
		val other = certificate(DERUTF8String("Eva"), "First CA")

		val aliases = CertificateAliases.of(listOf(janOfFirst, other, janOfSecond), card)

		aliases.map { it.listed } shouldBe listOf(
			"Jan-1f.${fingerprintOf(janOfFirst)}@pkcs11-5A3C",
			"Eva-1f@pkcs11-5A3C",
			"Jan-1f.${fingerprintOf(janOfSecond)}@pkcs11-5A3C",
		)
		aliases.map { it.shared } shouldBe
			listOf(setOf("Jan-1f@pkcs11-5A3C"), emptySet(), setOf("Jan-1f@pkcs11-5A3C"))
		aliases.map { it.issuer } shouldBe listOf("First CA", "First CA", "Second CA")
	}

	test("a certificate found twice, as in two slots, shares its alias with no other one") {
		CertificateAliases.of(listOf(janOfFirst, janOfFirst), card).map { it.listed to it.shared } shouldBe
			List(2) { "Jan-1f@pkcs11-5A3C" to emptySet<String>() }
	}

	test("a certificate with an empty common name is listed as one without any, and its earlier alias still names it") {
		val nameless = certificate(DERUTF8String(""), "First CA")

		val aliases = CertificateAliases.of(listOf(janOfFirst, nameless), card)

		aliases.last().listed shouldBe "certificate-1f@pkcs11-5A3C"
		listOf(janOfFirst, nameless).zip(aliases).namedBy("-1f@pkcs11-5A3C") { it.second }
			.shouldBeRight()?.first shouldBe nameless
	}

	test("a common name stored as a UniversalString stands in the alias as text, and the earlier alias still names it") {
		val encoded = certificate(universalJan, "First CA")
		val earlier = "#1c0c0000004a000000610000006e-1f@pkcs11-5A3C"

		val aliases = CertificateAliases.of(listOf(encoded), card).single()

		aliases.listed shouldBe "Jan-1f@pkcs11-5A3C"
		aliases.others shouldContainExactlyInAnyOrder
			listOf(earlier, "Jan-1f.${fingerprintOf(encoded)}@pkcs11-5A3C")
	}

	test("a saved alias keeps naming the certificate it named before another one's name was read as text") {
		val certificates = listOf(certificate(universalJan, "Second CA"), janOfFirst)
		val aliases = CertificateAliases.of(certificates, card)

		aliases.map { it.listed }.distinct().size shouldBe 2
		aliases.map { "Jan-1f@pkcs11-5A3C" == it.listed } shouldBe listOf(false, false)
		certificates.zip(aliases).namedBy("Jan-1f@pkcs11-5A3C") { it.second }.shouldBeRight()?.first shouldBe janOfFirst
	}

	test("a saved alias keeps naming the certificate without a common name beside one with an empty name") {
		val certificates = listOf(certificate(DERUTF8String(""), "First CA"), certificate(null, "First CA"))
		val named = certificates.zip(CertificateAliases.of(certificates, card))

		named.namedBy("certificate-1f@pkcs11-5A3C") { it.second }.shouldBeRight()?.first shouldBe certificates.last()
		named.namedBy("-1f@pkcs11-5A3C") { it.second }.shouldBeRight()?.first shouldBe certificates.first()
	}

	test("an alias that two certificates share now or shared earlier names neither, and the error lists them") {
		val certificates = listOf(janOfFirst, janOfSecond)
		val encoded = listOf(certificate(universalJan, "First CA"), certificate(universalJan, "Second CA"))

		certificates.zip(CertificateAliases.of(certificates, card)).namedBy("Jan-1f@pkcs11-5A3C") { it.second }
			.shouldBeLeft() shouldBe SigningError.aliasNotUnique(
				"Jan-1f@pkcs11-5A3C",
				"Jan-1f.${fingerprintOf(janOfFirst)}@pkcs11-5A3C (First CA); " +
					"Jan-1f.${fingerprintOf(janOfSecond)}@pkcs11-5A3C (Second CA)",
			)
		listOf("Jan-1f@pkcs11-5A3C", "#1c0c0000004a000000610000006e-1f@pkcs11-5A3C").forEach { alias ->
			encoded.zip(CertificateAliases.of(encoded, card)).namedBy(alias) { it.second }.shouldBeLeft()
				.shouldBe(
					SigningError.aliasNotUnique(
						alias,
						encoded.zip(listOf("First CA", "Second CA")).joinToString("; ") { (certificate, issuer) ->
							"Jan-1f.${fingerprintOf(certificate)}@pkcs11-5A3C ($issuer)"
						},
					)
				)
		}
	}

	test("an alias that an earlier version gave one certificate and that another one has by its name names neither") {
		val earlier = "#1c0c0000004a000000610000006e-1f@pkcs11-5A3C"
		val certificates = listOf(
			certificate(universalJan, "First CA"),
			certificate(DERUTF8String("#1c0c0000004a000000610000006e"), "Second CA"),
		)
		val aliases = CertificateAliases.of(certificates, card)

		aliases.map { it.listed } shouldBe listOf(
			"Jan-1f@pkcs11-5A3C",
			"#1c0c0000004a000000610000006e-1f.${fingerprintOf(certificates.last())}@pkcs11-5A3C",
		)
		aliases.map { it.shared } shouldBe List(2) { setOf(earlier) }
		certificates.zip(aliases).namedBy(earlier) { it.second }.shouldBeLeft() shouldBe
			SigningError.aliasNotUnique(
				earlier, "${aliases.first().listed} (First CA); ${aliases.last().listed} (Second CA)",
			)
	}

	test("an alias with a line break in it names its certificate in the form a list shows, too") {
		val broken = certificate(DERUTF8String("Jan\nSubject: Eva"), "First CA")
		val shown = "Jan\\u000aSubject: Eva-1f@pkcs11-5A3C"
		val alone = CertificateAliases.of(listOf(janOfFirst, broken), card)

		alone.last().listed shouldBe "Jan\nSubject: Eva-1f@pkcs11-5A3C"
		for (alias in listOf(alone.last().listed, shown)) {
			listOf(janOfFirst, broken).zip(alone).namedBy(alias) { it.second }.shouldBeRight()?.first shouldBe broken
		}
	}

	test("the shown form of an alias names the certificate that really has it, or none when two are shown alike") {
		val broken = certificate(DERUTF8String("Jan\nSubject: Eva"), "First CA")
		val brokenToo = certificate(DERUTF8String("Jan\nSubject: Eva"), "Second CA")
		val written = certificate(DERUTF8String("Jan\\u000aSubject: Eva"), "First CA")
		val shown = "Jan\\u000aSubject: Eva-1f@pkcs11-5A3C"

		val withWritten = listOf(broken, written)
		withWritten.zip(CertificateAliases.of(withWritten, card)).namedBy(shown) { it.second }
			.shouldBeRight()?.first shouldBe written
		val both = listOf(broken, brokenToo)
		val aliases = both.zip(CertificateAliases.of(both, card))
		aliases.namedBy(shown) { it.second }.shouldBeLeft()
		aliases.namedBy("Jan\\u000aSubject: Eva-1f.${fingerprintOf(brokenToo)}@pkcs11-5A3C") { it.second }
			.shouldBeRight()?.first shouldBe brokenToo
	}

	test("two certificates whose fingerprints begin alike are told apart by the whole ones") {
		val certificates = certificatesWithFingerprintsAlike()
		val digits = fingerprintOf(certificates.first())
		val aliases = CertificateAliases.of(certificates, card)

		aliases.map { it.listed } shouldBe
			certificates.map { "Jan-1f.${wholeFingerprintOf(it.encoded)}@pkcs11-5A3C" }
		aliases.map { it.shared } shouldBe
			List(2) { setOf("Jan-1f@pkcs11-5A3C", "Jan-1f.$digits@pkcs11-5A3C") }
		certificates.zip(aliases).namedBy("Jan-1f.$digits@pkcs11-5A3C") { it.second }.shouldBeLeft()
		certificates.zip(aliases).namedBy(aliases.last().listed) { it.second }
			.shouldBeRight()?.first shouldBe certificates.last()
	}

	test("each alias with a fingerprint names its own certificate, also once the other one is gone") {
		val both = listOf(janOfFirst, janOfSecond)
		val aliasOfSecond = CertificateAliases.of(both, card).last().listed

		both.zip(CertificateAliases.of(both, card)).namedBy(aliasOfSecond) { it.second }
			.shouldBeRight()?.first shouldBe janOfSecond
		listOf(janOfSecond).zip(CertificateAliases.of(listOf(janOfSecond), card)).namedBy(aliasOfSecond) { it.second }
			.shouldBeRight()?.first shouldBe janOfSecond
		listOf(janOfFirst).zip(CertificateAliases.of(listOf(janOfFirst), card)).namedBy(aliasOfSecond) { it.second }
			.shouldBeRight() shouldBe null
	}
})
