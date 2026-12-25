package cz.pizavo.omnisign.data.pdf

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.cos.COSString

/**
 * Verifies that [CarriedParts] tells two states of a document apart by its attachments and its scripts, however the
 * document writes them down.
 */
class CarriedPartsTest : FunSpec({

	/** A dictionary with [entries]. */
	fun dictionary(vararg entries: Pair<COSName, COSBase>) =
		COSDictionary().apply { entries.forEach { (key, value) -> setItem(key, value) } }

	/** A file called [name] with [content]. */
	fun file(content: String, name: String = "invoice.xml") = dictionary(
		COSName.TYPE to COSName.getPDFName("Filespec"), COSName.F to COSString(name),
		COSName.EF to dictionary(
			COSName.F to COSStream().apply { createOutputStream().use { it.write(content.encodeToByteArray()) } },
		),
	)

	/** A script with [code]. */
	fun script(code: String) =
		dictionary(COSName.S to COSName.JAVA_SCRIPT, COSName.getPDFName("JS") to COSString(code))

	/** A part of a tree of names with [names]. */
	fun part(vararg names: Pair<String, COSBase>) =
		dictionary(COSName.NAMES to COSArray(names.flatMap { listOf(COSString(it.first), it.second) }))

	/** A part of a tree of names with [kids]. */
	fun above(vararg kids: COSDictionary) = dictionary(COSName.KIDS to COSArray(kids.toList()))

	/** A document whose tree of names of this [kind] begins with [root]. */
	fun with(root: COSBase, kind: COSName = COSName.EMBEDDED_FILES) =
		dictionary(COSName.NAMES to dictionary(kind to root))

	/** A document to which [files] belong. */
	fun belonging(vararg files: COSBase) = dictionary(COSName.AF to COSArray(files.toList()))

	/** What of [before] is not the same [now]. */
	fun changed(before: COSDictionary, now: COSDictionary) = CarriedParts(before).changedIn(CarriedParts(now))

	test("an attachment that was added, exchanged, renamed or removed is a change") {
		val signed = with(part("a" to file("100"), "b" to file("text")))

		listOf(
			with(part("a" to file("900"), "b" to file("text"))), with(part("a" to file("100"))),
			with(part("a" to file("100"), "b" to file("text"), "c" to file("more"))),
			with(part("a" to file("text"), "b" to file("100"))), with(part("a" to file("100"), "c" to file("text"))),
			with(part("a" to file("100", name = "other.xml"), "b" to file("text"))), dictionary(),
		).forEach { now ->
			withClue(now) {
				changed(signed, now) shouldContainExactly setOf(CarriedPart.ATTACHMENTS)
				changed(now, signed) shouldContainExactly setOf(CarriedPart.ATTACHMENTS)
			}
		}
	}

	test("a file that belongs to the document counts like one that has a name, and apart from it") {
		val signed = belonging(file("100"), file("text"))

		listOf(belonging(file("100")), belonging(file("900"), file("text")), dictionary()).forEach { now ->
			withClue(now) { changed(signed, now) shouldContainExactly setOf(CarriedPart.ATTACHMENTS) }
		}
		changed(signed, belonging(file("text"), file("100"))).shouldBeEmpty()
		changed(
			belonging(file("100")).apply { addAll(with(part("a" to file("100")))) }, belonging(file("100")),
		) shouldContainExactly setOf(CarriedPart.ATTACHMENTS)
	}

	test("a script that was added or changed is a change of the scripts alone") {
		val signed = with(part("s" to script("a()")), COSName.JAVA_SCRIPT)

		listOf(with(part("s" to script("b()")), COSName.JAVA_SCRIPT), dictionary()).forEach { now ->
			withClue(now) { changed(signed, now) shouldContainExactly setOf(CarriedPart.SCRIPTS) }
		}
		changed(signed, with(part("s" to script("a()")))) shouldContainExactly CarriedPart.entries.toSet()
	}

	test("what has the same name is told apart by which one comes first, and by which one a program finds") {
		/** This part of a tree of names, which says that it has the names from [first] to [last]. */
		fun COSDictionary.from(first: String, last: String) =
			apply { setItem(COSName.LIMITS, COSArray(listOf(COSString(first), COSString(last)))) }

		/** A document with two files of the name "c", in parts of the tree with these [limits]. */
		fun twice(vararg limits: String) = with(
			above(*listOf("100", "900").zip(limits) { content, name -> part("c" to file(content)).from(name, name) }
				.toTypedArray()),
		)

		changed(twice("c", "d"), twice("c", "d")).shouldBeEmpty()
		changed(twice("c", "d"), twice("d", "c")) shouldContainExactly setOf(CarriedPart.ATTACHMENTS)
		changed(
			with(part("c" to file("100"), "c" to file("900"))), with(part("c" to file("900"), "c" to file("100"))),
		) shouldContainExactly setOf(CarriedPart.ATTACHMENTS)
	}

	test("the files and the actions of annotations and form fields count, wherever a program finds them") {
		val annotation = COSName.getPDFName("Subtype") to COSName.getPDFName("Text")

		/** An action of the kind [kind], with [entries]. */
		fun action(kind: String, vararg entries: Pair<COSName, COSBase>) =
			dictionary(COSName.S to COSName.getPDFName(kind), *entries)

		/** What changed when [added] came to a page, twice among its annotations and once among those above it. */
		fun changedBy(vararg added: Pair<COSName, COSBase>): Set<CarriedPart> {
			val annotations = listOf(dictionary(annotation, *added), dictionary(annotation))
			val page = dictionary(COSName.ANNOTS to COSArray(annotations))
			val before = CarriedParts(dictionary(), sequenceOf(dictionary(), dictionary(COSName.ANNOTS to COSArray())))

			before.changedIn(CarriedParts(dictionary(), sequenceOf(page, page))) shouldBe
				before.changedIn(CarriedParts(dictionary(), sequenceOf(dictionary(), page)))
			return before.changedIn(CarriedParts(dictionary(), sequenceOf(page)))
		}
		val events = COSName.AA to dictionary(COSName.getPDFName("PO") to action("Launch"))
		val link = action("GoTo", COSName.D to COSArray())

		listOf(COSName.FS to file("100"), COSName.AF to COSArray(listOf(file("100")))).forEach {
			withClue(it) { changedBy(it) shouldContainExactly setOf(CarriedPart.ATTACHMENTS) }
		}
		listOf(events, COSName.A to script("a()"), COSName.A to action("Launch"), COSName.A to dictionary()).forEach {
			withClue(it) { changedBy(it) shouldContainExactly setOf(CarriedPart.SCRIPTS) }
		}
		changedBy(COSName.A to action("GoTo", COSName.NEXT to script("a()"))) shouldContainExactly
			setOf(CarriedPart.SCRIPTS)
		listOf(COSName.A to link, COSName.A to action("URI"), COSName.CONTENTS to COSString("text")).forEach {
			withClue(it) { changedBy(it).shouldBeEmpty() }
		}

		/** A document with a form of one field that has another one with [entries] in it. */
		fun form(vararg entries: Pair<COSName, COSBase>) = dictionary(
			COSName.ACRO_FORM to dictionary(
				COSName.FIELDS to COSArray(listOf(dictionary(COSName.KIDS to COSArray(listOf(dictionary(*entries)))))),
			),
		)
		changed(form(), form(events)) shouldContainExactly setOf(CarriedPart.SCRIPTS)
		changed(form(events), form(events)).shouldBeEmpty()
		changed(form(), form(COSName.V to COSString("text"))).shouldBeEmpty()
	}

	test("what a program does when it opens, prints or closes the document counts too") {
		listOf(
			COSName.OPEN_ACTION to script("a()"), COSName.OPEN_ACTION to COSArray(listOf(COSString("place"))),
			COSName.AA to dictionary(COSName.getPDFName("WC") to script("a()")),
		).forEach { entry ->
			withClue(entry) {
				changed(dictionary(), dictionary(entry)) shouldContainExactly setOf(CarriedPart.SCRIPTS)
				changed(dictionary(entry), dictionary(entry)).shouldBeEmpty()
			}
		}
	}

	test("a tree of names that was built anew with the same names is none, and neither is another kind of names") {
		val signed = with(part("a" to file("100"), "b" to file("text")))

		changed(signed, with(above(part("a" to file("100")), part("b" to file("text"))))).shouldBeEmpty()
		changed(signed, with(above(part("b" to file("text")), above(part("a" to file("100")))))).shouldBeEmpty()
		changed(dictionary(), with(part())).shouldBeEmpty()
		changed(dictionary(), with(part("a" to file("100")), COSName.DESTS)).shouldBeEmpty()
	}

	test("many names of one attachment are refused before they fill the memory") {
		val file = file("100")
		val names = part(*Array(1_000) { "a" to file }).getCOSArray(COSName.NAMES)
		val parts = Array(1_000) { dictionary(COSName.NAMES to names) }

		/** Read [document] with a limit of 1 MB for what is kept of it, and return whether that was too little. */
		suspend fun isTooMuch(document: COSDictionary): Boolean {
			val budget = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 1_000_000))
			budget.during { runCatching { CarriedParts(document) } }
				.onFailure { it.shouldBeInstanceOf<ObjectsTooLargeException>() }
			return budget.exceeded
		}

		isTooMuch(with(above(*parts.copyOf(2).requireNoNulls()))) shouldBe false
		isTooMuch(with(above(*parts))) shouldBe true
		isTooMuch(belonging(*Array(3_000) { file })) shouldBe false
		isTooMuch(belonging(*Array(4_000) { file })) shouldBe true
	}

	test("many annotations are refused before they fill the memory, and a list that pages share counts once") {
		/** Whether 1 MB is too little for what is kept of [pages]. */
		suspend fun isTooMuch(pages: List<COSDictionary>): Boolean {
			val budget = UnpackingBudget(UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 1_000_000))
			budget.during { runCatching { CarriedParts(dictionary(), pages.asSequence()) } }
				.onFailure { it.shouldBeInstanceOf<ObjectsTooLargeException>() }
			return budget.exceeded
		}

		/** A list of [count] annotations. */
		fun annotations(count: Int) = COSArray(List(count) { dictionary() })
		val shared = annotations(10_000)

		isTooMuch(List(1_000) { dictionary(COSName.ANNOTS to shared) }) shouldBe false
		isTooMuch(List(2) { dictionary(COSName.ANNOTS to annotations(10_000)) }) shouldBe true
	}
})
