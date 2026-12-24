package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a [WorkCheckingCertificateSource] checks the current [DocumentWork] at every question DSS asks a
 * certificate source, and answers each as a source without certificates does.
 */
class WorkCheckingCertificateSourceTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }
	val certificate = pki.root("root").token
	val source = WorkCheckingCertificateSource()

	/** The questions, by the name of the function that asks it. */
	val questions = mapOf<String, () -> Any>(
		"getByEntityKey" to { source.getByEntityKey(certificate.entityKey) },
		"getByPublicKey" to { source.getByPublicKey(certificate.publicKey) },
		"isKnown" to { source.isKnown(certificate) },
	)

	test("each question ends the operation whose time is used up") {
		questions.forEach { (name, ask) ->
			withClue(name) {
				shouldThrow<DocumentTooCostlyError> {
					DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { ask() }
				}
			}
		}
	}

	test("the source knows no certificate, in an operation and outside one") {
		fun answers() {
			source.getByEntityKey(certificate.entityKey).shouldBeEmpty()
			source.getByPublicKey(certificate.publicKey).shouldBeEmpty()
			source.isKnown(certificate) shouldBe false
			source.certificates.shouldBeEmpty()
		}

		answers()
		DocumentWork(DocumentWorkLimits(1.seconds), WorkClock()).run { answers() }
	}

	test("putting it into a list with many sources ends the operation whose time is used up") {
		val many = ListCertificateSource(List(300) { CommonCertificateSource() })

		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { many.add(source) }
		}
	}

	test("it is equal to itself alone, so a list takes it once") {
		source shouldBe source
		source.hashCode() shouldBe System.identityHashCode(source)
		source shouldNotBe WorkCheckingCertificateSource()
		ListCertificateSource(listOf(source, source, WorkCheckingCertificateSource())).sources.size shouldBe 2
	}
})
