package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.repository.DssServiceFactoryTest.Companion.certificateWithCaIssuers
import eu.europa.esig.dss.spi.client.http.DataLoader
import eu.europa.esig.dss.spi.client.http.Protocol
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import org.slf4j.LoggerFactory

/**
 * Verifies how many of the addresses a certificate names [BoundedAiaSource] asks for its issuer, with a
 * data loader that only records them and answers none unless a test says so.
 */
class BoundedAiaSourceTest : FunSpec({

	val asked = mutableListOf<String>()
	val issuer = DssServiceFactoryTest.generateSelfSignedCert()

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

	/** The addresses [paths] of one authority. */
	fun urls(vararg paths: Int): Array<String> = paths.map { "http://ca.example/$it.cer" }.toTypedArray()

	/** The warnings [BoundedAiaSource] logs while [block] runs. */
	fun warningsLoggedDuring(block: () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger(BoundedAiaSource::class.java) as Logger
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
})
