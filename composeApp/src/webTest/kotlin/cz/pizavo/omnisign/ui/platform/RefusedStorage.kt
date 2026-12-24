@file:OptIn(ExperimentalWasmJsInterop::class)

package cz.pizavo.omnisign.ui.platform

import kotlin.js.ExperimentalWasmJsInterop

/**
 * Run [block] while every read of `window.localStorage` throws the `SecurityError` a browser throws when it is set to
 * block the data of sites, and let the page reach its storage again afterwards.
 *
 * @param block What to run while the storage is refused.
 * @return What [block] answered.
 */
internal fun <T> withLocalStorageRefused(block: () -> T): T = withStorageRefused("localStorage", block)

/**
 * Run [block] while every write to a `Storage` throws the `QuotaExceededError` a browser throws when it has no room
 * for it, and let the page write again afterwards.
 *
 * @param block What to run while writes are refused.
 * @return What [block] answered.
 */
internal fun <T> withStorageWritesRefused(block: () -> T): T =
	withStorageCallsRefused("setItem", "QuotaExceededError", block)

/**
 * Run [block] while every read of the window's property [storage] throws a `SecurityError`, and let the page reach it
 * again afterwards.
 *
 * @param storage `localStorage` or `sessionStorage`.
 * @param block What to run while the storage is refused.
 * @return What [block] answered.
 */
internal inline fun <T> withStorageRefused(storage: String, block: () -> T): T {
	refuseStorage(storage)
	try {
		return block()
	} finally {
		allowStorage(storage)
	}
}

/**
 * Run [block] while every call of [function] on a `Storage` throws a `DOMException` named [error], and let the page
 * call it again afterwards.
 *
 * @param function `getItem`, `setItem` or `removeItem`.
 * @param error Name of the exception a call throws.
 * @param block What to run while the calls are refused.
 * @return What [block] answered.
 */
internal inline fun <T> withStorageCallsRefused(function: String, error: String, block: () -> T): T {
	refuseStorageCalls(function, error)
	try {
		return block()
	} finally {
		allowStorageCalls(function)
	}
}

/**
 * Make every read of the window's property [storage] throw a `SecurityError`, keeping the property the page reached
 * its storage through, if the window held one of its own, for [allowStorage] to put back.
 */
internal fun refuseStorage(storage: String): Unit = js(
	"""{
	globalThis['omnisign_' + storage] = Object.getOwnPropertyDescriptor(window, storage);
	Object.defineProperty(window, storage, {
		configurable: true,
		get() { throw new DOMException('The operation is insecure.', 'SecurityError'); },
	});
}"""
)

/**
 * Let the page reach its [storage] again, as it did before [refuseStorage].
 */
internal fun allowStorage(storage: String): Unit = js(
	"""{
	const own = globalThis['omnisign_' + storage];
	delete globalThis['omnisign_' + storage];
	if (own) Object.defineProperty(window, storage, own); else delete window[storage];
}"""
)

/**
 * Make every call of [name] on a `Storage` throw a `DOMException` named [error], keeping the function for
 * [allowStorageCalls] to put back.
 */
internal fun refuseStorageCalls(name: String, error: String): Unit = js(
	"""{
	globalThis['omnisign_' + name] = Storage.prototype[name];
	Storage.prototype[name] = function () { throw new DOMException('The storage refuses the call.', error); };
}"""
)

/**
 * Let the page call [name] on a `Storage` again, as it did before [refuseStorageCalls].
 */
internal fun allowStorageCalls(name: String): Unit = js(
	"""{
	Storage.prototype[name] = globalThis['omnisign_' + name];
	delete globalThis['omnisign_' + name];
}"""
)
