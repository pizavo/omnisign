package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.e2e.LocalTestTsa
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import java.io.ByteArrayOutputStream

/**
 * Verifies that the report of a validation warns of attachments and scripts that are not what they were when a
 * signature or a document timestamp was made, and of nothing when only somebody signed or timestamped the document.
 */
class ChangedAttachmentsTest : FunSpec({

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
	val factory = DssServiceFactory(mockk<CredentialStore>(relaxed = true))
	val operations = DocumentOperations(factory, trusted, tempdir(), tsa.url)

	val attachments = LocalizableText.of(MessageKey.VALIDATION_ATTACHMENTS_CHANGED)
	val scripts = LocalizableText.of(MessageKey.VALIDATION_SCRIPTS_CHANGED)

	/** A dictionary with [entries]. */
	fun dictionary(vararg entries: Pair<COSName, COSBase>) =
		COSDictionary().apply { entries.forEach { (key, value) -> setItem(key, value) } }

	/** The data of an attached file with [content]. */
	fun PDDocument.data(content: String): COSBase = document.createCOSStream().apply {
		createOutputStream().use { it.write(content.encodeToByteArray()) }
	}

	/** An attached file with [content]. */
	fun PDDocument.file(content: String) = dictionary(
		COSName.TYPE to COSName.getPDFName("Filespec"), COSName.F to COSString("invoice.xml"),
		COSName.EF to dictionary(COSName.F to data(content)),
	)

	/** The end of a tree of names in which [value] is called [name]. */
	fun names(name: String, value: COSBase) = dictionary(COSName.NAMES to COSArray(listOf(COSString(name), value)))

	/** The dictionary that everything in this document begins with. */
	fun PDDocument.catalog(): COSDictionary = documentCatalog.cosObject

	/** The trees of names of this document. */
	fun PDDocument.trees(): COSDictionary = catalog().getCOSDictionary(COSName.NAMES)

	/** The first file in the tree of attachments. */
	fun PDDocument.attached(): COSDictionary =
		trees().getCOSDictionary(COSName.EMBEDDED_FILES).getCOSArray(COSName.NAMES).getObject(1) as COSDictionary

	/** An invoice of one page with its data attached to it, which also belong to the document if [isListed]. */
	fun invoice(isListed: Boolean = true): ByteArray = PDDocument().use { document ->
		document.addPage(PDPage())
		val file = document.file("<total>100</total>")
		document.catalog().setItem(
			COSName.NAMES, dictionary(COSName.EMBEDDED_FILES to names("invoice.xml", file)),
		)
		if (isListed) document.catalog().setItem(COSName.AF, COSArray(listOf(document.attached())))
		ByteArrayOutputStream().also { document.save(it) }.toByteArray()
	}

	/** This document with what [change] does to it in a revision of its own, to what it returns. */
	fun ByteArray.changed(change: PDDocument.() -> List<COSDictionary>): ByteArray =
		Loader.loadPDF(this).use { document ->
			document.change().forEach { it.isNeedToBeUpdated = true }
			ByteArrayOutputStream().also { document.saveIncremental(it) }.toByteArray()
		}

	/** This document with other data in the attached file, which has the same name. */
	fun ByteArray.exchanged() = changed {
		val data = attached().getCOSDictionary(COSName.EF)
		data.setItem(COSName.F, data("<total>900</total>"))
		listOf(attached(), data)
	}

	/** What a validation says of this document. */
	suspend fun ByteArray.report(): ValidationReport = operations.validate(this).shouldBeRight()

	/** Those of [warnings] that tell of attachments or scripts. */
	fun own(warnings: List<LocalizableText>) = warnings.filter { it == attachments || it == scripts }

	test("an attachment that was exchanged, added or removed after signing is told of, and so is a script") {
		listOf(true, false).forEach { isListed ->
			val signed = pki.signedPdf(signer, document = invoice(isListed))
			val untouched = signed.report().signatures.single()
			untouched.indication shouldBe ValidationIndication.TOTAL_PASSED
			own(untouched.warnings).shouldBeEmpty()

			mapOf(
				"exchanged" to (signed.exchanged() to attachments),
				"added" to (signed.changed {
					val tree = trees().getCOSDictionary(COSName.EMBEDDED_FILES)
					tree.getCOSArray(COSName.NAMES).run {
						add(COSString("other.xml"))
						add(file("other"))
					}
					listOf(tree)
				} to attachments),
				"removed" to (signed.changed {
					trees().removeItem(COSName.EMBEDDED_FILES)
					listOf(trees())
				} to attachments),
				"script" to (signed.changed {
					val script = dictionary(
						COSName.S to COSName.JAVA_SCRIPT, COSName.getPDFName("JS") to COSString("app.alert(1)"),
					)
					trees().setItem(COSName.JAVA_SCRIPT, names("start", script))
					listOf(trees())
				} to scripts),
			).forEach { (what, change) ->
				val (document, message) = change
				withClue("$what, $isListed") {
					document.report().signatures.single().run {
						indication shouldBe ValidationIndication.TOTAL_PASSED
						own(warnings) shouldContainExactly listOf(message)
					}
				}
			}
		}
	}

	test("a file or a script that came with an annotation or a field is told of, and another program that one starts") {
		val launch = COSName.getPDFName("Launch")

		/** An invoice that opens at its page and has [count] bookmarks, the last of which starts the program [name]. */
		fun starting(name: String, count: Int = 1) = Loader.loadPDF(invoice()).use { document ->
			val action = dictionary(COSName.S to launch, COSName.F to COSString(name))
			val last = dictionary(COSName.TITLE to COSString("mark"), COSName.A to action)
			val first = (1 until count).fold(last) { next, _ ->
				dictionary(COSName.TITLE to COSString("mark"), COSName.NEXT to next)
			}
			document.catalog().setItem(COSName.OUTLINES, dictionary(COSName.FIRST to first, COSName.LAST to last))
			val place = COSArray(listOf(document.getPage(0).cosObject, COSName.getPDFName("Fit")))
			document.catalog().setItem(COSName.OPEN_ACTION, place)
			ByteArrayOutputStream().also { document.save(it) }.toByteArray()
		}

		/** This document with an annotation of the kind [subtype] that has [entry] added to its page. */
		fun ByteArray.with(subtype: String, entry: PDDocument.() -> Pair<COSName, COSBase>) = changed {
			val page = getPage(0).cosObject
			val place = COSArray(listOf(10, 10, 30, 30).map { COSInteger.get(it.toLong()) })
			val added = dictionary(
				COSName.SUBTYPE to COSName.getPDFName(subtype), COSName.RECT to place, entry(),
			)
			page.setItem(COSName.ANNOTS, (page.getCOSArray(COSName.ANNOTS) ?: COSArray()).apply { add(added) })
			listOf(page)
		}
		val signed = pki.signedPdf(signer, document = starting("a.pdf"))
		val script = dictionary(COSName.S to COSName.JAVA_SCRIPT, COSName.getPDFName("JS") to COSString("app.alert(1)"))
		val expected = signed.report().signatures.single().warnings

		mapOf(
			signed.with("FileAttachment") { COSName.FS to file("other") } to attachments,
			signed.with("Widget") { COSName.AA to dictionary(COSName.getPDFName("PO") to script) } to scripts,
		).forEach { (document, message) ->
			withClue(message) {
				own(document.report().signatures.single().warnings) shouldContainExactly listOf(message)
			}
		}
		listOf(
			signed.with("Text") { COSName.CONTENTS to COSString("seen") }, pki.signedPdf(second, document = signed),
		).forEach { later -> later.report().signatures.forEach { own(it.warnings).shouldBeEmpty() } }

		/** This document with the program "b.exe" in place of the one that its last bookmark starts. */
		fun ByteArray.startingAnother() = changed {
			val action = catalog().getCOSDictionary(COSName.OUTLINES).getCOSDictionary(COSName.LAST)
				.getCOSDictionary(COSName.A)
			action.setItem(COSName.F, COSString("b.exe"))
			listOf(action)
		}
		val told = signed.startingAnother().report().signatures.single().warnings - expected.toSet()
		told shouldHaveSize 2
		own(told) shouldContainExactly listOf(scripts)
		val many = pki.signedPdf(signer, document = starting("a.pdf", count = 1_200)).startingAnother()
		own(many.report().signatures.single().warnings) shouldContainExactly listOf(scripts)
	}

	test("each signature and timestamp is judged by what it covers") {
		val first = pki.signedPdf(signer, document = invoice())
		val both = pki.signedPdf(second, document = first.exchanged())

		both.report().signatures.map { own(it.warnings) } shouldContainExactly listOf(listOf(attachments), emptyList())
		val archived = operations.extend(first).shouldBeRight().outputBytes
		archived.exchanged().report().run {
			val all = this.timestamps + signatures.flatMap { it.timestamps }

			signatures.forEach { own(it.warnings) shouldContainExactly listOf(attachments) }
			all.filter { own(it.warnings) == listOf(attachments) } shouldHaveSize 1
		}
	}

	test("a signature, a timestamp or revocation data on top is no change of what is attached") {
		val signed = pki.signedPdf(signer, document = invoice())

		listOf(pki.signedPdf(second, document = signed), operations.extend(signed).shouldBeRight().outputBytes)
			.forEach { later ->
				val report = later.report()
				val all = report.timestamps + report.signatures.flatMap { it.timestamps }

				(report.signatures.flatMap { it.warnings } + all.flatMap { it.warnings }).let(::own).shouldBeEmpty()
			}
	}
})
