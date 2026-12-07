package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.platform.UriHandler
import cz.pizavo.omnisign.ui.toast.ToastDuration
import cz.pizavo.omnisign.ui.toast.ToastMessage
import cz.pizavo.omnisign.ui.toast.ToastService
import cz.pizavo.omnisign.ui.toast.ToastText
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.externallink_toast_open_failed
import java.io.IOException
import java.net.URISyntaxException

/**
 * Unit tests for [FailureReportingUriHandler]: a link the platform's handler opens goes to that handler alone, and
 * one it fails to open, whatever it throws, is named in a toast instead of the failure leaving the click.
 */
class FailureReportingUriHandlerTest : FunSpec({

	/** A [UriHandler] that fails every link with [failure], as the desktop's does where no browser starts. */
	fun failingWith(failure: Exception) = object : UriHandler {
		override fun openUri(uri: String) {
			throw failure
		}
	}

	test("a link the platform opens is handed to it, and no toast shows") {
		val opened = mutableListOf<String>()
		val toasts = ToastService()
		val platform = object : UriHandler {
			override fun openUri(uri: String) {
				opened += uri
			}
		}

		FailureReportingUriHandler(platform, toasts).openUri("https://example.org/docs")

		opened shouldBe listOf("https://example.org/docs")
		toasts.active.value.shouldBeNull()
	}

	test("a link the platform cannot open is named in a long toast, whatever the platform throws") {
		val link = "https://example.org/docs"
		listOf(
			IOException("Failed to show URI:https://example.org/docs"),
			UnsupportedOperationException("The BROWSE action is not supported on the current platform!"),
			URISyntaxException("https://example.org/a b", "Illegal character in path"),
		).forEach { failure ->
			val toasts = ToastService()

			FailureReportingUriHandler(failingWith(failure), toasts).openUri(link)

			toasts.active.value?.message shouldBe ToastMessage(
				text = ToastText.Resource(Res.string.externallink_toast_open_failed, listOf(link)),
				duration = ToastDuration.Long,
			)
		}
	}
})
