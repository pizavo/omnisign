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
internal fun <T> withLocalStorageRefused(block: () -> T): T {
	refuseLocalStorage()
	try {
		return block()
	} finally {
		allowLocalStorage()
	}
}

/**
 * Run [block] while every write to a `Storage` throws the `QuotaExceededError` a browser throws when it has no room
 * for it, and let the page write again afterwards.
 *
 * @param block What to run while writes are refused.
 * @return What [block] answered.
 */
internal fun <T> withStorageWritesRefused(block: () -> T): T {
	refuseStorageWrites()
	try {
		return block()
	} finally {
		allowStorageWrites()
	}
}

/**
 * Make every read of `window.localStorage` throw a `SecurityError`, keeping the property the page reached its storage
 * through, if the window held one of its own, for [allowLocalStorage] to put back.
 */
private fun refuseLocalStorage(): Unit = js(
	"""{
	globalThis.omnisignLocalStorage = Object.getOwnPropertyDescriptor(window, 'localStorage');
	Object.defineProperty(window, 'localStorage', {
		configurable: true,
		get() { throw new DOMException('The operation is insecure.', 'SecurityError'); },
	});
}"""
)

/**
 * Let the page reach its storage again, as it did before [refuseLocalStorage].
 */
private fun allowLocalStorage(): Unit = js(
	"""{
	const own = globalThis.omnisignLocalStorage;
	delete globalThis.omnisignLocalStorage;
	if (own) Object.defineProperty(window, 'localStorage', own); else delete window.localStorage;
}"""
)

/**
 * Make every `Storage.setItem` throw a `QuotaExceededError`, keeping the function for [allowStorageWrites] to put
 * back.
 */
private fun refuseStorageWrites(): Unit = js(
	"""{
	globalThis.omnisignSetItem = Storage.prototype.setItem;
	Storage.prototype.setItem = function () {
		throw new DOMException('The quota has been exceeded.', 'QuotaExceededError');
	};
}"""
)

/**
 * Let the page write to its storage again, as it did before [refuseStorageWrites].
 */
private fun allowStorageWrites(): Unit = js(
	"""{
	Storage.prototype.setItem = globalThis.omnisignSetItem;
	delete globalThis.omnisignSetItem;
}"""
)
