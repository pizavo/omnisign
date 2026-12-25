package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.e2e.LocalTestTsa
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESTimestampParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pdf.modifications.DefaultPdfObjectModificationsFinder
import eu.europa.esig.dss.pdf.modifications.PdfObjectModificationsFinder
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.tsp.KeyEntityTSPSource
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNull
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDStream
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField
import java.io.ByteArrayOutputStream

/**
 * Verifies that a validation tells of what was changed after signing whatever the changed document says about its
 * pages, and that it says so when it cannot compare the document with what a signature or a timestamp covers.
 */
class UncomparedStateTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }
	val root = pki.root("root")
	val signer = pki.issue("signer", root, addresses = setOf(LoopbackPki.Address.CRL))
	val second = pki.issue("second", root, addresses = setOf(LoopbackPki.Address.CRL))
	val timestamps =
		pki.issue("timestamps", root, LoopbackPki.Purpose.TIMESTAMPS, addresses = setOf(LoopbackPki.Address.CRL))
	val tsa = LocalTestTsa.start(timestamps.p12(), LoopbackPki.PASSWORD)
	afterSpec { tsa.close() }
	val trusted = FileTrustStore(tempdir().toPath())
	beforeSpec {
		trusted.add(TrustScope.Global, root.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
	}
	val directory = tempdir()
	val factory = DssServiceFactory(mockk<CredentialStore>(relaxed = true))
	val operations = DocumentOperations(factory, trusted, directory, tsa.url)
	val message = LocalizableText.of(MessageKey.VALIDATION_STATE_NOT_COMPARED)

	/** A page of this document that is painted in [gray]. */
	fun PDDocument.page(gray: String) = PDPage().apply {
		setContents(PDStream(this@page).apply {
			createOutputStream().use { it.write("$gray g 0 0 100 100 re f".encodeToByteArray()) }
		})
	}

	/** Say that this document has [count] pages. */
	fun PDDocument.claim(count: Int) = pages.cosObject.setInt(COSName.COUNT, count)

	/** A document of two pages and what [adjust] does to it. */
	fun document(adjust: PDDocument.() -> Unit = {}): ByteArray = PDDocument().use { document ->
		listOf("0.2", "0.4").forEach { document.addPage(document.page(it)) }
		document.adjust()
		ByteArrayOutputStream().also { document.save(it) }.toByteArray()
	}

	/** This document with what [change] does to it in a revision of its own, to what it returns. */
	fun ByteArray.changed(change: PDDocument.() -> List<COSDictionary>): ByteArray =
		Loader.loadPDF(this).use { document ->
			document.change().forEach { it.isNeedToBeUpdated = true }
			ByteArrayOutputStream().also { document.saveIncremental(it) }.toByteArray()
		}

	/** This document with a page more, which says it has [count]. */
	fun ByteArray.withPage(count: Int) = changed {
		val added = page("0.6").also(::addPage)
		claim(count)
		listOf(added.cosObject, pages.cosObject)
	}

	/** This document with other contents on its first page, which says it has [count]. */
	fun ByteArray.repainted(count: Int = 2) = changed {
		val first = getPage(0).apply { setContents(PDStream(this@changed, "0.9 g 0 0 100 100 re f".byteInputStream())) }
		claim(count)
		listOf(first.cosObject, pages.cosObject)
	}

	/** What a validation by [by] says of this document. */
	suspend fun ByteArray.report(by: DocumentOperations = operations): ValidationReport =
		by.validate(this).shouldBeRight()

	/** Operations that cannot compare a document with its states that have one of these [numbers] of signatures. */
	fun failingAt(vararg numbers: Int): DocumentOperations {
		val finder = PdfObjectModificationsFinder { signed, final ->
			check(signed.extractSigDictionaries().size !in numbers) { "This state cannot be compared" }
			DefaultPdfObjectModificationsFinder().find(signed, final)
		}
		val failing = spyk(factory) {
			every { buildPdfObjectFactory() } answers {
				callOriginal().apply { setPdfObjectModificationsFinder(finder) }
			}
		}
		return DocumentOperations(failing, trusted, directory, tsa.url)
	}

	/** Expect this signature to have failed because nobody knows whether the document was changed after it. */
	fun SignatureValidationResult.shouldBeUncompared() = withClue("$signedBy: $errors $warnings") {
		indication shouldBe ValidationIndication.TOTAL_FAILED
		subIndication shouldBe "FORMAT_FAILURE"
		errors shouldContainExactly listOf(message)
		warnings.filter { it == message || "isual" in it.english() }.shouldBeEmpty()
	}

	/** The warnings of this signature that [untouched], the same one in the document as it was, does not have. */
	fun SignatureValidationResult.changesSince(untouched: SignatureValidationResult) =
		warnings.filterNot(untouched.warnings::contains)

	val signed = pki.signedPdf(signer, document = document())
	val twice = pki.signedPdf(second, document = signed)

	test("a page that was added fails the signature, however many pages the document says it has") {
		signed.report().signatures.single().indication shouldBe ValidationIndication.TOTAL_PASSED
		assertSoftly {
			listOf(3, 2, 9).forEach { count ->
				val signature = signed.withPage(count).report().signatures.single()
				withClue("$count: ${signature.errors} ${signature.warnings}") {
					signature.indication shouldBe ValidationIndication.TOTAL_FAILED
					signature.subIndication shouldBe "FORMAT_FAILURE"
					signature.errors.filter { it == message }.shouldBeEmpty()
				}
			}
		}
	}

	test("a page that was added fails the signature also when only some programs take it for one") {
		assertSoftly {
			listOf(
				"no other pages below it" to { page: COSDictionary -> page.setItem(COSName.KIDS, COSArray()) },
				"the type of a list" to { page: COSDictionary -> page.setItem(COSName.TYPE, COSName.PAGES) },
			).forEach { (what, change) ->
				val added = signed.withPage(count = 3).changed {
					listOf(getPage(2).cosObject.also(change))
				}
				val signature = added.report().signatures.single()
				withClue("$what: ${signature.errors} ${signature.warnings}") {
					signature.indication shouldBe ValidationIndication.TOTAL_FAILED
					signature.subIndication shouldBe "FORMAT_FAILURE"
				}
			}
		}
	}

	test("a page that a changed number of pages hides or shows fails the signature") {
		/** This document, which says it has [count] pages now. */
		fun ByteArray.claiming(count: Int) = changed { claim(count); listOf(pages.cosObject) }

		assertSoftly {
			listOf(document() to 1, document { claim(1) } to 2).forEach { (document, count) ->
				val signature = pki.signedPdf(signer, document = document).claiming(count).report().signatures.single()
				withClue("$count: ${signature.errors} ${signature.warnings}") {
					signature.indication shouldBe ValidationIndication.TOTAL_FAILED
					signature.subIndication shouldBe "FORMAT_FAILURE"
					signature.errors.filter { it == message }.shouldBeEmpty()
				}
			}
		}
		val untouched = signed.report().signatures.single()
		signed.claiming(9).report().signatures.single().run {
			indication shouldBe ValidationIndication.TOTAL_PASSED
			changesSince(untouched) shouldHaveSize 1
		}
	}

	test("a page that was changed gives the same warnings, however many pages the document says it has") {
		val untouched = signed.report().signatures.single()
		val expected = signed.repainted(count = 2).report().signatures.single().changesSince(untouched)

		withClue(expected) { expected shouldHaveSize 2 }
		signed.repainted(count = 9).report().signatures.single().changesSince(untouched) shouldContainAll expected
	}

	test("a signature that cannot be compared says so, and the others are compared") {
		val changed = twice.repainted()
		val expected = changed.report().signatures
		expected.forEach { it.warnings.filter { warning -> "isual" in warning.english() } shouldHaveSize 1 }

		listOf(1, 2).forEach { number ->
			val signatures = changed.report(failingAt(number)).signatures

			signatures[number - 1].shouldBeUncompared()
			signatures[2 - number].run {
				indication shouldBe ValidationIndication.TOTAL_PASSED
				errors.shouldBeEmpty()
				warnings shouldBe expected[2 - number].warnings
			}
		}
		changed.report(failingAt(1, 2)).signatures.onEach { it.shouldBeUncompared() } shouldHaveSize 2
	}

	test("a document timestamp that cannot be compared says so, and the signature under it is compared") {
		val changed = operations.sign(signer, document(), SignatureLevel.PADES_BASELINE_LTA).shouldBeRight()
			.outputBytes.repainted()
		val report = changed.report(failingAt(2))

		report.signatures.single().run {
			indication shouldBe ValidationIndication.TOTAL_PASSED
			errors.shouldBeEmpty()
			warnings.filter { "isual" in it.english() } shouldHaveSize 1
		}
		val all = report.timestamps + report.signatures.flatMap { it.timestamps }
		all shouldHaveSize 2
		all.filter { message in it.errors }.shouldNotBeEmpty().forEach { timestamp ->
			timestamp.indication shouldBe ValidationIndication.TOTAL_FAILED
			timestamp.errors shouldContainExactly listOf(message)
		}
		all.filterNot { message in it.errors }.shouldNotBeEmpty()
			.forEach { it.warnings.contains(message) shouldBe false }
	}

	test("a document timestamp without a signature says so too") {
		val chain = timestamps.chain.map { it.certificate }
		val service = PAdESService(CommonCertificateVerifier(true)).apply {
			setPdfObjFactory(PdfBoxNativeObjectFactory())
			setTspSource(
				KeyEntityTSPSource(timestamps.privateKey, timestamps.certificate, chain)
					.apply { setTsaPolicy("1.3.6.1.4.1.99999.1") }
			)
		}
		val timestamped = service.timestamp(InMemoryDocument(document()), PAdESTimestampParameters())
			.openStream().use { it.readBytes() }

		timestamped.report(failingAt(1)).timestamps.single().errors.shouldBeEmpty()
		timestamped.repainted().report().timestamps.single().errors.shouldBeEmpty()
		timestamped.repainted().report(failingAt(1)).timestamps.single().run {
			indication shouldBe ValidationIndication.TOTAL_FAILED
			errors shouldContainExactly listOf(message)
		}
	}

	test("a signature that nothing follows does not depend on the comparison") {
		val untouched = signed.report().signatures.single()

		listOf("", "\n", "\r\n%%EOF \n").forEach { rest ->
			withClue("'$rest'") {
				(signed + rest.encodeToByteArray()).report(failingAt(1)).signatures.single().run {
					indication shouldBe ValidationIndication.TOTAL_PASSED
					errors.shouldBeEmpty()
					warnings shouldBe untouched.warnings
				}
			}
		}
		(signed + "\n1".encodeToByteArray()).report(failingAt(1)).signatures.single().shouldBeUncompared()
		twice.report(failingAt(2)).signatures.forEach { it.indication shouldBe ValidationIndication.TOTAL_PASSED }
	}

	test("honest documents keep their verdict, also those that were damaged when they were signed") {
		val damages = mapOf<String, PDDocument.() -> Unit>(
			"nothing" to {},
			"too few pages" to { claim(1) },
			"too many pages" to { claim(9) },
			"a page that is missing" to { pages.cosObject.getCOSArray(COSName.KIDS).add(COSNull.NULL) },
			"a number among the pages" to { pages.cosObject.getCOSArray(COSName.KIDS).add(COSInteger.ONE) },
			"pages within themselves" to { pages.cosObject.getCOSArray(COSName.KIDS).add(pages.cosObject) },
			"a page without a type" to { getPage(1).cosObject.removeItem(COSName.TYPE) },
			"annotations that are none" to {
				getPage(1).cosObject.setItem(COSName.ANNOTS, COSArray(listOf(COSInteger.ONE)))
			},
		)

		assertSoftly {
			damages.forEach { (what, damage) ->
				val once = pki.signedPdf(signer, document = document(damage))
				mapOf(
					"signed" to once,
					"signed twice" to pki.signedPdf(second, document = once),
					"for the long term" to
						operations.sign(signer, document(damage), SignatureLevel.PADES_BASELINE_LTA).shouldBeRight()
							.outputBytes,
				).forEach { (how, document) ->
					document.report().run {
						withClue("$what, $how: ${signatures.map { it.errors + it.warnings }}") {
							signatures.size shouldNotBe 0
							signatures.forEach { signature ->
								signature.indication shouldBe ValidationIndication.TOTAL_PASSED
								signature.warnings.filter { it == message }.shouldBeEmpty()
							}
							(this.timestamps + signatures.flatMap { it.timestamps }).forEach {
								it.indication shouldBe ValidationIndication.TOTAL_PASSED
							}
						}
					}
				}
			}
		}
	}

	test("a form that is filled in after signing leaves the signature its verdict") {
		val form = document {
			val fields = PDAcroForm(this).also { documentCatalog.acroForm = it }
			fields.fields = listOf(PDTextField(fields).apply { partialName = "Name" })
		}

		pki.signedPdf(signer, document = form).changed {
			listOf(documentCatalog.acroForm.getField("Name").cosObject.apply { setString(COSName.V, "Jan") })
		}.report().signatures.single().run {
			indication shouldBe ValidationIndication.TOTAL_PASSED
			warnings.filter { it == message }.shouldBeEmpty()
		}
	}
})
