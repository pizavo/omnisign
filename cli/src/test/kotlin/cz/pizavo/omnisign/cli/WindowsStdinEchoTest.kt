package cz.pizavo.omnisign.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies that [WindowsStdinEcho] clears only `ENABLE_ECHO_INPUT` in the console mode of stdin and puts back the mode
 * it had, and leaves stdin that is not a console alone.
 *
 * The last test calls the Win32 functions themselves on Windows, where the test JVM's stdin is not a console. It sets
 * a mode only once Windows has reported that stdin has none, so it cannot change a console that runs the tests.
 */
class WindowsStdinEchoTest : FunSpec({

	val windows = System.getProperty("os.name").startsWith("Windows")

	test("only ENABLE_ECHO_INPUT is cleared, and the mode the console had is put back") {
		val writes = mutableListOf<Int>()
		val echo = WindowsStdinEcho(readMode = { 0x01F7 }, writeMode = { mode -> writes.add(mode) })
		val restore = echo.turnOff().shouldNotBeNull()
		writes shouldContainExactly listOf(0x01F3)
		restore.close()
		writes shouldContainExactly listOf(0x01F3, 0x01F7)
	}

	test("where stdin is not a console, no mode is set") {
		val writes = mutableListOf<Int>()
		WindowsStdinEcho(readMode = { null }, writeMode = { mode -> writes.add(mode) }).turnOff().shouldBeNull()
		writes.shouldBeEmpty()
	}

	test("where the console's mode cannot be set, there is no echo to turn back on") {
		WindowsStdinEcho(readMode = { 0x01F7 }, writeMode = { false }).turnOff().shouldBeNull()
	}

	test("by default Windows reports no console mode for the test JVM's stdin, and sets none").config(
		enabledIf = { windows },
	) {
		val echo = WindowsStdinEcho()
		echo.readMode().shouldBeNull()
		echo.writeMode(0) shouldBe false
		echo.turnOff().shouldBeNull()
	}
})
