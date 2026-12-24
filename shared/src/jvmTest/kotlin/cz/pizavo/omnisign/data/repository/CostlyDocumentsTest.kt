package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.PageComparison
import cz.pizavo.omnisign.data.trust.FileTrustStore
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.x509.tsp.KeyEntityTSPSource
import eu.europa.esig.dss.validation.SignedDocumentValidator
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that DSS, working with what [DssServiceFactory] builds, checks the [DocumentWork] inside every step
 * whose time grows faster than the document (see [CostlyDocuments]).
 *
 * The clock shows no time until DSS is in the step under test, and then more than the operation may take. So the
 * documents are small, a check anywhere else does not help, and the speed of the machine does not matter.
 */
class CostlyDocumentsTest : FunSpec({

	val costly = CostlyDocuments()
	val pki = LoopbackPki()
	afterSpec { pki.close() }
	val timestamps = pki.issue("timestamps", pki.root("root"), LoopbackPki.Purpose.TIMESTAMPS)

	val factory = DssServiceFactory(mockk(relaxed = true))
	val config = DocumentOperations(factory, FileTrustStore(tempdir().toPath()), tempdir()).config

	/** A clock that shows a time past every limit as soon as DSS is in [step], a method given with its class. */
	fun clockFor(step: String): () -> Duration = {
		val steps = Thread.currentThread().stackTrace.map { "${it.className.substringAfterLast('.')}.${it.methodName}" }
		if (step in steps) 1.hours else Duration.ZERO
	}

	/** Validate [document] with [verifier], and with [comparesPages] as a report needs it, as the repositories do. */
	fun validate(document: ByteArray, verifier: CertificateVerifier, comparesPages: Boolean = false) {
		val validator = SignedDocumentValidator.fromDocument(InMemoryDocument(document, "costly.pdf"))
			.shouldBeInstanceOf<PDFDocumentValidator>()
		validator.setCertificateVerifier(verifier)
		validator.setPdfObjFactory(
			factory.buildPdfObjectFactory().apply { if (comparesPages) setPdfDifferencesFinder(PageComparison()) }
		)
		validator.validateDocument()
	}

	/** The operations of the repositories that check a document, by name. */
	val operations = mapOf<String, (ByteArray) -> Unit>(
		"validation" to {
			validate(it, factory.buildValidationCertificateVerifier(config).verifier, comparesPages = true)
		},
		"renewal check" to { validate(it, factory.buildLevelInspectionVerifier(config).verifier) },
		"extension" to {
			PAdESService(factory.buildExtendCertificateVerifier(config).verifier).apply {
				setPdfObjFactory(factory.buildPdfObjectFactory())
				setTspSource(
					KeyEntityTSPSource(timestamps.privateKey, timestamps.certificate, listOf(timestamps.certificate))
						.apply { setTsaPolicy("1.3.6.1.4.1.99999.1") }
				)
			}.extendDocument(
				InMemoryDocument(it, "costly.pdf"),
				PAdESSignatureParameters().apply {
					setSignatureLevel(SignatureLevel.PAdES_BASELINE_LT)
					factory.applyTimestampContentSize(this)
				},
			)
		},
	)

	/** What [operation] makes of [document] when its time is used up as soon as DSS is in [step]. */
	fun outcomeOf(operation: (ByteArray) -> Unit, document: ByteArray, step: String): Throwable? {
		val outcome = AtomicReference<Result<Unit>>()
		thread(isDaemon = true) {
			val work = DocumentWork(DocumentWorkLimits(1.minutes), clockFor(step))
			outcome.set(runCatching { work.run { operation(document) } })
		}.join(60_000)
		return checkNotNull(outcome.get()) { "The operation did not end." }.exceptionOrNull()
	}

	/** The documents, the step that takes long on a large one like it, and the operations that take the step. */
	val cases = listOf(
		Triple("certificates for one name and key", costly.twins(3), "TokenIssuerSelector.getIssuer"),
		Triple("a chain whose last issuer is missing", costly.chain(3), "TokenIssuerSelector.getIssuer"),
		Triple("revocation lists", costly.revocationLists(3), "ListRevocationSource.getRevocationTokens"),
		Triple("OCSP answers", costly.ocspAnswers(30), "SignatureValidationContext.getAllCertificateSources"),
		Triple("signatures", costly.signatures(2), "AbstractPDFSignatureService.getRevisions"),
		Triple("large keys", costly.certificatesFor(listOf(CostlyKeys().rsa())), "CertificateToken.<init>"),
	)
	for ((name, document, step) in cases) {
		test("$name end every operation in $step") {
			operations.forEach { (operation, perform) ->
				withClue(operation) {
					outcomeOf(perform, document, step).shouldBeInstanceOf<DocumentTooCostlyError>()
				}
			}
		}
	}

	val comparisons = listOf(
		Triple("signatures", costly.signatures(2), "AbstractPDFSignatureService.getModificationDetection"),
		Triple("timestamps", costly.timestamps(2), "AbstractPDFSignatureService.getModificationDetection"),
		Triple(
			"an array of references", costly.references(300),
			"DefaultPdfObjectModificationsFinder.compareArraysRecursively",
		),
		Triple("a large dictionary", costly.entries(3), "DefaultPdfObjectModificationsFinder.compareDictsRecursively"),
		Triple("annotations", costly.annotations(3), "DefaultPdfDifferencesFinder.getAnnotationOverlaps"),
	)
	for ((name, document, step) in comparisons) {
		test("$name end a validation in $step") {
			listOf("validation", "renewal check").forEach { operation ->
				withClue(operation) {
					outcomeOf(operations.getValue(operation), document, step)
						.shouldBeInstanceOf<DocumentTooCostlyError>()
				}
			}
		}
	}

	test("the comparison of the pages ends a validation") {
		outcomeOf(operations.getValue("validation"), costly.signatures(2), "PageComparison.getVisualDifferences")
			.shouldBeInstanceOf<DocumentTooCostlyError>()
	}
})
