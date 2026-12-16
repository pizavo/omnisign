package cz.pizavo.omnisign.ui.platform

import com.jetbrains.JBR
import com.jetbrains.WindowDecorations
import io.github.oshai.kotlinlogging.KotlinLogging
import java.awt.Frame

private val logger = KotlinLogging.logger {}

/**
 * Creates and installs a JetBrains Runtime (JBR) [WindowDecorations.CustomTitleBar] on [window].
 *
 * Removes the native title bar while keeping the window **decorated** —
 * preserving OS-level window management such as edge snapping, shadows,
 * resize borders, and taskbar integration. After this call the top [height]
 * logical pixels of the window's client area are treated as the title bar
 * by the OS (draggable, double-click to maximize, etc.), and that area is
 * handed to Compose for custom toolbar rendering.
 *
 * On Linux, the current JBR build resolved by the Gradle Foojay toolchain
 * does not support [WindowDecorations] (`getWindowDecorations()` returns
 * `null`), so this returns `null` and the caller falls back to
 * [LinuxWindowControls] and [com.jetbrains.WindowMove]-based drag.
 *
 * @param window The AWT frame to customize.
 * @param height Title bar height in AWT logical pixels, which equal dp on
 *   Compose Desktop; JBR scales it to the display, so the caller passes the
 *   toolbar's height in dp unchanged at any display scale.
 * @return The installed [WindowDecorations.CustomTitleBar], or `null` when
 *   JBR does not support [WindowDecorations] on the current platform or
 *   the installation fails.
 */
internal fun installJbrTitleBar(window: Frame, height: Float): WindowDecorations.CustomTitleBar? = try {
    val decorations = JBR.getWindowDecorations()
    if (decorations == null) {
        logger.debug { "JBR WindowDecorations not available on this platform" }
        null
    } else {
        val titleBar = decorations.createCustomTitleBar()
        titleBar.height = height
        decorations.setCustomTitleBar(window, titleBar)
        titleBar
    }
} catch (e: Throwable) {
    logger.debug(e) { "JBR CustomTitleBar installation failed" }
    null
}
