package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import cz.pizavo.omnisign.ui.model.PdfDocumentInfo
import cz.pizavo.omnisign.ui.model.PdfViewerState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import cz.pizavo.omnisign.ui.platform.getPdfPageCount
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.pdfviewer_next_page
import omnisign.composeapp.generated.resources.pdfviewer_page_of_description
import omnisign.composeapp.generated.resources.pdfviewer_page_render_failed
import omnisign.composeapp.generated.resources.pdfviewer_previous_page
import omnisign.composeapp.generated.resources.pdfviewer_zoom_in
import omnisign.composeapp.generated.resources.pdfviewer_zoom_out
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.jetbrains.compose.resources.getString
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * UI tests for [PdfViewerContent]: a file name too long for the navigation bar is cut short, and the zoom and page
 * buttons keep their full width and keep working; the page is laid out as wide as it is rendered; a page that cannot
 * be rendered shows a message in its place; and a document without pages says so, with nothing to turn to.
 */
@OptIn(ExperimentalTestApi::class)
class PdfViewerContentTest : FunSpec({

	/**
	 * A two-page PDF of blank 100 x 200 point pages, small enough to render at once.
	 */
	val pdf = PDDocument().use { document ->
		repeat(2) { document.addPage(PDPage(PDRectangle(100f, 200f))) }
		ByteArrayOutputStream().also { document.save(it) }.toByteArray()
	}

	/**
	 * A file name far wider than the 500 dp bar the tests lay the viewer out in.
	 */
	val longName = "Smlouva_o_dilo_".repeat(20) + "podepsano_final.pdf"

	/**
	 * The viewer state showing the two-page [pdf] under [name], at its first page and 100 %.
	 */
	fun stateNamed(name: String) = PdfViewerState(document = PdfDocumentInfo(name, pdf, pageCount = 2))

	test("a long file name leaves the zoom and page buttons their full width, inside the bar") {
		val next = getString(Res.string.pdfviewer_next_page)
		val zoomIn = getString(Res.string.pdfviewer_zoom_in)
		val zoomOut = getString(Res.string.pdfviewer_zoom_out)
		var name by mutableStateOf("a.pdf")
		runComposeUiTest {
			setContent {
				Box(Modifier.size(500.dp, 400.dp)) {
					PdfViewerContent(
						state = stateNamed(name),
						onPreviousPage = {},
						onNextPage = {},
						onZoomIn = {},
						onZoomOut = {},
						onResetZoom = {},
					)
				}
			}
			val nextWidth = onNodeWithText(next).getUnclippedBoundsInRoot().width
			val zoomInWidth = onNodeWithText(zoomIn).getUnclippedBoundsInRoot().width

			name = longName
			waitForIdle()

			val nextBounds = onNodeWithText(next).getUnclippedBoundsInRoot()
			nextBounds.width shouldBe nextWidth
			nextBounds.right shouldBeLessThanOrEqualTo 500.dp
			onNodeWithText(zoomIn).getUnclippedBoundsInRoot().width shouldBe zoomInWidth
			val nameRight = onNodeWithText(longName).getUnclippedBoundsInRoot().right
			nameRight shouldBeLessThanOrEqualTo onNodeWithText(zoomOut).getUnclippedBoundsInRoot().left
		}
	}

	test("with a long file name, the next-page button still turns the page") {
		val next = getString(Res.string.pdfviewer_next_page)
		var pagesTurned = 0
		runComposeUiTest {
			setContent {
				Box(Modifier.size(500.dp, 400.dp)) {
					PdfViewerContent(
						state = stateNamed(longName),
						onPreviousPage = {},
						onNextPage = { pagesTurned++ },
						onZoomIn = {},
						onZoomOut = {},
						onResetZoom = {},
					)
				}
			}

			onNodeWithText(next).performClick()
			waitForIdle()
		}

		pagesTurned shouldBe 1
	}

	test("the page is laid out as wide as the viewer has it rendered") {
		val description = getString(Res.string.pdfviewer_page_of_description, 1, 2)
		runComposeUiTest {
			setContent {
				Box(Modifier.size(500.dp, 400.dp)) {
					PdfViewerContent(
						state = stateNamed("a.pdf").copy(zoomLevel = 2f),
						onPreviousPage = {},
						onNextPage = {},
						onZoomIn = {},
						onZoomOut = {},
						onResetZoom = {},
					)
				}
			}
			waitUntil(timeoutMillis = 10_000) {
				onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
			}

			val screen = density
			val shown = onNodeWithContentDescription(description).getUnclippedBoundsInRoot().width
			shown shouldBe with(screen) { shownPageWidthPx(zoomLevel = 2f, density = screen).toDp() }
		}
	}

	test("a page that cannot be rendered shows a message in its place, under the file name") {
		val failed = getString(Res.string.pdfviewer_page_render_failed)
		val broken = PdfDocumentInfo("broken.pdf", "not a PDF".encodeToByteArray(), pageCount = 1)
		runComposeUiTest {
			setContent {
				Box(Modifier.size(500.dp, 400.dp)) {
					PdfViewerContent(
						state = PdfViewerState(document = broken),
						onPreviousPage = {},
						onNextPage = {},
						onZoomIn = {},
						onZoomOut = {},
						onResetZoom = {},
					)
				}
			}
			waitUntil(timeoutMillis = 10_000) { onAllNodesWithText(failed).fetchSemanticsNodes().isNotEmpty() }

			onNodeWithText("broken.pdf").assertExists()
		}
	}

	test("a document without pages says so in the user's language, renders nothing and has no page to turn to") {
		val empty = PDDocument().use { document ->
			ByteArrayOutputStream().also { document.save(it) }.toByteArray()
		}
		val pageCount = getPdfPageCount(empty)
		val previous = getString(Res.string.pdfviewer_previous_page)
		val next = getString(Res.string.pdfviewer_next_page)
		val messages = mapOf(
			"en" to "This document has no pages.",
			"cs" to "Tento dokument nemá žádné stránky.",
			"sk" to "Tento dokument nemá žiadne strany.",
		)
		val locale = Locale.getDefault()
		try {
			messages.forEach { (tag, message) ->
				runComposeUiTest {
					setContent {
						CompositionLocalProvider(LocalAppLocale provides tag) {
							Box(Modifier.size(500.dp, 400.dp)) {
								PdfViewerContent(
									state = PdfViewerState(document = PdfDocumentInfo("empty.pdf", empty, pageCount)),
									onPreviousPage = {},
									onNextPage = {},
									onZoomIn = {},
									onZoomOut = {},
									onResetZoom = {},
								)
							}
						}
					}

					onNodeWithText(message).assertExists()
					onNodeWithText("empty.pdf").assertExists()
					onNodeWithText("0 / 0").assertExists()
					onNodeWithText(previous).assertIsNotEnabled()
					onNodeWithText(next).assertIsNotEnabled()
				}
			}
		} finally {
			Locale.setDefault(locale)
		}
	}
})
