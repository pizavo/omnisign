package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.DocumentOutline
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.e2e.TestPki
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInteger
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNull
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText
import org.apache.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that signing, extending and renewing keep all that a damaged document holds: its pages, its attachments,
 * its earlier signatures and its encryption. A document that opens whole and would lose a part to the operation is
 * refused before the key is used and before the timestamp server is asked for anything, and its file stays as it is.
 */
class LosingDocumentTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	val scene = autoClose(LoopbackSigning(tempdir()))
	val first = scene.signer("A First")
	val second = scene.signer("B Second")
	val config = ResolvedConfig.resolve(scene.global(), null, null).shouldBeRight()

	/** This document as [change] leaves it, written with its objects packed as [how] says. */
	fun PDDocument.written(how: CompressParameters = CompressParameters.NO_COMPRESSION): ByteArray =
		use { ByteArrayOutputStream().also { out -> it.save(out, how) }.toByteArray() }

	/** A document of two pages with a text each and two attachments, with its objects packed as [how] says. */
	fun document(how: CompressParameters = CompressParameters.NO_COMPRESSION): ByteArray = PDDocument().run {
		listOf("first", "second").forEach { text ->
			val page = PDPage().also(::addPage)
			PDPageContentStream(this, page).use {
				it.beginText()
				it.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
				it.showText("The $text page")
				it.endText()
			}
		}
		val files = listOf("a.txt", "b.txt").associateWith { name ->
			PDComplexFileSpecification().apply {
				file = name
				embeddedFile = PDEmbeddedFile(this@run, "What is in $name".byteInputStream())
			}
		}
		documentCatalog.names = PDDocumentNameDictionary(documentCatalog).apply {
			embeddedFiles = PDEmbeddedFilesNameTreeNode().apply { names = files }
		}
		written(how)
	}

	/** What somebody who opens this document finds in it, one line for each part. */
	fun ByteArray.parts(): List<String> = Loader.loadPDF(this).use { document ->
		val texts = (1..document.numberOfPages).map { page ->
			PDFTextStripper().apply { startPage = page; endPage = page }.getText(document).trim()
		}
		val files = document.documentCatalog.names?.embeddedFiles?.names.orEmpty().map { (name, file) ->
			"$name: ${file?.embeddedFile?.toByteArray()?.decodeToString()}"
		}
		val signatures = document.signatureDictionaries
			.map { "${it.byteRange.toList()} ${it.contents.toHexString()}" }
		val notes = document.pages.flatMap { it.annotations }.filterIsInstance<PDAnnotationText>().map { it.contents }
		listOf(texts, files, signatures, notes, listOf("encrypted: ${document.isEncrypted}")).flatten()
	}

	/** This document with [change] made to its text, each byte of which is one character. */
	fun ByteArray.changed(change: (String) -> String): ByteArray =
		change(toString(Charsets.ISO_8859_1)).toByteArray(Charsets.ISO_8859_1)

	/** Where this document says that its cross-reference is. */
	fun ByteArray.start(): Int =
		toString(Charsets.ISO_8859_1).substringAfterLast("startxref").trim().substringBefore('\n').trim().toInt()

	/** This document with [place] as the one where it says that its cross-reference is. */
	fun ByteArray.startingAt(place: Int): ByteArray = changed { text ->
		text.substringBeforeLast("startxref") + "startxref\n$place\n%%EOF\n"
	}

	/**
	 * This document once another program has added a small object to it, which has [content], with a cross-reference
	 * that names [previous] as the place of the one before it: a table, or a stream.
	 */
	fun ByteArray.updated(previous: Int, asStream: Boolean = false, content: String = "<</Note(small)>>"): ByteArray =
		changed { text ->
			val trailer = "/Size 1000/Prev $previous" + listOf("/Root \\d+ 0 R", "/Info \\d+ 0 R", "/ID ?\\[[^]]*]")
				.mapNotNull { Regex(it).findAll(text).lastOrNull()?.value }.joinToString("")
			val added = "900 0 obj\n$content\nendobj\n"
			val place = text.length + added.length
			val row = { type: Int, at: Int -> "%02x%06x00".format(type, at) }
			val listed = if (asStream) {
				"901 0 obj\n<</Type/XRef$trailer/W[1 3 1]/Index[900 2]/Filter/ASCIIHexDecode/Length 21>>stream\n" +
					"${row(1, text.length)}${row(1, place)}>\nendstream\nendobj\n"
			} else {
				"xref\n900 1\n%010d 00000 n \ntrailer\n<<$trailer>>\n".format(text.length)
			}
			"$text$added${listed}startxref\n$place\n%%EOF\n"
		}

	/** This document with [change] made to its objects. */
	fun ByteArray.with(change: PDDocument.() -> Unit): ByteArray =
		Loader.loadPDF(this).apply(change).written()

	/** This document with [items] as the annotations of its first page. */
	fun ByteArray.annotated(vararg items: COSBase): ByteArray = with {
		getPage(0).cosObject.setItem(COSName.ANNOTS, COSArray().apply { items.forEach(::add) })
	}

	/** A note with [text] that can stand among the annotations of a page. */
	fun note(text: String): COSBase = PDAnnotationText().apply { contents = text }.cosObject

	/** This document without the last [count] rows of its last cross-reference table. */
	fun ByteArray.withoutLastRows(count: Int): ByteArray = changed { text ->
		val place = text.lastIndexOf("\nxref\n") + 1
		val trailer = text.indexOf("trailer", place)
		val rows = text.substring(place, trailer)
		val head = Regex("""(?m)^(\d+) (\d+)\r?\n(?=\d{10} )""").findAll(rows).last()
		val (number, listed) = head.destructured
		text.substring(0, place) + rows.substring(0, head.range.first) + "$number ${listed.toInt() - count}\n" +
			rows.substring(head.range.last + 1).dropLast(20 * count) + text.substring(trailer)
	}

	/** This document with so much after its end that the end is not found. */
	fun ByteArray.withLongTail(): ByteArray = this + ByteArray(3_000) { 'x'.code.toByte() }

	/** This document as only its owner may change it, although anybody can open it. */
	fun ByteArray.ofOwner(): ByteArray = Loader.loadPDF(this).run {
		protect(StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 })
		written()
	}

	/** What [signer] signing [document] at [level] gives, with a [look] if any, when [detector] is asked about it. */
	suspend fun sign(
		document: ByteArray,
		signer: TestPki.Leaf = first,
		level: SignatureLevel = PADES_BASELINE_B,
		detector: DocumentInputErrorDetector = DocumentInputErrorDetector(),
		look: VisibleSignatureParameters? = null,
	): OperationResult<SigningResult> =
		scene.signing(signer, scene.trusting(scene.signerCa, scene.timestampCa), detector = detector)
			.signDocument(scene.parameters(signer, level, document, config).copy(visibleSignature = look))

	/** This document once [signer] has signed it at [level]. */
	suspend fun ByteArray.signedBy(signer: TestPki.Leaf, level: SignatureLevel = PADES_BASELINE_B): ByteArray =
		sign(this, signer, level).shouldBeRight().outputBytes

	/** What extending [document] to [level] gives when [detector] is asked about it. */
	suspend fun extend(
		document: ByteArray,
		level: SignatureLevel,
		detector: DocumentInputErrorDetector = DocumentInputErrorDetector(),
	): OperationResult<ArchivingResult> =
		scene.archiving(scene.trusting(scene.signerCa, scene.timestampCa), detector = detector)
			.extendDocument(ArchivingParameters(document, "contract.pdf", level, config))

	/** Check that [operation] opens no token and asks for no timestamp. */
	suspend fun spendingNothing(operation: suspend () -> Unit) {
		val before = scene.tokensOpened.get() to scene.tsa.requestedDigests.size
		operation()
		scene.tokensOpened.get() to scene.tsa.requestedDigests.size shouldBe before
	}

	val plain = document()

	/** What becomes of a document whose last table lists all but its last objects, which are attachments. */
	val withoutRows = listOf(3, 4).associate { "a table that lacks its last $it rows" to plain.withoutLastRows(it) }

	/** A signed document whose last table does not list all of its validation data. */
	val withoutData: suspend () -> ByteArray = { plain.signedBy(first, PADES_BASELINE_LT).withoutLastRows(2) }

	/**
	 * A document that two have signed and another program has updated, whose last cross-reference names the place near
	 * that of the first signature, so that nothing leads to the second.
	 */
	fun withoutSecondSignature(asStream: Boolean): Pair<RenewFileStatus.Status, suspend () -> ByteArray> =
		RenewFileStatus.Status.ERROR to {
			val older = plain.signedBy(first)
			older.signedBy(second).updated(previous = older.start() + 10, asStream)
		}

	/**
	 * Documents that were signed and damaged since, all of which open as if nothing were missing, and what a renewal
	 * says of each. It sees a broken signature where the bytes of one are damaged.
	 */
	val damaged = mapOf<String, Pair<RenewFileStatus.Status, suspend () -> ByteArray>>(
		"an encryption that a long tail hides" to
			(RenewFileStatus.Status.ERROR to { plain.ofOwner().signedBy(first).withLongTail() }),
		"an older revision named near its place" to (
			RenewFileStatus.Status.ERROR to {
				val older = plain.signedBy(first)
				older.signedBy(second, PADES_BASELINE_LT).startingAt(older.start() + 3)
			}
		),
		"an older revision named in its place" to (
			RenewFileStatus.Status.ERROR to {
				val older = plain.signedBy(first)
				older.signedBy(second, PADES_BASELINE_LT).startingAt(older.start())
			}
		),
		"a wrong place that is nearest to the first revision" to (
			RenewFileStatus.Status.ERROR to
				{ plain.signedBy(first).signedBy(second, PADES_BASELINE_LT).startingAt(17) }
		),
		"a later table that skips a signature" to withoutSecondSignature(asStream = false),
		"a later stream that skips a signature" to withoutSecondSignature(asStream = true),
		"a later table that skips every signature" to (
			RenewFileStatus.Status.ERROR to {
				plain.signedBy(first).signedBy(second).updated(previous = plain.start())
			}
		),
		"a wrong place for the table that its only signature ends with" to
			(RenewFileStatus.Status.ERROR to { plain.signedBy(first).startingAt(17) }),
		"an end within the last object of a signature" to (
			RenewFileStatus.Status.ERROR to {
				plain.signedBy(first).signedBy(second).changed { it.substring(0, it.lastIndexOf(" 0 obj") + 30) }
			}
		),
		"a table that lacks the last rows of the signature" to
			(RenewFileStatus.Status.UNRECOVERABLE to { plain.signedBy(first).withoutLastRows(2) }),
		"a table that lacks the last rows of its validation data" to
			(RenewFileStatus.Status.ERROR to withoutData),
	)

	/** A detector that says of no document that it would lose something, for one that nobody foresaw. */
	val unaware = spyk<DocumentInputErrorDetector>().also {
		every { it.outline(any()) } returns
			DocumentOutline(losesObjectsInUpdate = false, isSigned = true, mayForbidSignature = false)
	}

	/** What renewing the file of [document] gives when [detector] is asked about it, and what is in the file then. */
	suspend fun renewed(
		document: ByteArray,
		detector: DocumentInputErrorDetector = DocumentInputErrorDetector(),
	): Pair<RenewFileStatus, ByteArray> {
		val file = File(tempdir(), "contract.pdf").apply { writeBytes(document) }
		val trust = scene.trusting(scene.signerCa, scene.timestampCa)
		val outcome = scene.renewing(file) { scene.archiving(trust, configuration = it, detector = detector) }()
			.shouldNotBeNull().jobs.single().files.single()
		return outcome to file.readBytes()
	}

	withoutRows.forEach { (name, document) ->
		test("a document with $name opens whole and is signed at no level") {
			document.parts() shouldBe plain.parts()

			spendingNothing {
				SignatureLevel.entries.forAll { level ->
					sign(document, level = level).shouldBeLeft() shouldBe SigningError.breaksWhenChanged()
				}
			}
		}
	}

	test("a document of which PDFBox would drop a part is refused before anything is spent on it") {
		val document = plain.with {
			documentCatalog.cosObject.setItem(COSName.ACRO_FORM, COSArray().apply { add(COSString("a form")) })
		}

		spendingNothing {
			SignatureLevel.entries.forAll { level ->
				sign(document, level = level).shouldBeLeft() shouldBe SigningError.breaksWhenChanged()
			}
		}
		sign(document, detector = unaware).shouldBeLeft() shouldBe SigningError.breaksWhenChanged()
	}

	damaged.forEach { (name, expected) ->
		val (status, documentWithIt) = expected

		test("a signed document with $name is not signed again, nor extended") {
			val document = documentWithIt()

			spendingNothing {
				SignatureLevel.entries.forAll { level ->
					sign(document, second, level).shouldBeLeft() shouldBe SigningError.breaksWhenChanged()
				}
				SignatureLevel.entries.drop(1).forAll { level ->
					extend(document, level).shouldBeLeft() shouldBe ArchivingError.breaksWhenChanged()
				}
			}
		}

		test("a renewal leaves the file of a document with $name as it is") {
			val document = documentWithIt()

			spendingNothing {
				val (outcome, left) = renewed(document)

				outcome.status shouldBe status
				if (status == RenewFileStatus.Status.ERROR) {
					outcome.message shouldBe ArchivingError.breaksWhenChanged().message
				}
				left shouldBe document
			}
		}
	}

	test("a document that lacks a part once it is signed or extended is not handed out, though nobody foresaw it") {
		withoutRows.values.forAll { document ->
			listOf(PADES_BASELINE_B, PADES_BASELINE_LT).forAll { level ->
				sign(document, level = level, detector = unaware).shouldBeLeft() shouldBe
					SigningError.breaksWhenChanged()
			}
		}
		val extended = withoutData()
		extend(extended, PADES_BASELINE_LTA, unaware).shouldBeLeft() shouldBe ArchivingError.breaksWhenChanged()

		val (outcome, left) = renewed(extended, unaware)
		outcome.status shouldBe RenewFileStatus.Status.ERROR
		outcome.message shouldBe ArchivingError.breaksWhenChanged().message
		left shouldBe extended
	}

	test("a renewal finds out that a document would lose a part before it asks for a timestamp") {
		val losing = spyk<DocumentInputErrorDetector>().also { every { it.keepsAll(any(), any()) } returns false }
		listOf(PADES_BASELINE_B, PADES_BASELINE_T).forAll { level ->
			val document = plain.signedBy(first, level)

			spendingNothing {
				val (outcome, left) = renewed(document, losing)
				outcome.status shouldBe RenewFileStatus.Status.ERROR
				outcome.message shouldBe ArchivingError.breaksWhenChanged().message
				left shouldBe document
			}
		}
	}

	/** This document with a comment after its first line, so that every place it names is a few bytes off. */
	fun ByteArray.withOffsetsOff(): ByteArray = changed { it.replaceFirst("\n", "\n%moved\n") }

	/** This document with a row in the middle of its table that says its object is gone. */
	fun ByteArray.withoutRow(number: Int): ByteArray = changed { text ->
		val rows = Regex("""\d{10} \d{5} n""").findAll(text).toList()
		text.replaceRange(rows[number].range, "0000000000 65535 f")
	}

	val packed = document(CompressParameters.DEFAULT_COMPRESSION)

	mapOf(
		"nothing wrong" to plain,
		"packed objects" to packed,
		"places that are a few bytes off" to plain.withOffsetsOff(),
		"packed objects and places that are a few bytes off" to packed.withOffsetsOff(),
		"a wrong number of objects" to plain.changed { it.replace(Regex("/Size \\d+"), "/Size 3") },
		"a few bytes after its end" to plain + "more".encodeToByteArray(),
		"packed objects and a few bytes after its end" to packed + "more".encodeToByteArray(),
		"a wrong place for its only table" to plain.startingAt(17),
		"packed objects and a wrong place for its only table" to packed.startingAt(17),
		"no end" to plain.changed { it.substringBeforeLast("startxref") },
		"a table that lacks a row in the middle" to plain.withoutRow(8),
		"an encryption" to plain.ofOwner(),
		"an update by another program" to plain.updated(plain.start()),
		"an update by another program that names a place near the right one" to
			plain.updated(plain.start() + 3, asStream = true),
		"an empty entry in front of a note" to plain.annotated(COSNull.NULL, note("One"), COSNull.NULL, note("Two")),
		"a reference to an object that does not exist in front of a note" to
			plain.annotated(COSString("AAAA"), note("One")).changed { it.replace("(AAAA)", "99 0 R") },
		"something else than annotations among its notes" to
			plain.annotated(COSInteger.ONE, note("One"), COSArray(), note("Two")),
		"something else than a list for its annotations and its fields" to plain.with {
			getPage(1).cosObject.setItem(COSName.ANNOTS, COSDictionary())
			getPage(0).cosObject.setItem(COSName.ANNOTS, COSInteger.ONE)
			documentCatalog.cosObject.setItem(
				COSName.ACRO_FORM, COSDictionary().apply { setItem(COSName.FIELDS, COSDictionary()) },
			)
		},
		"extensions in an object of its own" to plain.with {
			val adobe = COSDictionary().apply {
				setItem(COSName.getPDFName("BaseVersion"), COSName.getPDFName("1.7"))
				setInt(COSName.getPDFName("ExtensionLevel"), 3)
			}
			documentCatalog.cosObject.setItem(
				COSName.getPDFName("Extensions"), COSDictionary().apply { setItem(COSName.getPDFName("ADBE"), adobe) },
			)
		}.changed { it.replaceFirst(Regex("%PDF-1\\.\\d"), "%PDF-1.7") },
		"an update that attaches a PDF without packing it" to plain.updated(
			plain.start(),
			content = "<</Length ${plain.size}>>stream\n${plain.toString(Charsets.ISO_8859_1)}\nendstream",
		),
	).forEach { (name, document) ->
		test("a document with $name keeps all its parts while it is signed twice, once visibly, and extended") {
			val look = VisibleSignatureParameters(x = 20f, y = 20f, width = 200f, height = 60f)
			document.parts().take(4) shouldBe plain.parts().take(4)

			val signed = sign(document, first, PADES_BASELINE_LT, look = look).shouldBeRight().outputBytes
			signed.parts() shouldContainAll document.parts()
			val signedTwice = signed.signedBy(second)
			signedTwice.parts() shouldContainAll signed.parts()
			val extended = extend(signedTwice, PADES_BASELINE_LTA).shouldBeRight().outputBytes

			extended.parts() shouldContainAll signedTwice.parts()
		}
	}

	mapOf<String, suspend () -> ByteArray>(
		"whose places are a few bytes off" to { plain.withOffsetsOff().signedBy(first) },
		"with an empty entry in front of its notes" to {
			plain.annotated(COSNull.NULL, note("One")).signedBy(first)
		},
		"that another program has updated between and after its signatures" to {
			val older = plain.signedBy(first)
			val signedTwice = older.updated(older.start()).signedBy(second)
			signedTwice.updated(signedTwice.start(), asStream = true)
		},
	).forEach { (which, documentWithIt) ->
		test("a renewal keeps all parts of a document $which") {
			val document = documentWithIt()

			val (outcome, renewed) = renewed(document)

			outcome.status shouldBe RenewFileStatus.Status.RENEWED
			renewed.parts() shouldContainAll document.parts()
		}
	}

	test("a document with a hidden stream that says it holds millions of objects is refused as too large") {
		/** A signed document with a stream that says it holds [count] objects, and that no cross-reference lists. */
		suspend fun hiding(count: Int): ByteArray = plain.signedBy(first).let { signed ->
			val stream = "<</Type/ObjStm/N $count/First 6/Length 7>>stream\n990 0 5\nendstream"
			signed.updated(signed.start(), content = "<<>>\nendobj\n905 0 obj\n$stream")
		}

		val document = hiding(2_400_000)
		spendingNothing {
			sign(document, second).shouldBeLeft() shouldBe SigningError.unpacksTooLarge()
			extend(document, PADES_BASELINE_LTA).shouldBeLeft() shouldBe ArchivingError.unpacksTooLarge()
			val (outcome, left) = renewed(document)
			outcome.status shouldBe RenewFileStatus.Status.ERROR
			outcome.message shouldBe ArchivingError.unpacksTooLarge().message
			left shouldBe document
		}
		sign(hiding(1), second).shouldBeRight()
		renewed(hiding(1)).first.status shouldBe RenewFileStatus.Status.RENEWED
	}

	test("a renewal skips a document that only speaks of signatures") {
		val document = plain.updated(plain.start(), content = "(1 0 obj <</Type/Sig/ByteRange[0 1 2 3]>>)")

		val (outcome, left) = renewed(document)

		outcome.status shouldBe RenewFileStatus.Status.SKIPPED
		left shouldBe document
	}
})
