package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.khronos.webgl.get

/**
 * The big-endian 32-bit number at [offset] of [bytes].
 */
private fun bigEndianInt(bytes: ByteArray, offset: Int): Int =
	(0 until 4).fold(0) { value, i -> (value shl 8) or (bytes[offset + i].toInt() and 0xff) }

/**
 * Checks in the browser that the MuPDF shim measures a page as it renders it, its crop box turned by its rotation,
 * and renders a page at the scale it is given.
 */
class MuPdfShimTest : FunSpec({

	test("a page measures its crop box, turned by its rotation") {
		val bytes = twoPagePdf().toUint8Array()
		val upright = MuPdfShim.getPageSize(bytes, 0)
		val turned = MuPdfShim.getPageSize(bytes, 1)

		listOf(upright[0], upright[1]) shouldBe listOf(100.0, 200.0)
		listOf(turned[0], turned[1]) shouldBe listOf(200.0, 100.0)
	}

	test("a page renders at its size in points times the scale") {
		val png = MuPdfShim.renderPagePng(twoPagePdf().toUint8Array(), pageIndex = 1, scale = 1.5).toByteArray()

		listOf(bigEndianInt(png, 16), bigEndianInt(png, 20)) shouldBe listOf(300, 150)
	}
})
