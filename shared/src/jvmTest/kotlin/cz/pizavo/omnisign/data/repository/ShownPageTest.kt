package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle

/**
 * Verifies that [ShownPage] gives a page the size it is shown with, and tells how far the corner that is seen lies from
 * the one DSS counts from.
 */
class ShownPageTest : FunSpec({

	/** What is known of a page of [whole] size that is cut to [cut] and turned by [rotation]. */
	fun shown(rotation: Int, whole: PDRectangle, cut: PDRectangle? = null): List<Any> =
		ShownPage(PDPage(whole).apply { this.rotation = rotation; cut?.let { cropBox = it } })
			.run { listOf(width, height, offsetX, offsetY, isOnItsSide) }

	/** A rectangle of [width] and [height] whose bottom left corner is at [x] and [y]. */
	fun rectangle(x: Int, y: Int, width: Int, height: Int) =
		PDRectangle(x.toFloat(), y.toFloat(), width.toFloat(), height.toFloat())

	val whole = rectangle(-100, -50, 400, 600)

	test("a page that is not cut is shown whole, on its side when it is turned by a quarter") {
		shown(0, whole) shouldBe listOf(400f, 600f, 0f, 0f, false)
		shown(90, whole) shouldBe listOf(600f, 400f, 0f, 0f, true)
		shown(180, whole) shouldBe listOf(400f, 600f, 0f, 0f, false)
		shown(270, whole) shouldBe listOf(600f, 400f, 0f, 0f, true)
	}

	test("the corner that is seen of a cut page depends on how the page is turned") {
		val cut = rectangle(-90, -30, 300, 500)

		shown(0, whole, cut) shouldBe listOf(300f, 500f, 10f, 80f, false)
		shown(90, whole, cut) shouldBe listOf(500f, 300f, 20f, 10f, true)
		shown(180, whole, cut) shouldBe listOf(300f, 500f, 90f, 20f, false)
		shown(270, whole, cut) shouldBe listOf(500f, 300f, 80f, 90f, true)
	}

	test("a crop box that reaches past the page counts up to its edge, and one beside the page not at all") {
		shown(0, whole, rectangle(-500, -500, 2000, 2000)) shouldBe listOf(400f, 600f, 0f, 0f, false)
		listOf(rectangle(1000, 0, 50, 50), rectangle(0, 1000, 50, 50)).forEach { beside ->
			withClue(beside) { shown(0, whole, beside) shouldBe listOf(400f, 600f, 0f, 0f, false) }
		}
	}

	test("a crop box without a width or a height leaves the page whole") {
		listOf(rectangle(0, 0, 0, 50), rectangle(0, 0, 50, 0)).forEach { empty ->
			withClue(empty) { shown(0, whole, empty) shouldBe listOf(400f, 600f, 0f, 0f, false) }
		}
	}
})
