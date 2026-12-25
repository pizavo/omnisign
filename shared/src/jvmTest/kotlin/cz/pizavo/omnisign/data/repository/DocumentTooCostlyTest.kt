package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.LocalizableError
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.e2e.LocalTestTsa
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that every operation of the DSS repositories that takes in a document ends with an error of its own
 * family when the document takes more computing time than the limits allow, and does its work when it does not.
 * All it does with the document shares one [DocumentWork].
 */
class DocumentTooCostlyTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }
	val root = pki.root("root")
	val signer = pki.issue("signer", root)
	val timestamps = pki.issue("timestamps", root, LoopbackPki.Purpose.TIMESTAMPS)
	val forSignatures = pki.root("root-for-signatures")
	val distrusted = pki.issue("distrusted-timestamps", forSignatures, LoopbackPki.Purpose.TIMESTAMPS)
	val tsa = LocalTestTsa.start(timestamps.p12(), LoopbackPki.PASSWORD)
	afterSpec { tsa.close() }
	val trustStore = FileTrustStore(tempdir().toPath())
	beforeSpec {
		trustStore.add(TrustScope.Global, root.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
	}
	val document = pki.signedPdf(signer)

	/** The operations under test, each of which may take [maxTime]. */
	fun operations(maxTime: Duration) = DocumentOperations(
		DssServiceFactory(mockk(relaxed = true)), trustStore, tempdir(), tsa.url,
		workLimits = DocumentWorkLimits(maxTime),
	)

	/** Expect [result] to be an error that says the document takes too much computing time, and return it. */
	fun refused(result: OperationResult<*>): OperationError {
		val error = result.shouldBeLeft()
		error.shouldBeInstanceOf<LocalizableError>().text shouldBe LocalizableText.of(MessageKey.DOCUMENT_TOO_COSTLY)
		error.details.shouldNotBeNull() shouldContain "0s"
		error.cause.shouldBeInstanceOf<DocumentTooCostlyError>()
		return error
	}

	test("a validation") {
		refused(operations(Duration.ZERO).validate(document))
			.shouldBeInstanceOf<ValidationError.DocumentTooCostly>()
		operations(10.minutes).validate(document).shouldBeRight()
	}

	test("an extension") {
		refused(operations(Duration.ZERO).extend(document))
			.shouldBeInstanceOf<ArchivingError.DocumentTooCostly>()
		operations(10.minutes).extend(document).shouldBeRight()
	}

	test("a renewal check, which keeps no answer for the next run") {
		val stopped = operations(Duration.ZERO)
		refused(stopped.assessRenewal(document)).shouldBeInstanceOf<ArchivingError.DocumentTooCostly>()
		verify(exactly = 0) { stopped.renewalCache.put(any(), any()) }

		operations(10.minutes).assessRenewal(document).shouldBeRight()
	}

	test("an inspection of the timestamps") {
		refused(operations(Duration.ZERO).inspect(document))
			.shouldBeInstanceOf<ArchivingError.DocumentTooCostly>()
		operations(10.minutes).inspect(document).shouldBeRight()
	}

	test("a signature on a document that is signed already") {
		refused(operations(Duration.ZERO).sign(signer, document, SignatureLevel.PADES_BASELINE_B))
			.shouldBeInstanceOf<SigningError.DocumentTooCostly>()
		operations(10.minutes).sign(signer, document, SignatureLevel.PADES_BASELINE_B).shouldBeRight()
	}

	test("a document with a name of accents, which nothing can stop DSS from working with") {
		val accents = CostlyDocuments().holderNamed("a" + "\u0301".repeat(40_000))
		val operations = operations(10.seconds)

		listOf<suspend () -> OperationResult<*>>(
			{ operations.validate(accents) },
			{ operations.extend(accents) },
			{ operations.assessRenewal(accents) },
			{ operations.inspect(accents) },
		).forEach { perform ->
			perform().shouldBeLeft().shouldBeInstanceOf<LocalizableError>().text shouldBe
				LocalizableText.of(MessageKey.DOCUMENT_TOO_COSTLY)
		}
	}

	test("a document with a long serial number, whatever the time and before the raw reports write it in decimal") {
		val numbered = CostlyDocuments().serialNumber(100_000)
		val operations = operations(10.minutes)

		mapOf<String, suspend () -> OperationResult<*>>(
			"validation with raw reports" to { operations.validate(numbered, RawReportFormat.entries.toSet()) },
			"extension" to { operations.extend(numbered) },
			"renewal check" to { operations.assessRenewal(numbered) },
			"inspection" to { operations.inspect(numbered) },
		).forEach { (name, perform) ->
			withClue(name) {
				perform().shouldBeLeft().shouldBeInstanceOf<LocalizableError>().text shouldBe
					LocalizableText.of(MessageKey.DOCUMENT_TOO_COSTLY)
			}
		}
	}

	test("a document whose chain allows too many policies, whatever the time") {
		val policies = CostlyDocuments().policies(17, times = 2)
		val operations = operations(10.minutes)

		mapOf<String, suspend () -> OperationResult<*>>(
			"validation" to { operations.validate(policies) },
			"extension" to { operations.extend(policies) },
			"renewal check" to { operations.assessRenewal(policies) },
		).forEach { (name, perform) ->
			withClue(name) {
				perform().shouldBeLeft().shouldBeInstanceOf<LocalizableError>().text shouldBe
					LocalizableText.of(MessageKey.DOCUMENT_TOO_COSTLY)
			}
		}
	}

	/** Every format of a raw report, which calls [reached] as soon as the validation asks which ones to write. */
	fun rawReports(reached: () -> Unit) = object : Set<RawReportFormat> by RawReportFormat.entries.toSet() {
		override fun iterator(): Iterator<RawReportFormat> = RawReportFormat.entries.iterator().also { reached() }
	}

	test("a validation whose raw reports take too long to write") {
		val formats = rawReports { DocumentWork.current().shouldNotBeNull().check(ahead = 10.minutes) }

		operations(10.minutes).validate(document, formats).shouldBeLeft()
			.shouldBeInstanceOf<ValidationError.DocumentTooCostly>()
	}

	test("everything is done with a document within the one work of its operation") {
		val works = mutableListOf<DocumentWork?>()
		val factory = spyk(DssServiceFactory(mockk(relaxed = true)))
		every { factory.buildPdfObjectFactory() } answers {
			val services = PdfBoxNativeObjectFactory()
			/** Note the current work, and then return [service]. */
			fun <T> noted(service: T): T = service.also { works += DocumentWork.current() }
			mockk<PdfBoxNativeObjectFactory>(relaxed = true) {
				every { newPAdESSignatureService() } answers { noted(services.newPAdESSignatureService()) }
				every { newSignatureTimestampService() } answers { noted(services.newSignatureTimestampService()) }
				every { newArchiveTimestampService() } answers { noted(services.newArchiveTimestampService()) }
			}
		}
		val operations = DocumentOperations(factory, trustStore, tempdir(), tsa.url)
		trustStore.add(TrustScope.Global, forSignatures.certificate.encoded, TrustedCertificateType.CA).shouldBeRight()

		mapOf<String, suspend () -> OperationResult<*>>(
			"validation" to { operations.validate(document) },
			"validation with raw reports" to {
				operations.validate(document, rawReports { works += DocumentWork.current() })
			},
			"validation that judges twice" to {
				operations.validate(pki.signedPdf(signer, timestamps = distrusted)).onRight { report ->
					report.signatures.single().timestamps.single().policyUntrusted shouldBe true
				}
			},
			"extension" to { operations.extend(document) },
			"renewal check" to { operations.assessRenewal(document) },
			"inspection" to { operations.inspect(document) },
			"signature" to { operations.sign(signer, document) },
		).forEach { (name, perform) ->
			withClue(name) {
				works.clear()
				perform().shouldBeRight()
				works.distinctBy { System.identityHashCode(it) }.single().shouldNotBeNull()
			}
		}
	}
})
