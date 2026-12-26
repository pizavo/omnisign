package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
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

	/** What stands in an update that gives up object 5. */
	val gone = "5 1\n0000000000 00001 f \n"

	/**
	 * This document once another program has added [objects] to it, with a cross-reference that names [previous] as the
	 * place of the one before it, if any. That is a table, which has [entries] besides, or an [asStream]. Then its
	 * objects can be [packed] into another stream, the object 40.
	 */
	fun ByteArray.updated(
		vararg objects: Pair<Int, String>,
		previous: Int? = start(),
		entries: String = "",
		size: Int = 60,
		asStream: Boolean = false,
		packed: Boolean = false,
	): ByteArray {
		val texts = if (!packed) objects.toList() else {
			val places = objects.runningFold(0) { place, (_, text) -> place + text.length + 1 }
			val head = objects.withIndex().joinToString("") { (index, each) -> "${each.first} ${places[index]} " }
			val held = head + objects.joinToString("") { it.second + "\n" }
			listOf(
				40 to "<</Type/ObjStm/N ${objects.size}/First ${head.length}/Length ${held.length}>>" +
					"stream\n$held\nendstream",
			)
		}
		val body = StringBuilder(toString(Charsets.ISO_8859_1))
		val places = texts.map { (number, text) ->
			(number to body.length).also { body.append("$number 0 obj\n$text\nendobj\n") }
		}
		val at = body.length
		val trailer = "/Size $size/Root 1 0 R" + previous?.let { "/Prev $it" }.orEmpty()
		if (asStream || packed) {
			val held = objects.withIndex().map { (index, each) -> Triple(each.first, 40, 2 to index) }.filter { packed }
			val rows = places.map { (number, place) -> Triple(number, place, 1 to 0) } + held + Triple(50, at, 1 to 0)
			val data = rows.joinToString("") { (_, from, kind) -> "%02x%06x%02x".format(kind.first, from, kind.second) }
			body.append(
				"50 0 obj\n<</Type/XRef$trailer/W[1 3 1]/Index[${rows.joinToString(" ") { "${it.first} 1" }}]" +
					"/Filter/ASCIIHexDecode/Length ${data.length + 1}>>stream\n$data>\nendstream\nendobj\n",
			)
		} else {
			val listed = places.joinToString("") { (number, place) -> "$number 1\n%010d 00000 n \n".format(place) }
			body.append("xref\n$listed${entries}trailer\n<<$trailer>>\n")
		}
		return body.append("startxref\n$at\n%%EOF\n").toString().toByteArray(Charsets.ISO_8859_1)
	}

	val withNote = 3 to "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]/Annots[5 0 R]>>"
	val note = 5 to "<</Type/Annot/Subtype/Text/Rect[0 0 9 9]>>"
	val small = 9 to "<</Title(A)>>"

	/** What makes up the document at first, for an update that has all of it anew. */
	val oldest = arrayOf(
		1 to "<</Type/Catalog/Pages 2 0 R>>",
		2 to "<</Type/Pages/Kids[3 0 R]/Count 1>>",
		3 to "<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]>>",
	)

	/** What a table begins with that tells of every number. */
	val none = "0 1\n0000000000 65535 f \n"

	/** The document once somebody has added a note to its page, in each way an update can be written. */
	val withNotes = mapOf(
		"a table" to plain.updated(withNote, note),
		"a stream" to plain.updated(withNote, note, asStream = true),
		"packed objects" to plain.updated(withNote, note, packed = true),
	)

	withNotes.forEach { (kind, noted) ->
		listOf(false, true).forEach { asStream ->
			val how = "$kind, and its last one with a ${if (asStream) "stream" else "table"},"

			mapOf(
				"the place of the state before the last" to plain.start(),
				"a place near that" to plain.start() + 3,
				"no place, and has the oldest pages itself" to null,
			).forEach { (what, previous) ->
				test("a document whose second state ends with $how would lose that state when this names $what") {
					val own = if (previous == null) oldest else emptyArray()
					val document = noted.updated(small, *own, previous = previous, asStream = asStream)

					document.pages() shouldBe 1
					outlineOf(document).losesObjectsInUpdate shouldBe true
				}
			}

			mapOf(
				"the right place" to noted.updated(small, asStream = asStream),
				"a place near the right one" to
					noted.updated(small, previous = noted.start() + 3, asStream = asStream),
				"a place behind the end of the file" to noted.updated(small, previous = 9_999_999, asStream = asStream),
				"its own place" to noted.updated(small, previous = noted.size + 40, asStream = asStream),
				"an older place, but changes all that the skipped state did" to
					noted.updated(withNote, note, previous = plain.start(), asStream = asStream),
			).forEach { (what, document) ->
				test("a document whose second state ends with $how loses nothing when this names $what") {
					document.pagesOnceUpdated() shouldBe 1
					outlineOf(document).losesObjectsInUpdate shouldBe false
				}
			}
		}
	}

	test("a signature is lost with its state even if a state made from an older one has given its number away") {
		val value = "<</Type/Sig/ByteRange[0 10 20 30]/Contents<00>>>"
		val signed = plain.updated(withNote, 5 to value)
		val signedFirst = plain.updated(5 to value, withNote)
		val taken = signed.updated(withNote, note, previous = plain.start())

		outlineOf(signed.updated(withNote, note)).losesObjectsInUpdate shouldBe false
		outlineOf(taken).losesObjectsInUpdate shouldBe true
		outlineOf(signedFirst.updated(withNote, note, previous = plain.start())).losesObjectsInUpdate shouldBe true
		outlineOf(taken.updated(*oldest, previous = null, entries = none, size = 4)).losesObjectsInUpdate shouldBe
			false
	}

	test("a state without a place for the one before it drops that one only when it tells of every number") {
		val document = plain.updated(withNote, note)

		mapOf((none to 4) to false, (none to 6) to true, ("" to 4) to true).forEach { (how, isLost) ->
			val (entries, size) = how
			outlineOf(document.updated(*oldest, previous = null, entries = entries, size = size))
				.losesObjectsInUpdate shouldBe isLost
		}
	}

	mapOf(
		"a stream" to ("" to "abc"),
		"a stream of objects" to ("/Type/ObjStm/N 1/First 4" to "9 0 <<>>"),
	).forEach { (what, stream) ->
		test("a skipped state is lost with $what in it, the length of which is an object of that state too") {
			val (entries, data) = stream
			val holder = 8 to "<<$entries/Length 7 0 R>>stream\n$data\nendstream"
			val skipped = plain.updated(oldest[2], holder, 7 to "${data.length}")

			outlineOf(skipped.updated(oldest[2], previous = plain.start())).losesObjectsInUpdate shouldBe true
			outlineOf(skipped.updated(oldest[2])).losesObjectsInUpdate shouldBe false
		}
	}

	/** A budget of a million bytes for each thing it limits. */
	fun budget() = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 1_000_000))

	/** A document with [objects] that no cross-reference lists and nothing refers to but they themselves. */
	fun hiding(vararg objects: Pair<Int, String>): ByteArray =
		HandwrittenPdf(*objects).plain(unlisted = objects.map { it.first }.toSet())

	/** The document as anybody can open it, but only its owner may change it. */
	val encrypted = Loader.loadPDF(plain).use { document ->
		document.protect(
			StandardProtectionPolicy("owner", "", AccessPermission()).apply { encryptionKeyLength = 128 },
		)
		ByteArrayOutputStream().also { document.save(it, CompressParameters.NO_COMPRESSION) }.toByteArray()
	}

	/** [encrypted] with [objects] that no cross-reference lists and nothing refers to but they themselves. */
	fun encryptedHiding(vararg objects: Pair<Int, String>): ByteArray {
		val end = encrypted.start()
		val hidden = objects.joinToString("") { (number, text) -> "$number 0 obj\n$text\nendobj\n" }
		return encrypted.changed { it.take(end) + hidden + it.drop(end) }.startingAt(end + hidden.length)
	}

	/** A stream of one object, whatever [entries] say of it, which is no number that a document of one page has. */
	fun packing(entries: String): Pair<Int, String> =
		40 to "<</Type/ObjStm$entries/First 5/Length 6>>stream\n60 0 5\nendstream"

	mapOf<String, (Int) -> ByteArray>(
		"the objects that a hidden stream says it has" to { hiding(packing("/N $it")) },
		"a list in the dictionary of a hidden stream of objects" to
			{ hiding(packing("/N 1/X[${"[]".repeat(it)}]")) },
		"the names in the dictionary of a hidden stream of objects" to
			{ count -> hiding(packing("/N 1/X[${List(count) { "/Name$it" }.joinToString("")}]")) },
		"a hidden object that a hidden stream has for its length" to {
			hiding(40 to "<</ByteRange[]/Length 41 0 R>>stream\n\nendstream", 41 to "[${"[]".repeat(it)}]")
		},
		"the data of a stream that a hidden one has for its length in an encrypted document" to { count ->
			encryptedHiding(
				40 to "<</ByteRange[]/Length 41 0 R>>stream\n\nendstream",
				41 to "<<>>stream\n${"x".repeat(100 * count)}\nendstream",
			)
		},
		"the hidden numbers, one of which may be the length of a hidden stream" to { count ->
			hiding(40 to "<</ByteRange[]/Length 41 0 R>>stream\n\nendstream", *Array(count) { 100 + it to "5" })
		},
		"the empty parts of a table" to { count ->
			plain.changed { it.replace("xref\n0 1\n", "xref\n${"0 0\n".repeat(count)}0 1\n") }
		},
	).forEach { (what, documentWith) ->
		test("a document is refused when $what would take too much memory") {
			mapOf(100 to false, 20_000 to true).forEach { (count, isTooMuch) ->
				val document = documentWith(count)
				val budget = budget()
				val outcome = budget.during { runCatching { outlineOf(document) } }

				withClue("$count: $outcome") {
					budget.exceeded shouldBe isTooMuch
					(outcome.exceptionOrNull() is ObjectsTooLargeException) shouldBe isTooMuch
					outcome.getOrNull()?.losesObjectsInUpdate shouldBe if (isTooMuch) null else false
					outlineOf(document).losesObjectsInUpdate shouldBe false
				}
			}
		}
	}

	test("each hidden stream of objects may take as much as all objects, as it is dropped before the next one") {
		mapOf(listOf(600_000, 600_000) to false, listOf(1_200_000) to true).forEach { (sizes, isTooMuch) ->
			val streams = sizes.withIndex().map { (index, size) ->
				40 + index to "<</Type/ObjStm/N 1/First 5>>stream\n${"x".repeat(size)}\nendstream"
			}
			val document = encryptedHiding(*streams.toTypedArray())
			val budget = budget()
			val outcome = budget.during { runCatching { outlineOf(document) } }

			withClue("$sizes: $outcome") { budget.exceeded to outcome.isFailure shouldBe (isTooMuch to isTooMuch) }
		}
	}

	test("a hidden stream of objects that takes little still tells what is lost where memory is limited") {
		val document = withNotes.getValue("packed objects").updated(small, previous = plain.start())
		val budget = budget()

		budget.during { outlineOf(document) }.losesObjectsInUpdate shouldBe true
		budget.exceeded shouldBe false
	}

	/** A PDF as it stands in the file when it is attached without being packed, which has objects of its own. */
	val attached = HandwrittenPdf(*(4..30).map { it to "<</Length 9/T(x)/ByteRange[0 1 2 3]>>" }.toTypedArray()).plain()
		.decodeToString()
	val attachment = 8 to "<</Type/EmbeddedFile/Length ${attached.length}>>stream\n$attached\nendstream"
	val byReference = 8 to "<</Type/EmbeddedFile/Length 7 0 R>>stream\n$attached\nendstream"
	val length = 7 to "${attached.length}"

	mapOf(
		"an object that is replaced" to plain.updated(withNote, note).updated(note).updated(note, asStream = true),
		"an object that is given up" to
			plain.updated(withNote, note).updated(oldest[2], entries = gone),
		"an attached PDF" to plain.updated(attachment),
		"an attached PDF whose length is an object of its own" to plain.updated(byReference, length),
		"an attached PDF whose length has changed" to
			plain.updated(byReference, length).updated(8 to "<</Length 7 0 R>>stream\nabcd\nendstream", 7 to "4"),
		"an attached PDF whose length is packed" to
			plain.updated(length, packed = true).updated(byReference),
		"a text that reads like an object and a table" to
			plain.updated(4 to "<</T(\nxref\n0 1\n20 0 obj \\) ( ) <</ByteRange \n21 0 obj)>>"),
		"a comment that reads like an object" to plain.updated(4 to "<<>> % a comment, 20 0 obj <</ByteRange[0 1]>>"),
		"an object that nothing lists or names" to
			(HandwrittenPdf(20 to "<<>>").plain(unlisted = setOf(20))).updated(small),
		"an object that nothing names in a state without an end that another one uses" to
			HandwrittenPdf(5 to "<<>>").plain().cutShort().updated(small, oldest[0], previous = null),
		"objects of older states that another program lists anew" to
			HandwrittenPdf.rewritten(plain.updated(withNote, note, 30 to "<<>>"), forgotten = emptySet()),
	).forEach { (what, document) ->
		test("a document with $what loses nothing to an update") {
			document.pagesOnceUpdated() shouldBe 1
			outlineOf(document).losesObjectsInUpdate shouldBe false
		}
	}

	test("a document that ends within its newest catalog or page loses it to an update") {
		val sound = plain.updated(5 to "<</Type/Annot/Subtype/Text/Contents(${"x".repeat(3_000)})>>", withNote)
		val place = sound.decodeToString().lastIndexOf("3 0 obj")

		outlineOf(sound.copyOf(sound.decodeToString().lastIndexOf("xref\n5"))).losesObjectsInUpdate shouldBe false
		outlineOf(sound.copyOf(place + 30)).losesObjectsInUpdate shouldBe true
		outlineOf(sound.copyOf(place)).losesObjectsInUpdate shouldBe false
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

	test("what a hidden stream of objects holds is told in an encrypted document too") {
		val (catalog, pages, page) = listOf("/Root ", "/Pages ", "/Kids [")
			.map { encrypted.toString(Charsets.ISO_8859_1).substringAfter(it).substringBefore(' ').toInt() }
		val anew = page to "<</Type/Page/Parent $pages 0 R/MediaBox[0 0 200 200]>>"
		val held = "$page 0 ${anew.second}"
		val data = Loader.loadPDF(encrypted).use { document ->
			val stream = document.document.createCOSStream()
			stream.createOutputStream().use { it.write(held.encodeToByteArray()) }
			document.encryption.securityHandler.encryptStream(stream, 40, 0)
			stream.createRawInputStream().use { it.readAllBytes() }.toString(Charsets.ISO_8859_1)
		}
		val holder = 40 to "<</Type/ObjStm/N 1/First 4/Length ${data.length}>>stream\n$data\nendstream"

		mapOf(anew to false, small to true).forEach { (last, isLost) ->
			val document = encrypted.updated(holder, asStream = true).updated(last, previous = encrypted.start())
				.changed { it.replace("/Root 1 0 R", "/Root $catalog 0 R") }

			outlineOf(document).losesObjectsInUpdate shouldBe isLost
		}
	}

	test("an encrypted document that PDFBox takes for an open one, as it finds no trailer, would lose its encryption") {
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
