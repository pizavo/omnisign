package cz.pizavo.omnisign.ui.platform

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.jetbrains.JBR
import com.jetbrains.WindowDecorations
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verifyOrder
import org.slf4j.LoggerFactory
import java.awt.Frame

/**
 * Verifies [installJbrTitleBar] against a stand-in for the JetBrains Runtime and the window, so that no spec needs
 * JBR or shows a window: it installs a title bar of the height it is given on the window and returns it, and where
 * the runtime offers no window decorations or refuses the title bar it returns `null` and says why in the debug log.
 */
class InstallJbrTitleBarTest : FunSpec({

	val window = mockk<Frame>()

	beforeTest { mockkStatic(JBR::class) }

	afterTest { unmockkStatic(JBR::class) }

	/**
	 * Runs [block] with the installer's logger at DEBUG and returns the messages it logged meanwhile.
	 */
	fun debugDuring(block: () -> Unit): List<String> {
		val logger = LoggerFactory.getLogger("cz.pizavo.omnisign.ui.platform.InstallJbrTitleBar") as Logger
		val level = logger.level
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logger.addAppender(it)
		}
		logger.level = Level.DEBUG
		try {
			block()
		} finally {
			logger.level = level
			logger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.map { it.formattedMessage }
	}

	test("installs a title bar of the given height on the window and returns it") {
		val titleBar = mockk<WindowDecorations.CustomTitleBar>(relaxed = true)
		val decorations = mockk<WindowDecorations>()
		every { JBR.getWindowDecorations() } returns decorations
		every { decorations.createCustomTitleBar() } returns titleBar
		justRun { decorations.setCustomTitleBar(any<Frame>(), any()) }

		installJbrTitleBar(window, 40f) shouldBeSameInstanceAs titleBar

		verifyOrder {
			titleBar.height = 40f
			decorations.setCustomTitleBar(window, titleBar)
		}
	}

	test("returns null where the runtime offers no window decorations, and logs it") {
		every { JBR.getWindowDecorations() } returns null

		debugDuring { installJbrTitleBar(window, 40f).shouldBeNull() } shouldContainExactly
			listOf("JBR WindowDecorations not available on this platform")
	}

	test("returns null where the runtime refuses the title bar, and logs it") {
		val decorations = mockk<WindowDecorations>()
		every { JBR.getWindowDecorations() } returns decorations
		every { decorations.createCustomTitleBar() } returns mockk(relaxed = true)
		every { decorations.setCustomTitleBar(any<Frame>(), any()) } throws UnsupportedOperationException("refused")

		debugDuring { installJbrTitleBar(window, 40f).shouldBeNull() } shouldContainExactly
			listOf("JBR CustomTitleBar installation failed")
	}
})
