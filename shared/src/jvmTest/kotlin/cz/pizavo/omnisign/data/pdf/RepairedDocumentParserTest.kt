package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that [RepairedDocumentParser] tells the damaged documents that lose objects to an incremental update from
 * those that PDFBox repairs again once they are updated, each time against what an update really does to the document.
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

			RepairedDocumentParser(bytes).outline().losesObjectsInUpdate shouldBe true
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

				RepairedDocumentParser(bytes).outline().losesObjectsInUpdate shouldBe false
			}
		}
	}

	mapOf("no end" to plain.cutShort(), "an end far from that of the file" to plain.withLongTail())
		.forEach { (name, bytes) ->
			test("a document with plain objects and $name loses nothing to an update") {
				bytes.pagesOnceUpdated() shouldBe 1

				RepairedDocumentParser(bytes).outline().losesObjectsInUpdate shouldBe false
			}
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
				RepairedDocumentParser(bytes).outline().isSigned shouldBe isSigned
			}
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

		shouldThrow<InvalidPasswordException> { RepairedDocumentParser(locked).outline() }
		shouldThrow<IOException> { RepairedDocumentParser("%PDF-1.7".encodeToByteArray()).outline() }
	}
})
