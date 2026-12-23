package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.util.Date
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/**
 * Deterministic, native-free contract checks for [parseProbeCertificates]: it must consider
 * only well-formed `CERT` lines, never throw, and silently drop everything else (token
 * identity output, stray logging, malformed or non-certificate payloads), and it reads the Base64
 * of a certificate and its label with or without the padding.
 */
class ParseProbeCertificatesTest : FunSpec({

	/** The DER of a self-signed certificate for [commonName]. */
	fun der(commonName: String): ByteArray {
		val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
		val subject = X500Name("CN=$commonName")
		val now = Clock.System.now()
		return JcaX509v3CertificateBuilder(
			subject,
			BigInteger.ONE,
			Date(now.minus(1.days).toEpochMilliseconds()),
			Date(now.plus(1.days).toEpochMilliseconds()),
			subject,
			keyPair.public,
		).build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)).encoded
	}

	test("ignores token-identity lines and blank output") {
		parseProbeCertificates("VP-SafeNet\t3D592EB075CF7A6E\t0\n\n").shouldBeEmpty()
		parseProbeCertificates("").shouldBeEmpty()
	}

	test("drops CERT lines that do not have exactly five tab-separated fields") {
		parseProbeCertificates("CERT\t0\tdeadbeef").shouldBeEmpty()
	}

	test("reads the certificate and its label with the padding of their Base64 or without it") {
		val padded = generateSequence { Base64.encode(der("Card")) }.first { it.endsWith("=") }

		val certificates = parseProbeCertificates(
			"CERT\t7\tab\tbGFiZWw=\t$padded\nCERT\t8\tcd\tbGFiZWw\t${padded.trimEnd('=')}\nCERT\t9\tef\t*\t$padded",
		)

		certificates.map { listOf(it.slotId, it.ckaId, it.label, it.subjectDN) } shouldContainExactly listOf(
			listOf(7L, "ab", "label", "CN=Card"),
			listOf(8L, "cd", "label", "CN=Card"),
			listOf(9L, "ef", "", "CN=Card"),
		)
	}

	test("drops CERT lines whose DER field is not valid Base64") {
		parseProbeCertificates("CERT\t0\tab\tbGFiZWw=\t!!! not base64 !!!").shouldBeEmpty()
	}

	test("drops CERT lines whose Base64 payload is not an X.509 certificate") {
		val notACert = Base64.encode("hello".toByteArray())
		parseProbeCertificates("CERT\t0\tab\tbGFiZWw=\t$notACert").shouldBeEmpty()
	}
})
