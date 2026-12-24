@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.ui.toast.ToastDuration
import cz.pizavo.omnisign.ui.toast.ToastMessage
import cz.pizavo.omnisign.ui.toast.ToastService
import cz.pizavo.omnisign.ui.toast.ToastText
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.externallink_toast_open_failed
import kotlin.js.ExperimentalWasmJsInterop

/**
 * Replaces `window.open` with a function that records the arguments of each call and opens nothing, keeping the
 * original for [restoreWindowOpen].
 */
private fun recordWindowOpen(): Unit = js(
	"""{
	window.omnisignOpenCalls = [];
	window.omnisignOriginalOpen = window.open;
	window.open = function (url, target, features) {
		window.omnisignOpenCalls.push([String(url), String(target), String(features)]);
		return null;
	};
}"""
)

/** Makes `window.open`, once [recordWindowOpen] replaced it, throw what it throws for an address it cannot parse. */
private fun refuseWindowOpen(): Unit = js(
	"""{
	window.open = function (url) {
		throw new DOMException("Unable to open a window with invalid URL '" + url + "'.", "SyntaxError");
	};
}"""
)

/** The arguments of each `window.open` call since [recordWindowOpen], as a JSON array of arrays. */
private fun recordedWindowOpenCalls(): String = js("JSON.stringify(window.omnisignOpenCalls)")

/** Puts back the `window.open` that [recordWindowOpen] replaced. */
private fun restoreWindowOpen(): Unit = js(
	"""{
	window.open = window.omnisignOriginalOpen;
	delete window.omnisignOpenCalls;
	delete window.omnisignOriginalOpen;
}"""
)

/**
 * Checks in the browser that [NewTabUriHandler] opens a web address in a new tab with `noopener` and `noreferrer`,
 * and opens nothing for a URL [isWebUrl] refuses. What the browser throws for an address it cannot parse after all
 * reaches [FailureReportingUriHandler], which names the link in a toast, rather than the click. Each test replaces
 * `window.open` with a recorder, or with a function that throws, so no tab opens.
 */
class NewTabUriHandlerTest : FunSpec({

	beforeTest { recordWindowOpen() }

	afterTest { restoreWindowOpen() }

	test("opens a web address in a new tab without an opener or a referrer") {
		NewTabUriHandler().openUri("https://example.org/docs")

		recordedWindowOpenCalls() shouldBe """[["https://example.org/docs","_blank","noopener,noreferrer"]]"""
	}

	test("opens nothing for a javascript: URL") {
		NewTabUriHandler().openUri("javascript:alert(document.domain)")

		recordedWindowOpenCalls() shouldBe "[]"
	}

	test("opens nothing for a URL that names one host before another") {
		NewTabUriHandler().openUri("https://github.com@attacker.example/")

		recordedWindowOpenCalls() shouldBe "[]"
	}

	test("opens nothing for an address no browser can open") {
		NewTabUriHandler().openUri("https://h:99999/")
		NewTabUriHandler().openUri("https://256.1.1.1/")

		recordedWindowOpenCalls() shouldBe "[]"
	}

	test("fails as a URI handler does, with an IllegalArgumentException, when the browser refuses an address") {
		refuseWindowOpen()

		shouldThrow<IllegalArgumentException> { NewTabUriHandler().openUri("https://xn--a.example/") }
	}

	test("names a link the browser refuses in a toast, and lets nothing leave the click") {
		val link = "https://xn--a.example/"
		val toasts = ToastService()
		refuseWindowOpen()

		FailureReportingUriHandler(NewTabUriHandler(), toasts).openUri(link)

		toasts.active.value?.message shouldBe ToastMessage(
			text = ToastText.Resource(Res.string.externallink_toast_open_failed, listOf(link)),
			duration = ToastDuration.Long,
		)
	}
})
