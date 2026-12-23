package cz.pizavo.omnisign.ui.platform

/**
 * A two-page PDF of 100 by 200 point pages, the second turned a quarter by `/Rotate 90`, written out with its
 * cross-reference table at the right byte offsets.
 */
internal fun twoPagePdf(): ByteArray {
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
