package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.OrphanCertificateWrapper
import eu.europa.esig.dss.diagnostic.OrphanTokenWrapper
import eu.europa.esig.dss.diagnostic.jaxb.XmlDiagnosticData
import eu.europa.esig.dss.diagnostic.jaxb.XmlEncapsulationType
import eu.europa.esig.dss.diagnostic.jaxb.XmlOrphanCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlOrphanCertificateToken
import eu.europa.esig.dss.diagnostic.jaxb.XmlOrphanRevocationToken
import eu.europa.esig.dss.diagnostic.jaxb.XmlOrphanTokens
import eu.europa.esig.dss.enumerations.RevocationType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that [WorkCheckingDiagnosticData] lists the same as DSS's own [DiagnosticData], but only once, and that
 * each request for a list checks the work.
 */
class WorkCheckingDiagnosticDataTest : FunSpec({

	/** A certificate called [name] that no signature needs, held as [type] says. */
	fun certificate(name: String, type: XmlEncapsulationType) = XmlOrphanCertificateToken().apply {
		id = name
		encapsulationType = type
	}

	/** Revocation data called [name] that no signature needs, held as [type] says. */
	fun revocation(name: String, type: XmlEncapsulationType) = XmlOrphanRevocationToken().apply {
		id = name
		encapsulationType = type
		revocationType = RevocationType.CRL
	}

	val held = XmlEncapsulationType.BINARIES
	val named = XmlEncapsulationType.REFERENCE
	val xml = XmlDiagnosticData().apply {
		orphanTokens = XmlOrphanTokens().apply {
			orphanCertificates += listOf("C-2", "C-1", "C-2", "C-3").map { certificate(it, held) }
			orphanCertificates += listOf("C-5", "C-4", "C-5").map { certificate(it, named) }
			orphanRevocations += listOf("R-1", "R-1", "R-2").map { revocation(it, held) }
			orphanRevocations += listOf("R-3", "R-4", "R-3").map { revocation(it, named) }
		}
	}

	/** The four lists of what no signature needs, by name. */
	val lists = mapOf<String, (DiagnosticData) -> List<OrphanTokenWrapper<*>>>(
		"certificates" to { it.allOrphanCertificateObjects },
		"references to certificates" to { it.allOrphanCertificateReferences },
		"revocation data" to { it.allOrphanRevocationObjects },
		"references to revocation data" to { it.allOrphanRevocationReferences },
	)

	/** A document that may take ten minutes, on [clock]. */
	fun work(clock: WorkClock = WorkClock()) = DocumentWork(DocumentWorkLimits(10.minutes), clock)

	test("each list says the same as DSS's own, and is made only once") {
		val data = WorkCheckingDiagnosticData(xml, work())
		val plain = DiagnosticData(xml)

		lists.forEach { (name, list) ->
			withClue(name) {
				list(data).map { it.id } shouldBe list(plain).map { it.id }
				list(data) shouldBeSameInstanceAs list(data)
			}
		}
		data.allOrphanCertificateObjects.map { it.id }.shouldContainExactly("C-2", "C-1", "C-3")
		data.allOrphanRevocationReferences.map { it.id }.shouldContainExactly("R-3", "R-4")
		data.allOrphanRevocationObjects.first().revocationType shouldBe RevocationType.CRL
	}

	test("each list finds what DSS's own does") {
		val data = WorkCheckingDiagnosticData(xml, work())
		val plain = DiagnosticData(xml)
		val certificates = plain.allOrphanCertificateObjects + plain.allOrphanCertificateReferences
		val revocations = plain.allOrphanRevocationObjects + plain.allOrphanRevocationReferences
		val related = OrphanCertificateWrapper(
			XmlOrphanCertificate().apply { token = certificate("C-1", held) }
		)

		(certificates + related).forEach { certificate ->
			withClue(certificate.id) {
				(certificate in data.allOrphanCertificateObjects) shouldBe
					(certificate in plain.allOrphanCertificateObjects)
				(certificate in data.allOrphanCertificateReferences) shouldBe
					(certificate in plain.allOrphanCertificateReferences)
			}
		}
		revocations.forEach { revocation ->
			withClue(revocation.id) {
				(revocation in data.allOrphanRevocationObjects) shouldBe
					(revocation in plain.allOrphanRevocationObjects)
				(revocation in data.allOrphanRevocationReferences) shouldBe
					(revocation in plain.allOrphanRevocationReferences)
			}
		}
		(certificates.first() in data.allOrphanCertificateObjects) shouldBe true
		(revocations.first() in data.allOrphanRevocationObjects) shouldBe true
	}

	test("the lists are empty when signatures need everything there is") {
		val data = WorkCheckingDiagnosticData(XmlDiagnosticData(), work())

		lists.forEach { (name, list) -> withClue(name) { list(data).shouldBeEmpty() } }
	}

	test("each request for a list ends the work once its time is up") {
		lists.forEach { (name, list) ->
			val clock = WorkClock()
			val work = work(clock)

			withClue(name) {
				shouldThrow<DocumentTooCostlyError> {
					work.run {
						val data = WorkCheckingDiagnosticData(xml, work)
						list(data)
						clock.time = 1.hours
						list(data)
					}
				}
			}
		}
	}

	test("many searches in a list end the work once its time is up") {
		val clock = WorkClock()
		val work = work(clock)

		shouldThrow<DocumentTooCostlyError> {
			work.run {
				val list = WorkCheckingDiagnosticData(xml, work).allOrphanRevocationObjects
				clock.time = 1.hours
				repeat(1_000) { list.first() in list }
			}
		}
	}
})
