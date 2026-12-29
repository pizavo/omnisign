package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.PageComparison
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import eu.europa.esig.dss.enumerations.SignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.x509.tsp.KeyEntityTSPSource
import eu.europa.esig.dss.validation.SignedDocumentValidator
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.bouncycastle.asn1.x500.X500Name
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that DSS, working with what [DssServiceFactory] builds, checks the [DocumentWork] inside every step
 * whose time grows faster than the document (see [CostlyDocuments]).
 *
 * The clock shows no time until DSS is in the step under test, and then more than the operation may take. So the
 * documents are small, a check anywhere else does not help, and the speed of the machine does not matter. For a
 * step that nothing can end, the clock never shows any time, and the document is refused for what is ahead.
 */
class CostlyDocumentsTest : FunSpec({

	val costly = CostlyDocuments()
	val pki = LoopbackPki()
	afterSpec { pki.close() }
	val timestamps = pki.issue("timestamps", pki.root("root"), LoopbackPki.Purpose.TIMESTAMPS)

	val factory = DssServiceFactory(mockk(relaxed = true))
	val trustStore = FileTrustStore(tempdir().toPath())
	val config = DocumentOperations(factory, trustStore, tempdir()).config
	val anchors = runBlocking {
		trustStore.add(TrustScope.Global, costly.trustAnchor, TrustedCertificateType.ANY).shouldBeRight()
		trustStore.resolve(TrustScope.Global).shouldBeRight()
	}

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
		validator.setProcessExecutor(WorkCheckingProcessExecutor())
		validator.validateDocument()
	}

	/** The operations of the repositories that check a document, by name. */
	val operations = mapOf<String, (ByteArray) -> Unit>(
		"validation" to {
			validate(it, factory.buildValidationCertificateVerifier(config, anchors).verifier, comparesPages = true)
		},
		"renewal check" to { validate(it, factory.buildLevelInspectionVerifier(config, anchors).verifier) },
		"extension" to {
			PAdESService(factory.buildExtendCertificateVerifier(config, anchors).verifier).apply {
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

	/** What [operation] makes of [document] within the time that [work] may take. */
	fun outcomeOf(operation: (ByteArray) -> Unit, document: ByteArray, work: DocumentWork): Throwable? {
		val outcome = AtomicReference<Result<Unit>>()
		thread(isDaemon = true) { outcome.set(runCatching { work.run { operation(document) } }) }.join(60_000)
		return checkNotNull(outcome.get()) { "The operation did not end." }.exceptionOrNull()
	}

	/** What [operation] makes of [document] when its time is used up as soon as DSS is in [step]. */
	fun outcomeOf(operation: (ByteArray) -> Unit, document: ByteArray, step: String): Throwable? =
		outcomeOf(operation, document, DocumentWork(DocumentWorkLimits(1.minutes), clockFor(step)))

	/** The documents, the step that takes long on a large one like it, and the operations that take the step. */
	val cases = listOf(
		Triple("certificates for one name and key", costly.twins(3), "TokenIssuerSelector.getIssuer"),
		Triple("a chain whose last issuer is missing", costly.chain(3), "TokenIssuerSelector.getIssuer"),
		Triple("revocation lists", costly.revocationLists(3), "CRLUtils.buildCRLValidity"),
		Triple("revocation lists of no signature", costly.forgottenLists(3), "CRLUtils.buildCRLValidity"),
		Triple("OCSP answers", costly.ocspAnswers(30), "SignatureValidationContext.getAllCertificateSources"),
		Triple("signatures", costly.signatures(2), "AbstractPDFSignatureService.getRevisions"),
		Triple("large keys", costly.certificatesFor(listOf(CostlyKeys().rsa())), "CertificateToken.<init>"),
		Triple("an issuer's name in another order", costly.reorderedIssuer(2), "X500Name.equals"),
		Triple(
			"references to other certificates", costly.certificateReferences(3, 2),
			"SignerIdentifier.isRelatedToCertificate",
		),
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

	/** Documents with a step that nothing can end, and the operations that take the step. */
	val refusedBeforehand = listOf(
		Triple("a name of accents", costly.holderNamed("a" + "\u0301".repeat(10_000)), operations.keys),
		Triple("a certificate with many extensions", costly.extensions(500), operations.keys),
		Triple("a certificate with long identifiers", costly.longIdentifiers(10), operations.keys),
		Triple("a serial number longer than any key", costly.serialNumber(2_049), operations.keys),
		Triple("a signature with many references", costly.certificateReferences(500, 1), operations.keys),
		Triple("references without a digest, one in each list", costly.ocspReferences(500, 2), operations.keys),
		Triple("a list of references without a digest", costly.ocspReferences(500, 2, 500), operations.keys),
		Triple("a responder whose name has many parts", costly.ocspReferences(1, 500), operations.keys),
		Triple("a signature with many timestamps", costly.signatureTimestamps(20), operations.keys),
		Triple("timestamps over many certificates", costly.strangers(1_000, 14), operations.keys),
		Triple("a chain that allows any policy twice each time", costly.policies(17, 2), operations.keys - "extension"),
		Triple("a chain that repeats one policy", costly.policies(5, 30, "1.2.3"), operations.keys - "extension"),
		Triple("as many names as excluded names", costly.nameConstraints(500), operations.keys - "extension"),
	)
	for ((name, document, names) in refusedBeforehand) {
		test("$name is refused before DSS works with it") {
			names.forEach { operation ->
				withClue(operation) {
					val work = DocumentWork(DocumentWorkLimits(1.seconds), WorkClock())
					outcomeOf(operations.getValue(operation), document, work)
						.shouldBeInstanceOf<DocumentTooCostlyError>()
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

	test("what no signature needs ends a validation when DSS lists it for the report") {
		val document = costly.strangers(3, timestamps = 1)
		listOf("POEExtraction.init", "ETSIValidationReportBuilder.getPOEProvisioningType").forEach { step ->
			withClue(step) {
				outcomeOf(operations.getValue("validation"), document, step)
					.shouldBeInstanceOf<DocumentTooCostlyError>()
			}
		}
	}

	test("what is ahead of an honest document counts for next to nothing") {
		val authorities = listOf(
			"C=CZ,organizationIdentifier=NTRCZ-26439395,O=První certifikační autorita\\, a.s.," +
				"CN=I.CA Qualified 2 CA/RSA 02/2016",
			"C=HU,L=Budapest,O=NetLock Kft.,OU=Tanúsítványkiadók (Certification Services),CN=NetLock Minősített " +
				"Közjegyzői (Class QA) Tanúsítványkiadó",
			"C=ES,O=FNMT-RCM,OU=CERES,organizationIdentifier=VATES-Q2826004J,CN=AC FNMT Usuarios",
		).map(::X500Name)
		mapOf(
			"complete references of ten certificates with names of twenty parts" to
				costly.completeReferences(List(10) { CostlyDocuments.nameOf(20) }),
			"long names of authorities" to costly.completeReferences(authorities),
			"four signers, for the archive" to costly.archived(4, 10),
			"three timestamps of one signature" to costly.signatureTimestamps(3),
		).forEach { (name, document) ->
			listOf("validation", "renewal check").forEach { operation ->
				withClue("$name: $operation") {
					val work = DocumentWork(DocumentWorkLimits(100.milliseconds), WorkClock())
					outcomeOf(operations.getValue(operation), document, work) shouldBe null
				}
			}
		}
	}

	test("a document with ten signatures and three hundred revocation lists passes with time to spare") {
		val work = DocumentWork(DocumentWorkLimits(1.minutes))
		outcomeOf(operations.getValue("validation"), costly.archived(10, 30), work) shouldBe null
	}

	test("the comparison of the pages ends a validation") {
		outcomeOf(operations.getValue("validation"), costly.signatures(2), "PageComparison.getVisualDifferences")
			.shouldBeInstanceOf<DocumentTooCostlyError>()
	}
})
