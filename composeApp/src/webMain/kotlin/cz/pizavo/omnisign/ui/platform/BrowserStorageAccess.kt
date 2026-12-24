package cz.pizavo.omnisign.ui.platform

/**
 * [access] run against the browser's `localStorage` or `sessionStorage`, or [fallback] when it throws, so that a
 * browser that refuses the site its storage never stops the app. A browser refuses it with a `DOMException`: a
 * `SecurityError` on any access when it is set to block the data of sites, and a `QuotaExceededError` on a write it has
 * no room for. That reaches Kotlin as a `JsException`, a [Throwable] but no [Exception], so every [Throwable] is
 * caught; [access] cannot suspend, so no cancellation is caught with it.
 *
 * @param fallback What to answer when [access] throws.
 * @param access What to read from the storage or write to it.
 * @return What [access] answered, or [fallback].
 */
internal fun <T> withBrowserStorage(fallback: T, access: () -> T): T = try {
	access()
} catch (_: Throwable) {
	fallback
}
