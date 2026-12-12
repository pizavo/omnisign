package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import kotlin.coroutines.EmptyCoroutineContext

/**
 * UI tests for the desktop [rememberPdfPageBitmap]: a page is rendered at the width it is shown at, whatever its size
 * on paper or its rotation, and a page too large for that is held to the longest side; a new width keeps the bitmap
 * of the previous one until its own is rendered, while a new page starts from nothing; a render cut short by a newer
 * width neither replaces the newer page nor logs a failure; a page keeps its colours; and a document that cannot be
 * read, or has no pages, gives a logged failure rather than an exception.
 */
@OptIn(ExperimentalTestApi::class)
class PdfPageRendererTest : FunSpec({

	/**
	 * Builds a PDF of [pages] blank pages, each [width] by [height] points and turned by [degrees] degrees.
	 */
	fun blankPdf(pages: Int, width: Float = 100f, height: Float = 200f, degrees: Int = 0): ByteArray =
		PDDocument().use { document ->
			repeat(pages) { document.addPage(PDPage(PDRectangle(width, height)).apply { rotation = degrees }) }
			ByteArrayOutputStream().also { document.save(it) }.toByteArray()
		}

	/**
	 * Builds a PDF of one page 100 by 200 points, white but for a red top left quarter and a blue bottom right one.
	 */
	fun quarteredPdf(): ByteArray =
		PDDocument().use { document ->
			val page = PDPage(PDRectangle(100f, 200f)).also { document.addPage(it) }
			PDPageContentStream(document, page).use { content ->
				content.setNonStrokingColor(1f, 0f, 0f)
				content.addRect(0f, 100f, 50f, 100f)
				content.fill()
				content.setNonStrokingColor(0f, 0f, 1f)
				content.addRect(50f, 0f, 50f, 100f)
				content.fill()
			}
			ByteArrayOutputStream().also { document.save(it) }.toByteArray()
		}

	/**
	 * The width of the bitmap [page] holds, or 0 when it holds none.
	 */
	fun widthOf(page: PdfPageBitmap?): Int = (page as? PdfPageBitmap.Rendered)?.bitmap?.width ?: 0

	/**
	 * The height of the bitmap [page] holds, or 0 when it holds none.
	 */
	fun heightOf(page: PdfPageBitmap?): Int = (page as? PdfPageBitmap.Rendered)?.bitmap?.height ?: 0

	/**
	 * Runs [block] and returns the warnings the renderer logged meanwhile.
	 */
	fun warningsDuring(block: () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.ui.platform.PdfPageRenderer") as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		try {
			block()
		} finally {
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	/**
	 * Renders page [pageIndex] of [pdf] [widthPx] pixels wide and returns the first result other than
	 * [PdfPageBitmap.Rendering].
	 */
	fun renderOnce(pdf: ByteArray, pageIndex: Int, widthPx: Int): PdfPageBitmap {
		var page: PdfPageBitmap = PdfPageBitmap.Rendering
		runComposeUiTest {
			setContent { page = rememberPdfPageBitmap(pdf, pageIndex, widthPx) }
			waitUntil(timeoutMillis = 30_000) { page != PdfPageBitmap.Rendering }
		}
		return page
	}

	test("a new width keeps the bitmap of the previous one until its own is rendered") {
		val pdf = blankPdf(pages = 1)
		var width by mutableStateOf(100)
		val returned = mutableListOf<PdfPageBitmap>()
		runComposeUiTest {
			setContent { returned += rememberPdfPageBitmap(pdf, pageIndex = 0, widthPx = width) }
			waitUntil(timeoutMillis = 10_000) { widthOf(returned.lastOrNull()) == 100 }

			runOnIdle { width = 200 }
			waitUntil(timeoutMillis = 10_000) { widthOf(returned.lastOrNull()) == 200 }
		}

		returned.dropWhile { it == PdfPageBitmap.Rendering } shouldNotContain PdfPageBitmap.Rendering
	}

	test("a new page starts from nothing rather than showing the previous page") {
		val pdf = blankPdf(pages = 2)
		var page by mutableStateOf(0)
		val returned = mutableListOf<PdfPageBitmap>()
		runComposeUiTest {
			setContent { returned += rememberPdfPageBitmap(pdf, pageIndex = page, widthPx = 100) }
			waitUntil(timeoutMillis = 10_000) { returned.lastOrNull() is PdfPageBitmap.Rendered }
			val firstPage = returned.last()

			runOnIdle { page = 1 }
			waitUntil(timeoutMillis = 10_000) {
				returned.last().let { it is PdfPageBitmap.Rendered && it !== firstPage }
			}
		}

		returned.dropWhile { it == PdfPageBitmap.Rendering } shouldContain PdfPageBitmap.Rendering
	}

	test("an A0 page shown 300 pixels wide is rendered 300 pixels wide, not at its size on paper") {
		val page = renderOnce(blankPdf(pages = 1, width = 2384f, height = 3370f), pageIndex = 0, widthPx = 300)

		widthOf(page) shouldBeInRange 299..300
	}

	test("a page turned a quarter is rendered at the width it is shown at, its height on paper") {
		val page = renderOnce(blankPdf(pages = 1, degrees = 90), pageIndex = 0, widthPx = 200)

		widthOf(page) shouldBeInRange 199..200
	}

	test("a page turned upside down is rendered at the width it is shown at, its width on paper") {
		val page = renderOnce(blankPdf(pages = 1, degrees = 180), pageIndex = 0, widthPx = 200)

		widthOf(page) shouldBeInRange 199..200
	}

	test("a long roll shown wider than its longest side allows is held to that side") {
		val page = renderOnce(blankPdf(pages = 1, width = 100f, height = 20_000f), pageIndex = 0, widthPx = 1_000)

		widthOf(page) shouldBeInRange 81..82
		heightOf(page) shouldBeLessThanOrEqual MAX_PAGE_SIDE
	}

	test("a render cut short by a newer width neither replaces the newer page nor logs a failure") {
		val pdf = ByteArray(0)
		val neverDone = CompletableDeferred<ImageBitmap>()
		val render: suspend (ByteArray, Int, Int) -> ImageBitmap = { _, _, widthPx ->
			if (widthPx == 100) neverDone.await() else ImageBitmap(widthPx, 1)
		}
		var width by mutableStateOf(100)
		val returned = mutableListOf<PdfPageBitmap>()
		val warnings = warningsDuring {
			runComposeUiTest {
				setContent {
					returned += rememberRenderedPage(
						pdf,
						pageIndex = 0,
						widthPx = width,
						render = render,
						renderContext = EmptyCoroutineContext,
					)
				}
				waitForIdle()

				runOnIdle { width = 200 }
				waitUntil(timeoutMillis = 10_000) { widthOf(returned.lastOrNull()) == 200 }
				waitForIdle()
			}
		}

		returned shouldNotContain PdfPageBitmap.Failed
		widthOf(returned.last()) shouldBe 200
		warnings.shouldBeEmpty()
	}

	test("a page keeps its colours: red stays red, blue stays blue and white stays white") {
		val page = renderOnce(quarteredPdf(), pageIndex = 0, widthPx = 100)

		val pixels = (page as PdfPageBitmap.Rendered).bitmap.toPixelMap()
		pixels[25, 50].toArgb() shouldBe 0xFFFF0000.toInt()
		pixels[75, 150].toArgb() shouldBe 0xFF0000FF.toInt()
		pixels[75, 50].toArgb() shouldBe 0xFFFFFFFF.toInt()
		pixels[25, 150].toArgb() shouldBe 0xFFFFFFFF.toInt()
	}

	test("a document without pages gives a logged failure rather than an exception") {
		var page: PdfPageBitmap = PdfPageBitmap.Rendering
		val warnings = warningsDuring { page = renderOnce(blankPdf(pages = 0), pageIndex = 0, widthPx = 100) }

		page shouldBe PdfPageBitmap.Failed
		warnings shouldBe listOf("Could not render a page of the PDF document")
	}

	test("a document that cannot be read gives a logged failure rather than an exception") {
		var page: PdfPageBitmap = PdfPageBitmap.Rendering
		val unreadable = "not a PDF".encodeToByteArray()
		val warnings = warningsDuring { page = renderOnce(unreadable, pageIndex = 0, widthPx = 100) }

		page shouldBe PdfPageBitmap.Failed
		warnings shouldBe listOf("Could not render a page of the PDF document")
	}
})
