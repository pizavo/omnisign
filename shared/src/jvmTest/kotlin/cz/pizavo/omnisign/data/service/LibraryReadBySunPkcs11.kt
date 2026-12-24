package cz.pizavo.omnisign.data.service

import java.lang.reflect.InvocationTargetException

/**
 * The path of the library that SunPKCS#11 would load for the inline [configuration], which starts with `--`, as the
 * JDK's own parser, `sun.security.pkcs11.Config`, reads it.
 *
 * The parser reads text only: it looks for no file and loads no library, so [configuration] may name any path. It
 * refuses a path that is not absolute on the system it runs on, such as a Windows path on Linux. The path is then
 * taken from its refusal, which ends with it. The build opens the parser's package to the specs of `shared`.
 */
fun libraryReadBySunPkcs11(configuration: String): String {
	val parser = Class.forName("sun.security.pkcs11.Config")
	return try {
		val read = parser.getDeclaredConstructor(String::class.java).apply { isAccessible = true }
			.newInstance(configuration)
		parser.getDeclaredMethod("getLibrary").apply { isAccessible = true }.invoke(read) as String
	} catch (e: InvocationTargetException) {
		val refusal = e.targetException.message.orEmpty()
		if (!refusal.startsWith(NOT_ABSOLUTE)) throw e.targetException
		refusal.removePrefix(NOT_ABSOLUTE)
	}
}

/** What the parser's refusal of a path that is not absolute says before that path. */
private const val NOT_ABSOLUTE = "Absolute path required for library value: "
