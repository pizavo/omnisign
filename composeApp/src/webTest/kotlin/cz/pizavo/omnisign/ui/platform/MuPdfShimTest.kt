package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.khronos.webgl.get

/**
 * A two-page PDF of 100 by 200 point pages, the second turned a quarter by `/Rotate 90`, written out with its
 * cross-reference table at the right byte offsets.
 */
private fun twoPagePdf(): ByteArray {
	val objects = listOf(
		"<< /Type /Catalog /Pages 2 0 R >>",
		"<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>",
		"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 200] >>",
		"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 200] /Rotate 90 >>",
	)
	val pdf = StringBuilder("%PDF-1.4\n")
	val offsets = objects.mapIndexed { index, body ->
		pdf.length.also { pdf.append("${index + 1} 0 obj\n$body\nendobj\n") }
	}
	val xref = pdf.length
	pdf.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
	offsets.forEach { pdf.append(it.toString().padStart(10, '0')).append(" 00000 n \n") }
	pdf.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
	return pdf.toString().encodeToByteArray()
}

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
