package cz.pizavo.omnisign.ui.platform

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.ImageBitmap
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/**
 * An applier for a composition that emits nothing.
 */
private fun emptyApplier() = object : AbstractApplier<Unit>(Unit) {
	override fun insertTopDown(index: Int, instance: Unit) = Unit
	override fun insertBottomUp(index: Int, instance: Unit) = Unit
	override fun remove(index: Int, count: Int) = Unit
	override fun move(from: Int, to: Int, count: Int) = Unit
	override fun onClear() = Unit
}

/**
 * Composes [content] and runs [block], which draws each frame by calling the function it is given. Everything the
 * composition or a frame started has run, up to the next frame it waits for, by the time [block] goes on.
 */
private suspend fun composing(content: @Composable () -> Unit, block: suspend (drawFrame: suspend () -> Unit) -> Unit) =
	coroutineScope {
		val clock = BroadcastFrameClock()
		val recomposer = Recomposer(coroutineContext)
		val recomposing = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
		val composition = Composition(emptyApplier(), recomposer)
		try {
			composition.setContent(content)
			delay(20.milliseconds)
			block {
				Snapshot.sendApplyNotifications()
				delay(20.milliseconds)
				clock.sendFrame(0)
				delay(20.milliseconds)
			}
		} finally {
			composition.dispose()
			recomposer.cancel()
			recomposing.join()
		}
	}

/**
 * Checks in the browser that [rememberRenderedPage] leaves out the pages and widths that a newer one replaced by the
 * next frame, and that [rememberPdfPageBitmap] renders the page it is asked for with MuPDF. The specs draw the frames
 * themselves.
 */
class WebPdfPageRendererTest : FunSpec({

	val document = ByteArray(0)

	test("of a zoom step in each frame, only the last is rendered") {
		val rendered = mutableListOf<Int>()
		var width by mutableStateOf(100)

		composing({
			rememberRenderedPage(document, 0, width) { _, _, widthPx -> ImageBitmap(1, 1).also { rendered += widthPx } }
		}) { drawFrame ->
			listOf(200, 300, 400).forEach {
				width = it
				drawFrame()
			}
			rendered.shouldBeEmpty()

			drawFrame()
		}

		rendered shouldBe listOf(400)
	}

	test("of a page change in each frame, only the last is rendered") {
		val rendered = mutableListOf<Int>()
		var page by mutableStateOf(0)

		composing({
			rememberRenderedPage(document, page, 100) { _, index, _ -> ImageBitmap(1, 1).also { rendered += index } }
		}) { drawFrame ->
			listOf(1, 2, 3).forEach {
				page = it
				drawFrame()
			}
			drawFrame()
		}

		rendered shouldBe listOf(3)
	}

	test("a new width keeps the bitmap of the previous one until its own is rendered") {
		val shown = mutableListOf<PdfPageBitmap>()
		var width by mutableStateOf(100)

		composing({
			shown += rememberRenderedPage(document, 0, width) { _, _, widthPx -> ImageBitmap(widthPx, 1) }
		}) { drawFrame ->
			repeat(2) { drawFrame() }
			width = 200
			repeat(3) { drawFrame() }
		}

		val rendered = shown.dropWhile { it == PdfPageBitmap.Rendering }
		rendered shouldNotContain PdfPageBitmap.Rendering
		rendered.map { (it as PdfPageBitmap.Rendered).bitmap.width }.distinct() shouldBe listOf(100, 200)
	}

	test("a page is rendered at the width it is shown at") {
		val pdf = twoPagePdf()
		var shown: PdfPageBitmap? = null

		composing({ shown = rememberPdfPageBitmap(pdf, 1, 300) }) { drawFrame -> repeat(3) { drawFrame() } }

		val bitmap = (shown as PdfPageBitmap.Rendered).bitmap
		listOf(bitmap.width, bitmap.height) shouldBe listOf(300, 150)
	}

	test("a document that cannot be read gives a failure rather than an exception") {
		val unreadable = "not a PDF".encodeToByteArray()
		var shown: PdfPageBitmap? = null

		composing({ shown = rememberPdfPageBitmap(unreadable, 0, 300) }) { drawFrame -> repeat(3) { drawFrame() } }

		shown shouldBe PdfPageBitmap.Failed
	}
})
