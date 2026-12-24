package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.repository.DssServiceFactoryTest.Companion.certificateWithCaIssuers
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.client.http.DataLoader
import eu.europa.esig.dss.spi.client.http.Protocol
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.spi.x509.aia.AIACertificateSource
import eu.europa.esig.dss.spi.x509.aia.AIASource
import eu.europa.esig.dss.spi.x509.aia.DefaultAIASource
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaCertStore
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.cms.CMSAbsentContent
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaInstant

/**
 * Verifies how many of the addresses a certificate names [BoundedAiaSource] asks for its issuer, with a
 * data loader that only records them and answers none unless a test says so, and what it makes of an answer:
 * it reads each one once, gives every certificate the same tokens, and refuses one with too many certificates.
 *
 * All certificates of the answers share one key, so that a hundred of them are made in no time.
 */
class BoundedAiaSourceTest : FunSpec({

	val asked = mutableListOf<String>()
	val issuer = DssServiceFactoryTest.generateSelfSignedCert()
	val key = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
	val otherKey = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
	val serialNumbers = AtomicLong()

	beforeTest { asked.clear() }

	/** A loader that records each address in [asked] and answers [answering] alone, with [issuer]. */
	fun recordingLoader(answering: String? = null): DataLoader {
		val loader = mockk<DataLoader>()
		every { loader.get(any<String>()) } answers {
			val url = firstArg<String>()
			asked += url
			if (url == answering) issuer.encoded else throw DSSExternalResourceException("$url has no answer")
		}
		return loader
	}

	/** A loader that records each address in [asked] and answers those of [answers], each with its bytes. */
	fun answeringLoader(vararg answers: Pair<String, ByteArray>): DataLoader {
		val loader = mockk<DataLoader>()
		every { loader.get(any<String>()) } answers {
			val url = firstArg<String>()
			asked += url
			answers.toMap()[url] ?: throw DSSExternalResourceException("$url has no answer")
		}
		return loader
	}

	/** A certificate of [subject] that [issuer] signed with [signer], for the key [subjectKey]. */
	fun certificate(
		subject: String,
		issuer: String = subject,
		signer: KeyPair = key,
		subjectKey: KeyPair = key,
	): X509Certificate {
		val now = Clock.System.now()
		val builder = JcaX509v3CertificateBuilder(
			X500Name("CN=$issuer"),
			BigInteger.valueOf(serialNumbers.incrementAndGet()),
			Date.from((now - 1.days).toJavaInstant()),
			Date.from((now + 365.days).toJavaInstant()),
			X500Name("CN=$subject"),
			subjectKey.public,
		)
		val signature = JcaContentSignerBuilder("SHA256withECDSA").build(signer.private)
		return JcaX509CertificateConverter().getCertificate(builder.build(signature))
	}

	/** The PKCS#7 file an authority publishes [certificates] in. */
	fun issuerFile(certificates: List<X509Certificate>): ByteArray = CMSSignedDataGenerator()
		.apply { addCertificates(JcaCertStore(certificates)) }
		.generate(CMSAbsentContent())
		.encoded

	/** A PKCS#7 file of [count] certificates. */
	fun issuerFileOf(count: Int): ByteArray = issuerFile(List(count) { certificate("Authority $it") })

	/** The addresses [paths] of one authority. */
	fun urls(vararg paths: Int): Array<String> = paths.map { "http://ca.example/$it.cer" }.toTypedArray()

	/** The warnings the logger of [BoundedAiaSource], or of another [source], logs while [block] runs. */
	fun warningsLoggedDuring(source: Class<*> = BoundedAiaSource::class.java, block: () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger(source) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		try {
			block()
		} finally {
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	test("only the first five addresses of a certificate are asked") {
		val certificate = certificateWithCaIssuers(*urls(1, 2, 3, 4, 5, 6, 7))

		BoundedAiaSource(recordingLoader()).getCertificatesByAIA(certificate).shouldBeEmpty()

		asked shouldContainExactly urls(1, 2, 3, 4, 5).toList()
	}

	test("the first address that answers is the last one asked") {
		val certificate = certificateWithCaIssuers(*urls(1, 2, 3))

		val issuers = BoundedAiaSource(recordingLoader(answering = urls(2).single())).getCertificatesByAIA(certificate)

		issuers.map { it.certificate } shouldContainExactly listOf(issuer)
		asked shouldContainExactly urls(1, 2).toList()
	}

	test("an address the certificate repeats is asked once and leaves room for the others") {
		val certificate = certificateWithCaIssuers(*urls(1, 1, 1, 2, 2, 3))

		BoundedAiaSource(recordingLoader(), maxAddresses = 3).getCertificatesByAIA(certificate)

		asked shouldContainExactly urls(1, 2, 3).toList()
	}

	test("an address of a protocol the source does not accept leaves room for the others") {
		val certificate = certificateWithCaIssuers("ldap://ca.example/cn=CA", "ftp://ca.example/ca.cer", *urls(1, 2))
		val source = BoundedAiaSource(recordingLoader(), maxAddresses = 2).apply {
			setAcceptedProtocols(listOf(Protocol.HTTP, Protocol.HTTPS))
		}

		source.getCertificatesByAIA(certificate)

		asked shouldContainExactly urls(1, 2).toList()
	}

	test("every certificate may name as many, and only the first one with more is warned of, without its addresses") {
		val source = BoundedAiaSource(recordingLoader(), maxAddresses = 2)

		warningsLoggedDuring { source.getCertificatesByAIA(certificateWithCaIssuers(*urls(1, 2))) }.shouldBeEmpty()
		val warnings = warningsLoggedDuring {
			source.getCertificatesByAIA(certificateWithCaIssuers(*urls(3, 4, 5)))
			source.getCertificatesByAIA(certificateWithCaIssuers(*urls(6, 7, 8, 9)))
		}

		asked shouldContainExactly urls(1, 2, 3, 4, 6, 7).toList()
		warnings shouldHaveSize 1
		warnings.single() shouldContain "names 3 addresses"
		warnings.single() shouldContain "Only the first 2"
		warnings.single() shouldNotContain "ca.example"
	}

	test("every certificate that names an address gets the same tokens of its answer, which is read once") {
		val url = urls(1).single()
		val source = BoundedAiaSource(answeringLoader(url to issuerFileOf(3)))

		val first = source.getCertificatesByAIA(certificateWithCaIssuers(url)).toList()
		val second = source.getCertificatesByAIA(certificateWithCaIssuers(url)).toList()

		first shouldHaveSize 3
		first.map { it.sourceURL }.distinct() shouldContainExactly listOf(url)
		second shouldHaveSize 3
		first.zip(second).forEach { (one, other) -> other shouldBeSameInstanceAs one }
	}

	test("certificates that share the tokens of an answer each get their own issuer out of it") {
		val url = urls(1).single()
		val root = certificate("Root")
		val authority = certificate("Authority", issuer = "Root", subjectKey = otherKey)
		val source = BoundedAiaSource(answeringLoader(url to issuerFile(listOf(root, authority))))
		val underAuthority = CertificateToken(certificate("Leaf", issuer = "Authority", signer = otherKey))
		val underRoot = CertificateToken(certificate("Another Leaf", issuer = "Root"))
		val stranger = certificateWithCaIssuers(url)

		/** The issuer DSS finds for [leaf] in what the source gives it. */
		fun issuerOf(leaf: CertificateToken): X509Certificate? {
			val aia = mockk<AIASource>()
			every { aia.getCertificatesByAIA(leaf) } answers { source.getCertificatesByAIA(stranger) }
			return AIACertificateSource.forCertificateToken(leaf, aia).issuerFromAIA?.certificate
		}

		repeat(2) {
			issuerOf(underAuthority) shouldBe authority
			issuerOf(stranger).shouldBeNull()
			issuerOf(underRoot) shouldBe root
		}
	}

	test("an answer of a hundred certificates is taken, and one of more counts as a failed download") {
		val (first, second) = urls(1, 2)
		val certificate = certificateWithCaIssuers(first, second)

		BoundedAiaSource(answeringLoader(first to issuerFileOf(100)))
			.getCertificatesByAIA(certificate) shouldHaveSize 100
		asked shouldContainExactly listOf(first)
		asked.clear()

		BoundedAiaSource(answeringLoader(first to issuerFileOf(101), second to issuer.encoded))
			.getCertificatesByAIA(certificate).map { it.certificate } shouldContainExactly listOf(issuer)
		asked shouldContainExactly listOf(first, second)
	}

	test("only the first answer with too many certificates is warned of, without its address") {
		val (first, second) = urls(1, 2)
		val source = BoundedAiaSource(
			answeringLoader(first to issuerFileOf(4), second to issuerFileOf(5)),
			maxCertificates = 3,
		)

		val warnings = warningsLoggedDuring {
			repeat(2) { source.getCertificatesByAIA(certificateWithCaIssuers(first, second)).shouldBeEmpty() }
		}

		warnings shouldHaveSize 1
		warnings.single() shouldContain "holds 4 certificates"
		warnings.single() shouldContain "more than the 3"
		warnings.single() shouldNotContain "ca.example"
	}

	test("an answer that cannot be read, or holds too many certificates, is not read again") {
		val (unreadable, tooLarge) = urls(1, 2)
		val source = BoundedAiaSource(
			answeringLoader(unreadable to "no certificate".encodeToByteArray(), tooLarge to issuerFileOf(4)),
			maxCertificates = 3,
		)

		repeat(3) { source.getCertificatesByAIA(certificateWithCaIssuers(unreadable, tooLarge)).shouldBeEmpty() }

		asked shouldContainExactly listOf(unreadable, tooLarge)
	}

	test("each address that fails is logged as DSS logs it, where an operation collects its warnings") {
		val (missing, tooLarge) = urls(1, 2)
		val source = BoundedAiaSource(answeringLoader(tooLarge to issuerFileOf(4)), maxCertificates = 3)

		val warnings = warningsLoggedDuring(DefaultAIASource::class.java) {
			source.getCertificatesByAIA(certificateWithCaIssuers(missing, tooLarge)).shouldBeEmpty()
		}

		warnings shouldHaveSize 2
		warnings.first() shouldBe "Unable to retrieve AIA certificates with URL '$missing' : $missing has no answer"
		warnings.last() shouldContain "Unable to retrieve AIA certificates with URL '$tooLarge' : "
		warnings.last() shouldContain "4 certificates"
	}
})
