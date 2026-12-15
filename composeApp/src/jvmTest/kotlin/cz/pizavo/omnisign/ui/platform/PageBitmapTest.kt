package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.awt.image.BufferedImage

/**
 * Unit tests for [toPageBitmap]: every pixel of a rendered page reaches the bitmap in its colour, opaque, whether the
 * page is copied in one strip, in strips of several rows that leave a shorter one at the bottom, or a row at a time
 * where a row is wider than a strip.
 */
class PageBitmapTest : FunSpec({

	/**
	 * A colour of its own for the pixel at [x], [y], whose red, green and blue differ, so that two channels swapped
	 * show.
	 */
	fun colorAt(x: Int, y: Int): Int =
		((x * 37 + 11) % 256 shl 16) or ((y * 53 + 7) % 256 shl 8) or ((x * 5 + y * 3 + 101) % 256)

	/**
	 * A page [width] by [height] pixels of the type PDFBox renders a page as, each pixel in the colour [colorAt] gives.
	 */
	fun page(width: Int, height: Int): BufferedImage =
		BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
			for (y in 0 until height) {
				for (x in 0 until width) setRGB(x, y, colorAt(x, y))
			}
		}

	/**
	 * The colours of [page]'s pixels row by row, as `0xAARRGGBB`, all opaque.
	 */
	fun colorsOf(page: BufferedImage): List<Int> =
		(0 until page.height).flatMap { y -> (0 until page.width).map { x -> page.getRGB(x, y) } }

	/**
	 * The colours of [bitmap]'s pixels row by row, as `0xAARRGGBB`.
	 */
	fun colorsOf(bitmap: ImageBitmap): List<Int> {
		val pixels = bitmap.toPixelMap()
		return (0 until bitmap.height).flatMap { y -> (0 until bitmap.width).map { x -> pixels[x, y].toArgb() } }
	}

	test("copies a page in one strip, every pixel in its colour and opaque") {
		val page = page(width = 5, height = 4)

		val bitmap = page.toPageBitmap()

		bitmap.width shouldBe 5
		bitmap.height shouldBe 4
		colorsOf(bitmap) shouldBe colorsOf(page)
	}

	test("copies a page in strips of several rows, the last one shorter, every pixel in its colour") {
		val page = page(width = 7, height = 13)

		val bitmap = page.toPageBitmap(stripPixels = 7 * 3)

		colorsOf(bitmap) shouldBe colorsOf(page)
	}

	test("copies a page a row at a time where a row is wider than a strip, every pixel in its colour") {
		val page = page(width = 9, height = 5)

		val bitmap = page.toPageBitmap(stripPixels = 4)

		colorsOf(bitmap) shouldBe colorsOf(page)
	}
})
