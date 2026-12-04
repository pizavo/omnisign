@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.ui.platform

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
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
 * and opens nothing for a URL [isWebUrl] refuses. Each test replaces `window.open` with a recorder, so no tab opens.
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
})
