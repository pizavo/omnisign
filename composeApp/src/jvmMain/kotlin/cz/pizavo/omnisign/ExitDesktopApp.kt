package cz.pizavo.omnisign

import io.github.oshai.kotlinlogging.KotlinLogging

/** Logger of the desktop app's last step as it exits. */
private val logger = KotlinLogging.logger {}

/**
 * End the desktop app once its window has closed: stop Koin, which closes the `Pkcs11SessionCache` the JVM Koin
 * module holds and so logs out every PKCS#11 token the app still holds unlocked, and then end the process with
 * status 0, as Compose's `application` would, so that threads a library leaves running cannot keep it alive.
 *
 * The cache gives a token that is slow to answer, or was unplugged, a few seconds to log out, so that it cannot
 * hold the exit up. A stop that fails, with an exception or a JVM [Error], is logged, and the process ends all the
 * same.
 *
 * @param stopKoin Stops Koin; Koin's own `stopKoin` by default.
 * @param exitProcess Ends the process with the status it is given; Kotlin's `exitProcess` by default.
 */
internal fun exitDesktopApp(
	stopKoin: () -> Unit = { org.koin.core.context.stopKoin() },
	exitProcess: (Int) -> Unit = { kotlin.system.exitProcess(it) },
) {
	try {
		stopKoin()
	} catch (e: Throwable) {
		logger.warn(e) { "Stopping Koin as the app exits failed — unlocked PKCS#11 tokens may stay logged in" }
	}
	exitProcess(0)
}
