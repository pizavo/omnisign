package cz.pizavo.omnisign.data.pdf

import io.kotest.core.spec.style.FunSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.pdfwriter.compress.CompressParameters
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that an [UpdateComparison] tells an update that adds to the objects of a document from one that takes
 * something away, whatever kind of object it is, and that it goes by what is reached and not by how it is written.
 */
class UpdateComparisonTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	/** A document whose catalog leads to an object of each kind, the object 5. */
	val document = HandwrittenPdf(
		1 to "<</Type/Catalog/Pages 2 0 R/AcroForm 4 0 R/X 5 0 R/DSS 6 0 R/Extensions<</ADBE 6 0 R>>>>",
		4 to "<</Fields[6 0 R 7 0 R]/SigFlags 1/DR<</Font 8 0 R>>>>",
		5 to "<</Name/One/Number 1.50/Flag true/Text(old)/List[1 2]/Empty null/Stream 9 0 R/Self 5 0 R>>",
		6 to "<</T(a)>>",
		7 to "<</T(b)>>",
		8 to "<</T(font)>>",
		9 to "<</Length 4/Kind/Data>>stream\ndata\nendstream",
		10 to "<</Name/One/Number 1.50/Flag true/Text(old)/List[1 2]/Stream 9 0 R/Self 10 0 R>>",
	).plain()

	/** [document] with an update that writes [objects] and lists every object there is but the [forgotten] ones. */
	fun updated(vararg objects: Pair<Int, String>, forgotten: Set<Int> = emptySet()): ByteArray =
		HandwrittenPdf.rewritten(
			document + objects.joinToString("") { (number, text) -> "$number 0 obj\n$text\nendobj\n" }
				.encodeToByteArray(),
			forgotten,
		)

	/** This document with [entries] in its last trailer instead of the usual ones. */
	fun ByteArray.withTrailer(entries: String): ByteArray = decodeToString().let {
		it.substringBeforeLast("/Root 1 0 R") + entries + it.substringAfterLast("/Root 1 0 R")
	}.encodeToByteArray()

	/** Whether [after] has all of [before], of whose objects the [unlisted] ones are in no cross-reference. */
	fun keepsAll(after: ByteArray, before: ByteArray = document, unlisted: Set<Int> = emptySet()): Boolean =
		Loader.loadPDF(before).use { old ->
			Loader.loadPDF(after).use { new ->
				UpdateComparison(
					old.document, new.document, unlisted.mapTo(mutableSetOf()) { COSObjectKey(it.toLong(), 0) },
				).keepsAll()
			}
		}

	val five = "<</Name/One/Number 1.50/Flag true/Text(old)/List[1 2]/Empty null/Stream 9 0 R/Self 5 0 R>>"

	mapOf(
		"nothing" to updated(),
		"new objects" to updated(11 to "<</T(c)>>", 12 to "[1 2 3]"),
		"new entries in the catalog, the form and its fields" to updated(
			1 to "<</Type/Catalog/Pages 2 0 R/AcroForm 4 0 R/X 5 0 R/DSS 11 0 R/Extensions<</ESIC 11 0 R>>/Perms<<>>>>",
			4 to "<</Fields[6 0 R 7 0 R 12 0 R]/SigFlags 3/DR<</Font 12 0 R>>/DA()>>",
			11 to "<<>>",
			12 to "<</T(c)>>",
		),
		"the same object written in another way" to updated(
			5 to "<</Self 5 0 R/Stream 9 0 R/Empty 1/List [ 1 2.0 3 ]/Text<6f6c64>/Flag true/Number 1.5/Name /One>>",
		),
		"an array on its own instead of one in its object" to
			updated(5 to five.replace("[1 2]", " 11 0 R"), 11 to "[1 2]"),
		"a copy of an object that leads back to itself" to updated(
			1 to "<</Type/Catalog/Pages 2 0 R/AcroForm 4 0 R/X 10 0 R>>",
		),
		"the same stream again" to updated(9 to "<</Kind/Data/Length 4>>stream\ndata\nendstream"),
		"a table that forgets an object nobody else has the number of" to updated(forgotten = setOf(7)),
	).forEach { (what, after) ->
		test("an update with $what keeps all of a document") {
			keepsAll(after) shouldBe true
		}
	}

	mapOf(
		"another object of its kind under the number of an object" to updated(7 to "<</T(c)>>"),
		"an object of another kind under the number of an object" to updated(7 to "[1 2]"),
		"an object without a value under the number of an object" to updated(7 to "null"),
		"a dictionary that lacks an entry" to updated(5 to five.replace("/Name/One", "")),
		"another name" to updated(5 to five.replace("/One", "/Two")),
		"another number" to updated(5 to five.replace("1.50", "1.51")),
		"a name instead of a number" to updated(5 to five.replace("1.50", "/One")),
		"another truth value" to updated(5 to five.replace("true", "false")),
		"another text" to updated(5 to five.replace("old", "new")),
		"a number instead of a text" to updated(5 to five.replace("(old)", "1")),
		"a shorter array" to updated(5 to five.replace("[1 2]", "[1]")),
		"an array in another order" to updated(5 to five.replace("[1 2]", "[2 1]")),
		"a dictionary instead of an array" to updated(5 to five.replace("[1 2]", "<<>>")),
		"a stream that holds something else" to updated(9 to "<</Length 4/Kind/Data>>stream\nelse\nendstream"),
		"a stream that lacks an entry" to updated(9 to "<</Length 4>>stream\ndata\nendstream"),
		"a dictionary instead of a stream" to updated(9 to "<</Length 4/Kind/Data>>"),
		"a stream instead of a dictionary" to updated(7 to "<</T(b)/Length 4>>stream\ndata\nendstream"),
		"a reference to another object" to updated(5 to five.replace("9 0 R", "7 0 R")),
		"another catalog" to updated(11 to "<</Type/Catalog/Pages 2 0 R>>").withTrailer("/Root 11 0 R"),
	).forEach { (what, after) ->
		test("an update with $what loses a part of a document") {
			keepsAll(after) shouldBe false
		}
	}

	/** Whether an update that makes [new] of the object 5 keeps all of a document in which it is [old]. */
	fun keepsAll(old: String, new: String): Boolean {
		val before = HandwrittenPdf(
			1 to "<</Type/Catalog/Pages 2 0 R/Extensions 8 0 R>>", 5 to old, 6 to "<</T(a)>>", 7 to "<</T(b)>>",
			8 to "<</ADBE<</ExtensionLevel 3>>>>",
		).plain()
		val update = "5 0 obj\n$new\nendobj\n8 0 obj\n<</ADBE[<</ExtensionLevel 3>><</ExtensionLevel 8>>]>>\nendobj\n"
		return keepsAll(HandwrittenPdf.rewritten(before + update.encodeToByteArray(), emptySet()), before)
	}

	mapOf(
		"[null 1 99 0 R 2 null]" to (
			listOf("[1 2]", "[1 null 2]", "[null 1 99 0 R 2 null]", "[98 0 R 1 2 3]", "[null null 1 2]") to
				listOf("[2 1]", "[1]", "[1 3 2]", "[3 1 2]", "[]", "null", "[99 0 R null]", "<<>>")
		),
		"[6 0 R 99 0 R 7 0 R]" to (
			listOf("[6 0 R 7 0 R]", "[6 0 R 99 0 R 7 0 R]", "[<</T(a)>> 7 0 R 6 0 R]") to
				listOf("[7 0 R 6 0 R]", "[7 0 R]", "[6 0 R 99 0 R]")
		),
		"[null 99 0 R]" to (listOf("[]", "[null]", "[1]") to listOf("null", "<<>>")),
		"<</Annots[1 6 0 R[7 0 R]null 7 0 R]>>" to (
			listOf("<</Annots[6 0 R 7 0 R]>>", "<</Annots[(a)6 0 R 7 0 R <<>>]>>") to
				listOf("<</Annots[1 6 0 R]>>", "<</Annots[7 0 R 6 0 R]>>", "<</Annots 6 0 R>>", "<<>>")
		),
		"<</Annots<</T(a)>>/Fields(a)>>" to (listOf("<</Annots[6 0 R]/Fields[]>>", "<<>>") to emptyList()),
		"<</Fields[1 6 0 R null(a)]>>" to (
			listOf("<</Fields[1 6 0 R(a)7 0 R]>>") to
				listOf("<</Fields[6 0 R(a)]>>", "<</Fields[1 6 0 R]>>", "<</Fields 6 0 R>>")
		),
	).forEach { (old, updates) ->
		val (kept, lost) = updates

		test("what counts of $old is there or not, whatever PDFBox drops of it that counts for nothing") {
			kept.forAll { keepsAll(old, it) shouldBe true }
			lost.forAll { keepsAll(old, it) shouldBe false }
		}
	}

	test("the information about a document counts, which only the trailer names") {
		val before = document.withTrailer("/Root 1 0 R/Info 6 0 R")

		keepsAll(updated().withTrailer("/Root 1 0 R/Info 6 0 R"), before) shouldBe true
		keepsAll(updated(), before) shouldBe false
		keepsAll(updated().withTrailer("/Root 1 0 R/Info 7 0 R"), before) shouldBe false
	}

	test("an object that no cross-reference lists counts, whether or not PDFBox finds it") {
		val before = HandwrittenPdf(3 to "<</Type/Page/MediaBox[0 0 200 200]/X 5 0 R>>", 5 to "<</T(a)>>")
			.plain(unlisted = setOf(5))
		val other = before + "5 0 obj\n<</T(b)>>\nendobj\n".encodeToByteArray()
		val same = before + "5 0 obj\n<</T(a)>>\nendobj\n".encodeToByteArray()
		val absent = HandwrittenPdf().plain()

		keepsAll(HandwrittenPdf.rewritten(before, setOf(5)), before, unlisted = setOf(5)) shouldBe true
		keepsAll(HandwrittenPdf.rewritten(same, emptySet()), before, unlisted = setOf(5)) shouldBe true
		keepsAll(HandwrittenPdf.rewritten(other, emptySet()), before, unlisted = setOf(5)) shouldBe false
		keepsAll(
			HandwrittenPdf.rewritten(absent + "5 0 obj\n<<>>\nendobj\n".encodeToByteArray(), emptySet()),
			absent,
			unlisted = setOf(5),
		) shouldBe false
	}

	test("a document that is no longer encrypted has lost something, and so has one that suddenly is") {
		val open = Loader.loadPDF(document).use { pdf ->
			ByteArrayOutputStream().also { pdf.save(it, CompressParameters.NO_COMPRESSION) }.toByteArray()
		}
		val encrypted = Loader.loadPDF(open).use { pdf ->
			pdf.protect(StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 })
			ByteArrayOutputStream().also { pdf.save(it, CompressParameters.NO_COMPRESSION) }.toByteArray()
		}

		keepsAll(open, before = open) shouldBe true
		keepsAll(encrypted, before = encrypted) shouldBe true
		keepsAll(open, before = encrypted) shouldBe false
		keepsAll(encrypted, before = open) shouldBe false
	}
})
