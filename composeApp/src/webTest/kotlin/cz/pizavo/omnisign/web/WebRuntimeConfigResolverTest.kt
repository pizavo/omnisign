@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.web

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.js.ExperimentalWasmJsInterop

/**
 * Replaces `window.fetch` with a function that records the path and the cache mode of each call and answers it with
 * [body] under [status], keeping the original for [restoreFetch].
 */
private fun answerFetch(body: String, status: Int): Unit = js(
	"""{
	window.omnisignFetchCalls = [];
	window.omnisignOriginalFetch = window.fetch;
	window.fetch = function (path, options) {
		window.omnisignFetchCalls.push([String(path), String(options && options.cache)]);
		return Promise.resolve(new Response(body, { status: status }));
	};
}"""
)

/** The path and the cache mode of each `fetch` call since [answerFetch], as a JSON array of arrays. */
private fun recordedFetchCalls(): String = js("JSON.stringify(window.omnisignFetchCalls)")

/** Puts back the `window.fetch` that [answerFetch] replaced. */
private fun restoreFetch(): Unit = js(
	"""{
	window.fetch = window.omnisignOriginalFetch;
	delete window.omnisignFetchCalls;
	delete window.omnisignOriginalFetch;
}"""
)

/**
 * Checks in the browser that [resolveWebRuntimeConfig] reads the deployment's `web-config.json`, asking the server
 * whether a copy the browser holds is still current. Each test replaces `window.fetch`, so nothing is requested.
 */
class WebRuntimeConfigResolverTest : FunSpec({

	afterTest { restoreFetch() }

	test("reads the server's URL from web-config.json, never from a copy the browser has not checked") {
		answerFetch("""{"serverUrl":"https://api.example.org"}""", status = 200)

		resolveWebRuntimeConfig("https://built-in.example.org").url shouldBe "https://api.example.org"

		recordedFetchCalls() shouldBe """[["web-config.json","no-cache"]]"""
	}

	test("falls back to the URL set at build time when the host has no web-config.json") {
		answerFetch("not found", status = 404)

		resolveWebRuntimeConfig("https://built-in.example.org").url shouldBe "https://built-in.example.org"
	}
})
