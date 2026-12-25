package cz.pizavo.omnisign.data.util

import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.ValueLayout

/** `UINT GetACP()` from `kernel32.dll`. */
private val getAnsiCodePage by lazy { kernel32Function("GetACP", FunctionDescriptor.of(ValueLayout.JAVA_INT)) }

/**
 * The code page in which Windows reads the text this process hands to a function that takes no Unicode, such as
 * `LoadLibraryA`: 1250 on a Czech or Slovak computer, 1252 on an English one, and 65001, which is UTF-8, where the
 * user has turned that on for the whole computer. To be called on Windows only.
 */
internal fun windowsAnsiCodePage(): Int = getAnsiCodePage.invokeExact() as Int
