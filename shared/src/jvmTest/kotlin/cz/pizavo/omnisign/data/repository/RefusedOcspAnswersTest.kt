package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.diagnostic.CertificateRevocationWrapper
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.SignatureWrapper
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.bouncycastle.asn1.x509.BasicConstraints

/**
 * Verifies what [refusedOcspAnswers] and [restingOn] read from DSS's diagnostic data where no real document
 * shows it; [OcspAnswerValidationTest] checks both on documents.
 */
class RefusedOcspAnswersTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	/** Revocation data of the kind [type] whose signer DSS did not find. */
	fun unsigned(identifier: String, type: RevocationType): CertificateRevocationWrapper = mockk {
		every { id } returns identifier
		every { revocationType } returns type
		every { signingCertificate } returns null
	}

	/** The certificate [identifier], alone in its chain. */
	fun certificate(identifier: String): CertificateWrapper = mockk { every { id } returns identifier }

	test("an answer of an unknown signer is refused for its certificate, a revocation list is not") {
		val known = mockk<CertificateWrapper> {
			every { id } returns "C-1"
			every { binaries } returns null
			every { certificateRevocationData } returns
				listOf(unsigned("R-list", RevocationType.CRL), unsigned("R-answer", RevocationType.OCSP))
		}
		val other = mockk<CertificateWrapper> {
			every { id } returns "C-2"
			every { binaries } returns null
			every { certificateRevocationData } returns listOf(unsigned("R-other", RevocationType.CRL))
		}
		val data = mockk<DiagnosticData> { every { usedCertificates } returns listOf(known, other) }
		val rule = OcspResponderRule(emptyList()) { certificate -> listOf(certificate) }

		data.refusedOcspAnswers(rule, ListCertificateSource()) shouldBe mapOf("C-1" to setOf("R-answer"))
	}

	/** [leaf] as the diagnostic data holds it, with the revocation data [answers]. */
	fun wrapped(leaf: TestPki.Leaf, answers: List<CertificateRevocationWrapper> = emptyList()): CertificateWrapper =
		mockk {
			every { id } returns CertificateToken(leaf.certificate).dssIdAsString
			every { binaries } returns leaf.certificate.encoded
			every { certificateRevocationData } returns answers
		}

	/** The OCSP answer that [signer] made. */
	fun answerBy(signer: CertificateWrapper): CertificateRevocationWrapper = mockk {
		every { id } returns "R-answer"
		every { revocationType } returns RevocationType.OCSP
		every { signingCertificate } returns signer
		every { productionDate } returns lab.day(-1)
	}

	test("a responder that a trusted list names counts, and nobody asks when it made its answer") {
		val listed = lab.certificate("Listed responder")
		val responder = wrapped(listed)
		val subject = wrapped(lab.certificate("Signer", lab.authority("Issuer")), listOf(answerBy(responder)))
		val data = mockk<DiagnosticData> { every { usedCertificates } returns listOf(subject, responder) }

		/** What is refused when a trusted list names [named]. */
		fun refused(vararg named: TestPki.Leaf): Collection<Set<String>> {
			val tokens = named.map { CertificateToken(it.certificate) }
			val rule = OcspResponderRule(emptyList()) { certificate -> tokens.filter { it == certificate } }
			return data.refusedOcspAnswers(rule, ListCertificateSource()).values
		}

		refused(listed).toList() shouldBe emptyList()
		refused().toList() shouldBe listOf(setOf("R-answer"))
	}

	test("a trusted authority counts although DSS did not use it, because it stopped at one below that is trusted") {
		val root = lab.authority("Root")
		val issuer = lab.authority("Issuer", root)
		val responder = wrapped(lab.certificate("Responder", root, ocspSigning = true))
		val subject = wrapped(lab.certificate("Signer", issuer), listOf(answerBy(responder)))
		val data = mockk<DiagnosticData> {
			every { usedCertificates } returns listOf(subject, responder, wrapped(issuer))
		}
		val stored = listOf(issuer, root).map { CertificateToken(it.certificate) to TrustedCertificateType.CA }
		val rule = OcspResponderRule(stored) { emptyList() }
		val trusted = CommonTrustedCertificateSource().apply { addCertificate(CertificateToken(root.certificate)) }

		data.refusedOcspAnswers(rule, ListCertificateSource(trusted)) shouldBe emptyMap()
		data.refusedOcspAnswers(rule, ListCertificateSource()).values.toList() shouldBe listOf(setOf("R-answer"))
	}

	test("the certificates of a renewed key behind an answer are told as the diagnostic data holds them") {
		val root = lab.authority("Root")
		val issuer = lab.authority("Issuer", root)
		val renewed = lab.authority("Issuer", root)
		val expired =
			lab.certificate("Issuer", root, BasicConstraints(true), lab.authorityUsage, until = lab.day(-2))
		val keys = listOf(renewed, expired).map { wrapped(it) }
		val responders = listOf(renewed, expired, issuer)
			.map { wrapped(lab.certificate("Responder", it, ocspSigning = true)) }
		val answers = (responders + certificate("C-unknown")).mapIndexed { number, responder ->
			answerBy(responder).also { every { it.id } returns "R-$number" }
		}
		val subject = wrapped(lab.certificate("Signer", issuer), answers)
		val unread = certificate("C-unread").also { every { it.binaries } returns null }
		val data = mockk<DiagnosticData> {
			every { usedCertificates } returns listOf(subject, unread, wrapped(issuer)) + keys + responders
		}
		val stored = listOf(CertificateToken(root.certificate) to TrustedCertificateType.CA)
		val rule = spyk(OcspResponderRule(stored) { emptyList() })
		val trusted = CommonTrustedCertificateSource().apply { addCertificate(CertificateToken(root.certificate)) }
		val behind = data.renewedKeysBehindAnswers(rule, ListCertificateSource(trusted))

		repeat(2) {
			answers.map { behind(it, subject) } shouldBe
				listOf(keys.take(1)) + List(3) { emptyList<CertificateWrapper>() }
		}
		verify(exactly = 3) { rule.renewedKeysBehind(any(), any(), any(), any()) }
	}

	test("a signature rests on the certificates of its own chain and on those behind its timestamps") {
		/** The timestamp [identifier] of [authority], a certificate below [upper]. */
		fun timestamp(identifier: String, authority: String, upper: String): TimestampWrapper = mockk {
			every { id } returns identifier
			every { signingCertificate } returns certificate(authority)
			every { certificateChain } returns listOf(certificate(authority), certificate(upper))
		}

		/** The signature [identifier] by [signer], a certificate below [upper], with the [timestamps]. */
		fun signature(identifier: String, signer: String?, upper: String, vararg timestamps: TimestampWrapper) =
			mockk<SignatureWrapper> {
				every { id } returns identifier
				every { signingCertificate } returns signer?.let { certificate(it) }
				every { certificateChain } returns listOf(certificate(upper))
				every { timestampList } returns timestamps.toList()
			}

		val timestamps = listOf(timestamp("T-1", "C-tsa", "C-root"), timestamp("T-2", "C-other", "C-upper"))
		val data = mockk<DiagnosticData> {
			every { timestampList } returns timestamps
			every { signatures } returns listOf(
				signature("S-1", "C-signer", "C-ca", timestamps[0]),
				signature("S-2", null, "C-ca", timestamps[1]),
			)
		}

		data.restingOn(setOf("C-signer")) shouldBe setOf("S-1")
		data.restingOn(setOf("C-ca")) shouldBe setOf("S-1", "S-2")
		data.restingOn(setOf("C-tsa")) shouldBe setOf("T-1", "S-1")
		data.restingOn(setOf("C-upper")) shouldBe setOf("T-2", "S-2")
		data.restingOn(setOf("C-none")) shouldBe emptySet()
	}
})
