package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.repository.LoopbackPki.Address
import cz.pizavo.omnisign.data.repository.LoopbackPki.Member
import cz.pizavo.omnisign.data.repository.LoopbackPki.Purpose
import cz.pizavo.omnisign.data.trust.certFingerprint
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.bouncycastle.asn1.x509.KeyUsage
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies which issuers [ProvenAuthorities] vouches for, given the certificates DSS asked it about, and
 * what it logs about the others.
 */
class ProvenAuthoritiesTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }

	val root = pki.root("root")
	val authority = pki.issue("authority", root, Purpose.AUTHORITY)
	val lower = pki.issue("lower", authority, Purpose.AUTHORITY)
	val ordinary = pki.issue("ordinary", authority)
	val belowOrdinary = pki.issue("below-ordinary", ordinary, Purpose.AUTHORITY)

	/** An instance that trusts [root] and has been asked about the certificates of [chains], as DSS asks. */
	fun askedAbout(vararg chains: List<Member>) = ProvenAuthorities { it == root.token }.apply {
		chains.forEach { chain ->
			val tokens = chain.map { it.token }
			tokens.zipWithNext().forEach { (certificate, issuer) -> certificate.isSignedBy(issuer) shouldBe true }
			tokens.forEach { isTrustedAtTime(it, null, null) }
		}
	}

	/** Whether this instance vouches for the issuer of [member]. */
	fun ProvenAuthorities.vouchForIssuerOf(member: Member) = vouchFor(member.token, member.issuer!!.token)

	/** The warnings [ProvenAuthorities] logs while [block] runs. */
	fun warningsDuring(block: () -> Unit): List<String> {
		val logbackLogger = LoggerFactory.getLogger(ProvenAuthorities::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		try {
			block()
		} finally {
			logbackLogger.detachAppender(appender)
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	test("a trust anchor is an authority, whatever its certificate says") {
		val plainRoot = pki.issue("plain-root", null, statesAuthority = null, keyUsage = null)
		val signer = pki.issue("plain-root-signer", plainRoot)

		ProvenAuthorities { it == plainRoot.token }.vouchForIssuerOf(signer) shouldBe true
		ProvenAuthorities { false }.vouchForIssuerOf(signer) shouldBe false
	}

	test("an authority is proven through every authority above it, up to the trust anchor") {
		val signer = pki.issue("lower-signer", lower)

		askedAbout(signer.chain).vouchForIssuerOf(signer) shouldBe true
	}

	test("an authority whose issuer DSS has not asked about is not proven") {
		val signer = pki.issue("unknown-signer", lower)

		askedAbout().vouchForIssuerOf(signer) shouldBe false
		askedAbout(signer.chain.take(2)).vouchForIssuerOf(signer) shouldBe false
	}

	test("an ordinary certificate proves nothing, nor does an authority below it") {
		val signer = pki.issue("forged-signer", ordinary)
		val lowerSigner = pki.issue("forged-lower-signer", belowOrdinary)

		askedAbout(signer.chain).vouchForIssuerOf(signer) shouldBe false
		askedAbout(lowerSigner.chain).vouchForIssuerOf(lowerSigner) shouldBe false
		askedAbout(signer.chain).vouchForIssuerOf(ordinary) shouldBe true
	}

	mapOf(
		"no basic constraints" to Triple(null, KeyUsage.keyCertSign, false),
		"basic constraints that say it is none" to Triple(false, KeyUsage.keyCertSign, false),
		"a key usage without the right to issue certificates" to Triple(true, KeyUsage.cRLSign, false),
		"no key usage" to Triple(true, null, true),
		"the right to issue certificates alone" to Triple(true, KeyUsage.keyCertSign, true),
	).entries.forEachIndexed { index, (marking, expected) ->
		val (statesAuthority, keyUsage, proven) = expected
		test("an issuer with $marking is ${if (proven) "an authority" else "none"}") {
			val issuer = pki.issue(
				"marked-$index", root, Purpose.AUTHORITY, statesAuthority = statesAuthority, keyUsage = keyUsage,
			)
			val signer = pki.issue("marked-$index-signer", issuer)

			askedAbout(signer.chain).vouchForIssuerOf(signer) shouldBe proven
		}
	}

	test("an authority with two certificates for its key is proven through either") {
		val otherRoot = pki.root("other-root")
		val crossed = pki.issue("lower", otherRoot, Purpose.AUTHORITY, sameKeyAs = lower)
		val signer = pki.issue("crossed-signer", lower)

		askedAbout(crossed.chain, signer.chain).vouchFor(signer.token, crossed.token) shouldBe true
		askedAbout(crossed.chain).vouchFor(signer.token, crossed.token) shouldBe false
	}

	test("authorities that issued each other prove nothing").config(timeout = 20.seconds, blockingTest = true) {
		val first = pki.root("first")
		val second = pki.issue("second", first, Purpose.AUTHORITY)
		val firstAgain = pki.issue("first", second, Purpose.AUTHORITY, sameKeyAs = first)
		val signer = pki.issue("circle-signer", second)

		askedAbout(listOf(signer, second, firstAgain, second)).vouchForIssuerOf(signer) shouldBe false
	}

	test("a certificate DSS checked later replaces the same one it had not checked yet") {
		val signer = pki.issue("late-signer", lower)
		val authorities = askedAbout()
		signer.chain.forEach { authorities.isTrustedAtTime(it.token, null, null) }
		authorities.vouchForIssuerOf(signer) shouldBe false

		val checked = signer.chain.map { it.token }
		checked.zipWithNext().forEach { (certificate, issuer) -> certificate.isSignedBy(issuer) }
		checked.forEach { authorities.isTrustedAtTime(it, null, null) }
		signer.chain.forEach { authorities.isTrustedAtTime(it.token, null, null) }

		authorities.vouchForIssuerOf(signer) shouldBe true
	}

	test("DSS gets the answer its own verifier gives") {
		val authorities = ProvenAuthorities { false }.apply {
			trustedCertificateSource = CommonTrustedCertificateSource().apply { addCertificate(root.token) }
		}

		authorities.isUseSunsetDate shouldBe true
		authorities.isTrustedAtTime(root.token, null) shouldBe true
		authorities.isTrustedAtTime(ordinary.token, null) shouldBe false
	}

	test("a warning names the certificate that lacks the proof, once for each") {
		val revocation = setOf(Address.CRL)
		val direct = pki.issue("direct", ordinary, addresses = revocation)
		val lowerDown = pki.issue("lower-down", belowOrdinary, addresses = setOf(Address.OCSP))
		val otherOrdinary = pki.issue("other-ordinary", authority)
		val other = pki.issue("other", otherOrdinary, addresses = revocation)
		val authorities = askedAbout(direct.chain, lowerDown.chain, other.chain)

		val warnings = warningsDuring {
			repeat(2) { authorities.vouchForIssuerOf(direct) }
			authorities.vouchForIssuerOf(lowerDown)
			authorities.vouchForIssuerOf(other)
		}

		warnings shouldHaveSize 2
		warnings.zip(listOf(direct to ordinary, other to otherOrdinary)).forEach { (warning, certificates) ->
			val (named, unproven) = certificates
			withClue(warning) {
				warning shouldContain "'CN=${named.name}'"
				warning shouldContain "'CN=${unproven.name}' (${certFingerprint(unproven.certificate.encoded)})"
				warning shouldContain "Add that certificate to the trusted certificates"
			}
		}
	}

	test("the top of a chain that ends below the trust anchor is what lacks the proof") {
		val signer = pki.issue("ending-signer", lower, addresses = setOf(Address.CRL))

		val warnings = warningsDuring { askedAbout(signer.chain.take(3)).vouchForIssuerOf(signer) }

		warnings.single() shouldContain "'CN=authority'"
	}

	test("nothing is logged for a certificate that names no address, or that a proven authority issued") {
		val silent = pki.issue("silent", ordinary)
		val signer = pki.issue("proven-signer", lower, addresses = setOf(Address.CRL, Address.OCSP))

		warningsDuring {
			askedAbout(silent.chain).vouchForIssuerOf(silent)
			askedAbout(signer.chain).vouchForIssuerOf(signer)
		}.shouldBeEmpty()
	}

	test("what an instance was asked about does not count for another one") {
		val signer = pki.issue("separate-signer", lower)
		askedAbout(signer.chain).vouchForIssuerOf(signer) shouldBe true

		ProvenAuthorities { it == root.token }.vouchFor(signer.token, CertificateToken(lower.certificate)) shouldBe false
	}
})
