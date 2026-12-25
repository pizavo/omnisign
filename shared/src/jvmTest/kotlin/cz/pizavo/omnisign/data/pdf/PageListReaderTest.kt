package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESUtils
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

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
		widthsOf(2 to part("5 0 R 8 0 R"), 8 to "<</Type/Pages>>", *pages) shouldContainExactly listOf(5)
		widthsOf(2 to "<</Type/Pages/Kids 5>>", *pages).shouldBeEmpty()
	}

	test("a page counts whatever type it gives, and a part of the tree also without one") {
		widthsOf(
			2 to "<</Kids[5 0 R 8 0 R]>>", 5 to "<</MediaBox[0 0 5 100]>>", 8 to "<</Type/X/Kids[6 0 R]>>",
			6 to "<</Type/X/MediaBox[0 0 6 100]>>",
		) shouldContainExactly listOf(5, 6)
		widthsOf(2 to page(8)) shouldContainExactly listOf(8)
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
