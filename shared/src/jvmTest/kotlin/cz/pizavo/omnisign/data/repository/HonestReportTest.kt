package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.e2e.LocalTestTsa
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.modifications.DefaultPdfDifferencesFinder
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import eu.europa.esig.dss.validation.executor.DocumentProcessExecutor
import eu.europa.esig.dss.validation.executor.signature.DefaultSignatureProcessExecutor
import eu.europa.esig.dss.validation.reports.Reports
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import java.util.Date
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that DSS's reports on a document say the same, to the last character, whether or not DSS checks a
 * [DocumentWork] on its way: for signatures up to B-LTA, for several signers, for documents changed after they
 * were signed, and for small ones of the kinds in [CostlyDocuments].
 */
class HonestReportTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }
	val root = pki.root("root")
	val withList = pki.issue("with-list", root, addresses = setOf(LoopbackPki.Address.CRL))
	val withAnswers = pki.issue("with-answers", root, addresses = setOf(LoopbackPki.Address.OCSP))
	val timestamps = pki.issue("timestamps", root, LoopbackPki.Purpose.TIMESTAMPS, setOf(LoopbackPki.Address.CRL))
	val tsa = LocalTestTsa.start(timestamps.p12(), LoopbackPki.PASSWORD)
	afterSpec { tsa.close() }
	val trustStore = FileTrustStore(tempdir().toPath())
	beforeSpec {
		trustStore.add(TrustScope.Global, root.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
	}

	val factory = DssServiceFactory(mockk(relaxed = true))
	val operations = DocumentOperations(factory, trustStore, tempdir(), tsa.url)
	val config = operations.config.copy(validation = ValidationConfig(checkRevocation = false, useEuLotl = false))
	val now = Date()

	/** The reports on [document] by a validator with [verifier] and [objects], which [executor] writes. */
	fun reports(
		document: ByteArray,
		verifier: CertificateVerifier,
		objects: IPdfObjFactory,
		executor: DocumentProcessExecutor = DefaultSignatureProcessExecutor(),
	): Reports =
		PDFDocumentValidator(InMemoryDocument(document, "document.pdf")).apply {
			setCertificateVerifier(verifier)
			setPdfObjFactory(objects)
			setProcessExecutor(executor)
			setValidationTime(now)
		}.validateDocument()

	/** The verifier of a validation, with trust in [root]. */
	suspend fun verifier(): CertificateVerifier {
		val anchors = trustStore.resolve(TrustScope.Global).shouldBeRight()
		return factory.buildValidationCertificateVerifier(config, anchors).verifier
	}

	/** [verifier] without what checks the work, as DSS sets it up by itself. */
	suspend fun plainVerifier(): CertificateVerifier = verifier().apply {
		val own = adjunctCertSources.sources.filterNot { it is WorkCheckingCertificateSource }
		adjunctCertSources.sources shouldHaveSize own.size + 1
		setAdjunctCertSources(ListCertificateSource(own))
		revocationDataVerifier = RevocationDataVerifier.createDefaultRevocationDataVerifier()
	}

	/** DSS's own services, which draw no pages either. */
	fun plainObjects(): IPdfObjFactory = PdfBoxNativeObjectFactory().apply {
		setPdfDifferencesFinder(DefaultPdfDifferencesFinder().apply { setMaximalPagesAmountForVisualComparison(0) })
	}

	/** Expect all four reports on each of [documents] to be the same with and without the checks. */
	suspend fun compare(documents: Map<String, ByteArray>) = documents.forEach { (name, document) ->
		withClue(name) {
			val plain = reports(document, plainVerifier(), plainObjects())
			val clock = WorkClock()
			val verifier = verifier()
			val checked = DocumentWork(DocumentWorkLimits(1.minutes), clock)
				.run { reports(document, verifier, factory.buildPdfObjectFactory(), WorkCheckingProcessExecutor()) }

			clock.reads shouldNotBe 0
			checked.simpleReport.signaturesCount shouldNotBe 0
			checked.xmlDiagnosticData shouldBe plain.xmlDiagnosticData
			checked.xmlDetailedReport shouldBe plain.xmlDetailedReport
			checked.xmlSimpleReport shouldBe plain.xmlSimpleReport
			checked.xmlValidationReport shouldBe plain.xmlValidationReport
		}
	}

	test("signed documents have the same reports") {
		val longTerm = operations.sign(withList).shouldBeRight().outputBytes
		val twice = operations.sign(withAnswers, longTerm).shouldBeRight().outputBytes
		compare(
			mapOf(
				"a signature" to pki.signedPdf(withList),
				"a signature with a timestamp" to pki.signedPdf(withAnswers, timestamps = timestamps),
				"a signature for the long term" to longTerm,
				"two signers" to twice,
				"three signers with an archive timestamp" to
					operations.sign(withList, twice, SignatureLevel.PADES_BASELINE_LTA).shouldBeRight().outputBytes,
			)
		)
	}

	test("small documents of the costly kinds have the same reports") {
		val costly = CostlyDocuments()
		trustStore.add(TrustScope.Global, costly.trustAnchor, TrustedCertificateType.ANY).shouldBeRight()
		compare(
			mapOf(
				"certificates for one name and key" to costly.twins(4),
				"a chain" to costly.chain(4),
				"revocation lists" to costly.revocationLists(4),
				"revocation lists of no signature" to costly.forgottenLists(4),
				"OCSP answers" to costly.ocspAnswers(4),
				"signatures" to costly.signatures(3),
				"timestamps" to costly.timestamps(3),
				"references" to costly.references(20),
				"entries" to costly.entries(20),
				"annotations" to costly.annotations(20),
				"an issuer's name in another order" to costly.reorderedIssuer(5),
				"references to other certificates" to costly.certificateReferences(3, 5),
				"references to OCSP answers" to costly.ocspReferences(3, 5),
				"references to revocation lists that nobody needs" to costly.listReferences(3, 4, dictionaries = 2),
				"a timestamp with references and certificates" to costly.timestampReferences(3, 4, later = 1),
				"complete references" to costly.completeReferences(List(3) { CostlyDocuments.nameOf(it + 1) }),
				"timestamps of a signature" to costly.signatureTimestamps(3),
				"certificates that nobody needs" to costly.strangers(4, timestamps = 2),
				"a name with accents" to costly.holderNamed("Nguye\u0302\u0303n Thi\u0323 Minh Khai"),
				"unknown extensions" to costly.extensions(40),
				"policies" to costly.policies(3, 2),
				"a policy named twice by mistake" to costly.policies(4, 2, "1.2.3"),
				"names and excluded names" to costly.nameConstraints(20),
			)
		)
	}
})
