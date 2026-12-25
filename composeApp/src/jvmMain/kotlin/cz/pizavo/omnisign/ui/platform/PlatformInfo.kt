package cz.pizavo.omnisign.ui.platform

/**
 * JVM implementation — returns `true` when the host OS is Linux (or another
 * non-Windows, non-macOS system).
 */
actual fun isLinuxPlatform(): Boolean = isLinuxName(System.getProperty("os.name"))

/**
 * Whether [osName], the `os.name` of a JVM, is that of Linux or another system that is neither Windows
 * nor macOS.
 */
internal fun isLinuxName(osName: String): Boolean =
	osName.lowercase().let { !it.contains("win") && !it.contains("mac") }

/**
 * JVM implementation — the desktop target is never the web platform.
 */
actual fun isWebPlatform(): Boolean = false

/**
 * JVM implementation — returns `true` when the host OS is Windows.
 */
actual fun isWindowsPlatform(): Boolean = System.getProperty("os.name").lowercase().contains("win")

