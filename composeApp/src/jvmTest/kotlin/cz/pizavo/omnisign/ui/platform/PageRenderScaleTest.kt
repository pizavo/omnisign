package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeLessThanOrEqual
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.shouldBe

/**
 * Tests for [pageRenderScale]: a page is rendered at the width it is shown at, whatever its size on paper, up to the
 * largest a float can hold, a large page shown at a high zoom is held to the pixel limits, and a page without area
 * renders at 72 DPI.
 */
class PageRenderScaleTest : FunSpec({

	test("an A4 page shown 868 pixels wide is rendered 868 pixels wide") {
		595f * pageRenderScale(widthPx = 868, pageWidth = 595f, pageHeight = 842f) shouldBe (868f plusOrMinus 0.01f)
	}

	test("an A0 drawing shown 868 pixels wide is rendered 868 pixels wide too, not at its size on paper") {
		val scale = pageRenderScale(widthPx = 868, pageWidth = 2384f, pageHeight = 3370f)

		2384f * scale shouldBe (868f plusOrMinus 0.01f)
	}

	test("an A0 drawing shown at 400 % on a screen of double density is held to the pixel limit") {
		val scale = pageRenderScale(widthPx = 7136, pageWidth = 2384f, pageHeight = 3370f)
		val pixels = 2384.0 * scale * 3370.0 * scale

		pixels shouldBeLessThanOrEqual MAX_PAGE_PIXELS * 1.0001
		pixels shouldBeGreaterThan MAX_PAGE_PIXELS * 0.9999
		2384f * scale shouldBeLessThan 7136f
	}

	test("a page as large as a float can hold is still rendered at the width it is shown at") {
		val scale = pageRenderScale(widthPx = 868, pageWidth = Float.MAX_VALUE, pageHeight = Float.MAX_VALUE)

		Float.MAX_VALUE * scale shouldBe (868f plusOrMinus 0.01f)
	}

	test("a long receipt roll is held to the longest side") {
		val scale = pageRenderScale(widthPx = 868, pageWidth = 200f, pageHeight = 20_000f)

		20_000f * scale shouldBe (MAX_PAGE_SIDE.toFloat() plusOrMinus 0.5f)
	}

	test("a wide banner shown wider than the longest side is held to it") {
		val scale = pageRenderScale(widthPx = 30_000, pageWidth = 20_000f, pageHeight = 200f)

		20_000f * scale shouldBe (MAX_PAGE_SIDE.toFloat() plusOrMinus 0.5f)
	}

	test("a page without area, or a width that is not positive, renders at 72 DPI") {
		pageRenderScale(widthPx = 868, pageWidth = 0f, pageHeight = 842f) shouldBe 1f
		pageRenderScale(widthPx = 868, pageWidth = 595f, pageHeight = 0f) shouldBe 1f
		pageRenderScale(widthPx = 868, pageWidth = 595f, pageHeight = -1f) shouldBe 1f
		pageRenderScale(widthPx = 868, pageWidth = Float.NaN, pageHeight = 842f) shouldBe 1f
		pageRenderScale(widthPx = 868, pageWidth = 595f, pageHeight = Float.POSITIVE_INFINITY) shouldBe 1f
		pageRenderScale(widthPx = 0, pageWidth = 595f, pageHeight = 842f) shouldBe 1f
	}
})
