package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import java.io.ByteArrayOutputStream

/**
 * UI tests for the desktop [rememberPdfPageBitmap]: a new scale keeps the bitmap of the previous one until its own
 * is rendered, so a zoom step never blanks the page, while a new page starts from nothing.
 */
@OptIn(ExperimentalTestApi::class)
class PdfPageRendererTest : FunSpec({

	/**
	 * Builds a PDF of [pages] blank pages, each 100 points wide and 200 points tall.
	 */
	fun blankPdf(pages: Int): ByteArray = PDDocument().use { document ->
		repeat(pages) { document.addPage(PDPage(PDRectangle(100f, 200f))) }
		ByteArrayOutputStream().also { document.save(it) }.toByteArray()
	}

	test("a new scale keeps the bitmap of the previous one until its own is rendered") {
		val pdf = blankPdf(pages = 1)
		var scale by mutableStateOf(1f)
		val returned = mutableListOf<ImageBitmap?>()
		runComposeUiTest {
			setContent { returned += rememberPdfPageBitmap(pdf, pageIndex = 0, scale = scale) }
			waitUntil(timeoutMillis = 10_000) { returned.lastOrNull()?.width == 100 }

			runOnIdle { scale = 2f }
			waitUntil(timeoutMillis = 10_000) { returned.lastOrNull()?.width == 200 }
		}

		returned.dropWhile { it == null } shouldNotContain null
	}

	test("a new page starts from nothing rather than showing the previous page") {
		val pdf = blankPdf(pages = 2)
		var page by mutableStateOf(0)
		val returned = mutableListOf<ImageBitmap?>()
		runComposeUiTest {
			setContent { returned += rememberPdfPageBitmap(pdf, pageIndex = page, scale = 1f) }
			waitUntil(timeoutMillis = 10_000) { returned.lastOrNull() != null }
			val firstPage = returned.last()

			runOnIdle { page = 1 }
			waitUntil(timeoutMillis = 10_000) { returned.lastOrNull().let { it != null && it !== firstPage } }
		}

		returned.dropWhile { it == null } shouldContain null
	}
})
