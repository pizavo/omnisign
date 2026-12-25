package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESUtils
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.cos.COSName

/**
 * Verifies that [PageListReader] finds the pages that are there, in their order, whatever the page tree says about
 * its size, and that a small tree cannot name so many pages that the list fills the memory.
 */
class PageListReaderTest : FunSpec({

	/** A page that [width] tells from the others. */
	fun page(width: Int) = "<</Type/Page/Parent 2 0 R/MediaBox[0 0 $width 100]>>"

	/** A part of the page tree that names [kids] and says it has [count] pages. */
	fun part(kids: String, count: Any = 1) = "<</Type/Pages/Kids[$kids]/Count $count>>"

	/** What [read] returns for the document with [objects], whose page tree is the object 2. */
	fun <T> reading(vararg objects: Pair<Int, String>, read: (PageListReader) -> T): T = PageListReader(
		InMemoryDocument(HandwrittenPdf(*objects).plain()), null, PAdESUtils.DEFAULT_PDF_MEMORY_USAGE_SETTING,
	).use(read)

	/** The widths of all pages of the document with [objects]. */
	fun widthsOf(vararg objects: Pair<Int, String>): List<Int> = reading(*objects) { reader ->
		(1..reader.numberOfPages).map { reader.getPDPage(it).mediaBox.width.toInt() }
	}

	val pages = arrayOf(5 to page(5), 6 to page(6), 7 to page(7))

	test("the number of pages that the document gives does not matter") {
		listOf(3, 0, 1, 2, 9, -1, Int.MAX_VALUE, "/X", "(3)").forEach { count ->
			withClue(count) {
				widthsOf(2 to part("5 0 R 6 0 R 7 0 R", count), *pages) shouldContainExactly listOf(5, 6, 7)
				widthsOf(
					2 to part("5 0 R 8 0 R 7 0 R", count), 8 to part("6 0 R 6 0 R", count), *pages,
				) shouldContainExactly listOf(5, 6, 6, 7)
			}
		}
	}

	test("what is no page and no part of the tree is left out") {
		widthsOf(2 to part("99 0 R 5 0 R null 7 [6 0 R] (6) 6 0 R"), *pages) shouldContainExactly listOf(5, 6)
		widthsOf(2 to part("5 0 R 8 0 R"), 8 to "<</Type/Pages/Kids[]>>", *pages) shouldContainExactly listOf(5)
		widthsOf(2 to "<</Kids[]>>", *pages).shouldBeEmpty()
	}

	test("a page counts whatever type it gives, and a part of the tree also without one") {
		widthsOf(
			2 to "<</Kids[5 0 R 8 0 R]>>", 5 to "<</MediaBox[0 0 5 100]>>", 8 to "<</Kids[6 0 R]>>",
			6 to "<</Type/X/MediaBox[0 0 6 100]>>",
		) shouldContainExactly listOf(5, 6)
		widthsOf(2 to page(8)) shouldContainExactly listOf(8)
	}

	test("what only some programs take for a page is one, and what it names is read too") {
		val box = "/MediaBox[0 0 8 100]"

		listOf(
			"/Type/Page/Kids[]", "/Type/Page/Kids 9 0 R", "/Type/Page/Kids null", "/Type/Page/Kids 5", "/Kids[]",
			"/Kids 99 0 R", "/Type/X/Kids[]", "/Type(Pages)/Kids[]", "/Type/Pages", "/Type/Pages/Kids null",
			"/Type/Pages/Kids 5", "/Type/Pages/Kids 99 0 R",
		).forEach { entries ->
			withClue(entries) {
				widthsOf(2 to part("5 0 R 8 0 R 6 0 R"), 8 to "<<$entries$box>>", 9 to "[]", *pages)
					.shouldContainExactly(5, 8, 6)
			}
		}
		widthsOf(2 to part("5 0 R 8 0 R"), 8 to "<</Type/Page/Kids[6 0 R 7 0 R]$box>>", *pages)
			.shouldContainExactly(5, 8, 6, 7)
	}

	test("the way to a page tells its number by the sizes the tree gives, and whether everybody takes it for one") {
		/** The ways to all pages of the document with [objects], and to the one after the last. */
		fun waysIn(vararg objects: Pair<Int, String>) =
			reading(*objects) { reader -> (1..reader.numberOfPages + 1).map(reader::wayTo) }

		waysIn(2 to part("5 0 R 6 0 R", 2), *pages) shouldContainExactly listOf(1L to true, 2L to true, null)
		waysIn(2 to part("5 0 R 6 0 R", 1), *pages) shouldContainExactly listOf(1L to true, null to true, null)
		mapOf(
			1 to listOf(1L, null, 2L), 2 to listOf(1L, 2L, 3L), 3 to listOf(1L, 2L, null), 0 to listOf(null, null, 1L),
		).forEach { (count, numbers) ->
			withClue(count) {
				waysIn(2 to part("8 0 R 7 0 R", 3), 8 to part("5 0 R 6 0 R", count), *pages) shouldContainExactly
					numbers.map { it to true } + null
			}
		}
		listOf("/Type/Page", "").forEach {
			waysIn(2 to part("8 0 R"), 8 to "<<$it>>") shouldContainExactly listOf(1L to true, null)
		}
		listOf("/Type/Page/Kids[]", "/Type/Page/Kids null", "/Type/X", "/Type/Pages", "/Type(Page)").forEach {
			withClue(it) { waysIn(2 to part("8 0 R"), 8 to "<<$it>>") shouldContainExactly listOf(1L to false, null) }
		}
	}

	test("the parts above a page are those that name it, whatever it says itself") {
		/** The number that each part above the pages of the document with [objects] gives for its size. */
		fun sizesAbove(vararg objects: Pair<Int, String>) = reading(*objects) { reader ->
			(1..reader.numberOfPages).map { page -> reader.partsAbove(page).map { it.getInt(COSName.COUNT) } }
		}

		sizesAbove(2 to part("8 0 R 6 0 R 9 0 R", 10), 8 to part("5 0 R", 11), 9 to part("8 0 R", 12), *pages)
			.shouldContainExactly(listOf(11, 10), listOf(10), listOf(11, 12, 10))
		sizesAbove(2 to page(8)) shouldContainExactly listOf(emptyList())
	}

	test("a part of the tree that lies within itself is left out there, and one that is named again is not") {
		widthsOf(2 to part("5 0 R 8 0 R 7 0 R"), 8 to part("2 0 R 6 0 R 8 0 R"), *pages)
			.shouldContainExactly(5, 6, 7)
		widthsOf(2 to part("8 0 R 7 0 R 8 0 R"), 8 to part("5 0 R 6 0 R"), *pages)
			.shouldContainExactly(5, 6, 7, 5, 6)
	}

	test("a tree of many levels is read") {
		val levels = Array(20_000) { 10 + it to part(if (it == 19_999) "5 0 R" else "${11 + it} 0 R") }

		widthsOf(2 to part("10 0 R"), *levels, *pages) shouldContainExactly listOf(5)
	}

	test("a few parts that name each other again and again are refused before the list fills the memory") {
		val doubled = Array(20) { 10 + it to part(if (it == 19) "5 0 R 5 0 R" else "${11 + it} 0 R ".repeat(2)) }
		val limits = UnpackingLimits(stream = 1_000_000, together = 1_000_000, objects = 1_000_000)
		val budget = UnpackingBudget(limits)

		budget.during {
			reading(2 to part("5 0 R"), *pages) { it.numberOfPages } shouldBe 1
			budget.exceeded shouldBe false
			shouldThrow<ObjectsTooLargeException> {
				reading(2 to part("10 0 R"), *doubled, *pages) { it.numberOfPages }
			}
		}
		budget.exceeded shouldBe true
	}
})
