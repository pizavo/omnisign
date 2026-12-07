package cz.pizavo.omnisign.ui.platform

/**
 * JVM implementation — returns `true` when the host OS is Linux (or another
 * non-Windows, non-macOS system).
 */
actual fun isLinuxPlatform(): Boolean =
	System.getProperty("os.name").lowercase().let { !it.contains("win") && !it.contains("mac") }

/**
 * JVM implementation — the desktop target is never the web platform.
 */
actual fun isWebPlatform(): Boolean = false

/**
 * JVM implementation — returns `true` when the host OS is Windows.
 */
actual fun isWindowsPlatform(): Boolean = System.getProperty("os.name").lowercase().contains("win")

