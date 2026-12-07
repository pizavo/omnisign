package cz.pizavo.omnisign.cli

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.invoke.MethodHandle

/**
 * Look up the function [name] in `kernel32.dll` and return a handle that calls it.
 *
 * @param name The name of the function.
 * @param descriptor The function's parameters and return value.
 */
internal fun kernel32Function(name: String, descriptor: FunctionDescriptor): MethodHandle {
	val function = SymbolLookup.libraryLookup("kernel32", Arena.global()).find(name).orElseThrow()
	return Linker.nativeLinker().downcallHandle(function, descriptor)
}
