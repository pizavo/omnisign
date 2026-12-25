package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that [RepairedDocumentParser] tells the damaged documents that lose something to an incremental update,
 * because it hides what PDFBox shows of them or because PDFBox does not show all there is, from those that PDFBox
 * repairs again once they are updated.
 */
class RepairedDocumentParserTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	/** This document with [change] made to its text, each byte of which is one character. */
	fun ByteArray.changed(change: (String) -> String): ByteArray =
		change(toString(Charsets.ISO_8859_1)).toByteArray(Charsets.ISO_8859_1)

	/** This document without its end, which says where the cross-reference is. */
	fun ByteArray.cutShort(): ByteArray = changed { it.substringBeforeLast("startxref") }

	/** This document with so much after its end that the end is not found. */
	fun ByteArray.withLongTail(): ByteArray = this + ByteArray(3_000) { 'x'.code.toByte() }

	/** How many pages this document has, without the empty ones that PDFBox puts in the place of those it misses. */
	fun ByteArray.pages(): Int =
		Loader.loadPDF(this).use { it.pages.count { page -> page.cosObject.containsKey(COSName.MEDIA_BOX) } }

	/** How many [pages] this document has once an update has changed its catalog, or `null` if it won't open then. */
	fun ByteArray.pagesOnceUpdated(): Int? = runCatching {
		val updated = ByteArrayOutputStream()
		Loader.loadPDF(this).use { document ->
			document.documentCatalog.cosObject.isNeedToBeUpdated = true
			document.saveIncremental(updated)
		}
		updated.toByteArray().pages()
	}.getOrNull()

	/** The outline of [bytes], for which their objects have been counted as an operation counts them. */
	fun outlineOf(bytes: ByteArray): DocumentOutline =
		RepairedDocumentParser(bytes, CountingParser(bytes, ObjectMeter(Long.MAX_VALUE)).count()).outline()

	val plain = HandwrittenPdf().plain()
	val packed = HandwrittenPdf().packed()

	/** A document without any cross-reference, only the page of which is packed. */
	val packedPage = "3 0 <</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]>>".let { held ->
		"%PDF-1.7\n1 0 obj\n<</Type/Catalog/Pages 2 0 R>>\nendobj\n" +
			"2 0 obj\n<</Type/Pages/Kids[3 0 R]/Count 1>>\nendobj\n" +
			"4 0 obj\n<</Type/ObjStm/N 1/First 4/Length ${held.length}>>stream\n$held\nendstream\nendobj\n"
	}.encodeToByteArray()

	mapOf(
		"packed objects and no end" to (packed.cutShort() to null),
		"packed objects and an end far from that of the file" to (packed.withLongTail() to null),
		"a packed page and no cross-reference" to (packedPage to 0),
	).forEach { (name, document) ->
		test("a document with $name loses objects to an update") {
			val (bytes, pages) = document
			bytes.pages() shouldBe 1
			bytes.pagesOnceUpdated() shouldBe pages

			outlineOf(bytes).losesObjectsInUpdate shouldBe true
		}
	}

	mapOf("plain" to plain, "packed" to packed).forEach { (kind, sound) ->
		mapOf(
			"nothing wrong" to sound,
			"no end-of-file marker" to sound.changed { it.substringBeforeLast("%%EOF") },
			"a wrong place for its cross-reference" to
				sound.changed { it.replace(Regex("startxref\n\\d+"), "startxref\n17") },
			"a few bytes after its end" to sound + ByteArray(300) { 'x'.code.toByte() },
			"wrong places for its objects" to sound.changed { it.replaceFirst("\n", "\n%a comment\n") },
			"a cross-reference that cannot be read" to
				sound.changed { it.replace("/W[3 3 3]", "/W[3 3  ]").replace("trailer", "nothing") },
		).forEach { (name, bytes) ->
			test("a document with $kind objects and $name loses nothing to an update") {
				bytes.pagesOnceUpdated() shouldBe 1

				outlineOf(bytes).losesObjectsInUpdate shouldBe false
			}
		}
	}

	mapOf("no end" to plain.cutShort(), "an end far from that of the file" to plain.withLongTail())
		.forEach { (name, bytes) ->
			test("a document with plain objects and $name loses nothing to an update") {
				bytes.pagesOnceUpdated() shouldBe 1

				outlineOf(bytes).losesObjectsInUpdate shouldBe false
			}
		}

	/** This document with [place] as the one where it says that its cross-reference is. */
	fun ByteArray.startingAt(place: Int): ByteArray =
		changed { it.substringBeforeLast("startxref") + "startxref\n$place\n%%EOF\n" }

	/** Where this document says that its cross-reference is. */
	fun ByteArray.start(): Int = decodeToString().substringAfterLast("startxref\n").substringBefore('\n').toInt()

	/** This document with [text] at its end. */
	fun ByteArray.then(text: String): ByteArray = this + text.encodeToByteArray()

	val anotherPage = "3 0 obj\n<</Type/Page/Parent 2 0 R/MediaBox[0 0 300 300]>>\nendobj\n"

	mapOf(
		"a later state, but names the place of an earlier one" to
			HandwrittenPdf.rewritten(plain.then(anotherPage), emptySet()).startingAt(plain.start()),
		"a later table, but names the place of an earlier one" to
			HandwrittenPdf.rewritten(plain, emptySet()).startingAt(plain.start()),
		"a later object that is in no table" to plain.then(anotherPage),
	).forEach { (what, document) ->
		test("a document that has $what would lose it to an update") {
			outlineOf(document).losesObjectsInUpdate shouldBe true
		}
	}

	test("a document with a table before its last objects loses nothing to an update, whatever leads to them") {
		val end = "\nstartxref\n%d\n%%%%EOF\n"
		val stream = "7 0 obj\n<</Type/XRef/Size 8/Root 1 0 R/W[1 1 1]/Index[0 0]/Length 0>>" +
			"stream\n\nendstream\nendobj\n"
		val table = plain.start()
		val beforeEnd = plain.decodeToString().substringBeforeLast("\nstartxref")
		val trailer = "/Root 1 0 R/XRefStm %010d>>\n"
		val place = beforeEnd.replace("/Root 1 0 R>>", trailer.format(0)).length
		val hybrid = beforeEnd.replace("/Root 1 0 R>>", trailer.format(place)) + stream + end.format(table)
		val head = "%PDF-1.7\n"
		val pageAt = "xref\n3 1\n%010d 00000 n \ntrailer\n<</Size 4/Root 1 0 R/Prev %010d>>" + end.format(0) + "\n"
		val shift = pageAt.format(0, 0).length
		val moved = Regex("""(\d{10}) 00000 n""")
			.replace(plain.decodeToString()) { "%010d 00000 n".format(it.groupValues[1].toInt() + shift) }
		val page = moved.indexOf("3 0 obj") + shift
		val inFront = head + pageAt.format(page, table + shift) + moved.removePrefix(head)

		listOf(hybrid, inFront).map { it.encodeToByteArray() }.forEach { document ->
			document.pagesOnceUpdated() shouldBe 1
			outlineOf(if (document.decodeToString() == inFront) document.startingAt(head.length) else document)
				.losesObjectsInUpdate shouldBe false
		}
	}

	test("a document with an object after its only table loses nothing, even if its place is the blank before it") {
		val body = "%PDF-1.7\n1 0 obj\n<</Type/Catalog/Pages 2 0 R>>\nendobj\n"
		val pages = "2 0 obj\n<</Type/Pages/Kids[3 0 R]/Count 1>>\nendobj\n"
		val table = body.length + pages.length
		val listed = "xref\n1 3\n0000000009 00000 n \n%010d 00000 n \n%010d 00000 n \n" +
			"trailer\n<</Size 4/Root 1 0 R>>\n"
		val page = table + listed.format(0, 0).length

		listOf(page, page - 1).forEach { place ->
			val document = (body + pages + listed.format(body.length, place) + anotherPage).encodeToByteArray()
				.then("startxref\n$table\n%%EOF\n")

			document.pagesOnceUpdated() shouldBe 1
			outlineOf(document).losesObjectsInUpdate shouldBe false
		}
	}

	mapOf(6 to true, 1 to false).forEach { (last, isLost) ->
		val what = if (isLost) "its last" else "no"
		test("a document without an end loses $what catalog when the last trailer names object $last") {
			val document = HandwrittenPdf(4 to "<</Title(A)>>", 6 to "<</Type/Catalog/Pages 2 0 R>>").plain()
				.changed { it.replace("/Root 1 0 R", "/Root 1 0 R/Info 4 0 R") }
				.then("trailer\n<</Size 7/Root $last 0 R/Info 4 0 R>>\n")
				.withLongTail()

			Loader.loadPDF(document).use { it.document.trailer.getCOSObject(COSName.ROOT).objectNumber } shouldBe 1
			outlineOf(document).losesObjectsInUpdate shouldBe isLost
		}
	}

	test("an encrypted document that PDFBox takes for an open one, as it finds no trailer, would lose its encryption") {
		val encrypted = Loader.loadPDF(plain).use { document ->
			document.protect(
				StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 },
			)
			ByteArrayOutputStream().also { document.save(it, CompressParameters.NO_COMPRESSION) }.toByteArray()
		}

		outlineOf(encrypted).losesObjectsInUpdate shouldBe false
		Loader.loadPDF(encrypted.withLongTail()).use { it.isEncrypted } shouldBe false
		outlineOf(encrypted.withLongTail()).losesObjectsInUpdate shouldBe true
	}

	test("an object that no table lists is lost when an update would give its number to another") {
		val page = 3 to "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]/X 5 0 R/Y 20 0 R>>"
		val document = HandwrittenPdf(page, 4 to "<<>>", 5 to "<</T(a)>>", 6 to "<<>>")

		outlineOf(document.plain(unlisted = setOf(5, 6))).losesObjectsInUpdate shouldBe true
		outlineOf(document.packed(apart = setOf(5, 6), renamed = 6 to 20)).losesObjectsInUpdate shouldBe true
		outlineOf(document.plain(unlisted = setOf(5))).losesObjectsInUpdate shouldBe false
		outlineOf(document.plain()).losesObjectsInUpdate shouldBe false
	}

	mapOf(
		"no form" to (null to false),
		"an empty signature field" to ("<</FT/Sig/T(Signature1)>>" to false),
		"a text field that holds something" to ("<</FT/Tx/T(Name)/V(Jane)>>" to false),
		"a signature field that holds a signature" to ("<</FT/Sig/T(Signature1)/V 6 0 R>>" to true),
	).forEach { (name, form) ->
		test("a document with $name is ${if (form.second) "signed" else "not signed"}") {
			val (field, isSigned) = form
			val document = if (field == null) HandwrittenPdf() else HandwrittenPdf(
				1 to "<</Type/Catalog/Pages 2 0 R/AcroForm 4 0 R>>",
				4 to "<</Fields[7 0 R 5 0 R]>>",
				5 to field,
				6 to "<</Type/Sig>>",
				7 to "<</FT/Sig/T(Signature2)>>",
			)

			listOf(document.plain(), document.packed(), document.plain().cutShort()).forEach { bytes ->
				outlineOf(bytes).isSigned shouldBe isSigned
				outlineOf(bytes).mayForbidSignature shouldBe isSigned
			}
		}
	}

	test("a document with permissions, in its catalog or of its encryption, may forbid a signature without one") {
		val certified = HandwrittenPdf(1 to "<</Type/Catalog/Pages 2 0 R/Perms<<>>>>").plain()
		val encrypted = ByteArrayOutputStream().also { out ->
			Loader.loadPDF(plain).use { document ->
				document.protect(
					StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 },
				)
				document.save(out)
			}
		}.toByteArray()

		listOf(certified, encrypted).forEach { bytes ->
			outlineOf(bytes).isSigned shouldBe false
			outlineOf(bytes).mayForbidSignature shouldBe true
		}
	}

	test("a document PDFBox cannot open ends with what PDFBox throws for it") {
		val locked = ByteArrayOutputStream().also { out ->
			Loader.loadPDF(plain).use { document ->
				document.protect(
					StandardProtectionPolicy("owner", "user", AccessPermission()).apply { encryptionKeyLength = 128 },
				)
				document.save(out)
			}
		}.toByteArray()

		shouldThrow<InvalidPasswordException> { outlineOf(locked) }
		shouldThrow<IOException> { outlineOf("%PDF-1.7".encodeToByteArray()) }
	}
})
