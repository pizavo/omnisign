package cz.pizavo.omnisign.cli

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

/** The `nStdHandle` that makes `GetStdHandle` return the handle of stdin. */
private const val STD_INPUT_HANDLE = -10

/** The flag of a console's input mode that makes the console echo what is typed. */
private const val ENABLE_ECHO_INPUT = 0x0004

/**
 * [StdinEcho] for Windows, which clears `ENABLE_ECHO_INPUT` in the console mode of stdin and leaves line editing and
 * Ctrl+C as they are.
 *
 * @property readMode Reads the console mode of stdin, or returns `null` where stdin is not a console.
 * @property writeMode Sets the console mode of stdin, and returns whether it could.
 */
internal class WindowsStdinEcho(
	internal val readMode: () -> Int? = ::stdinConsoleMode,
	internal val writeMode: (Int) -> Boolean = ::setStdinConsoleMode,
) : StdinEcho {

	/**
	 * Clear `ENABLE_ECHO_INPUT` where stdin is a console.
	 *
	 * @return What puts back the mode that the console had, or `null` where stdin is not a console or its mode cannot
	 * be set.
	 */
	override fun turnOff(): AutoCloseable? {
		val original = readMode() ?: return null
		if (!writeMode(original and ENABLE_ECHO_INPUT.inv())) return null
		return AutoCloseable { writeMode(original) }
	}
}

/** `HANDLE GetStdHandle(DWORD nStdHandle)` from `kernel32.dll`. */
private val getStdHandle by lazy {
	kernel32Function("GetStdHandle", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
}

/** `BOOL GetConsoleMode(HANDLE hConsoleHandle, LPDWORD lpMode)` from `kernel32.dll`. */
private val getConsoleMode by lazy {
	kernel32Function(
		"GetConsoleMode",
		FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
	)
}

/** `BOOL SetConsoleMode(HANDLE hConsoleHandle, DWORD dwMode)` from `kernel32.dll`. */
private val setConsoleMode by lazy {
	kernel32Function(
		"SetConsoleMode",
		FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
	)
}

/**
 * Look up the function [name] in `kernel32.dll` and return a handle that calls it.
 *
 * @param name The name of the function.
 * @param descriptor The function's parameters and return value.
 */
private fun kernel32Function(name: String, descriptor: FunctionDescriptor): MethodHandle {
	val function = SymbolLookup.libraryLookup("kernel32", Arena.global()).find(name).orElseThrow()
	return Linker.nativeLinker().downcallHandle(function, descriptor)
}

/** Return the handle of stdin. */
private fun stdinHandle(): MemorySegment = getStdHandle.invokeExact(STD_INPUT_HANDLE) as MemorySegment

/**
 * Read the console mode of stdin.
 *
 * @return The mode, or `null` where stdin is not a console.
 */
internal fun stdinConsoleMode(): Int? {
	val mode = Arena.ofAuto().allocate(ValueLayout.JAVA_INT)
	return if (getConsoleMode.invokeExact(stdinHandle(), mode) as Int == 0) null else mode.get(ValueLayout.JAVA_INT, 0)
}

/**
 * Set the console mode of stdin to [mode].
 *
 * @return Whether it could, which it cannot where stdin is not a console.
 */
internal fun setStdinConsoleMode(mode: Int): Boolean = setConsoleMode.invokeExact(stdinHandle(), mode) as Int != 0
