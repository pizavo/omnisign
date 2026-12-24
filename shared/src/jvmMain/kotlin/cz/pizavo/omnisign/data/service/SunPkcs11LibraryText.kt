package cz.pizavo.omnisign.data.service

/**
 * The text that names the library at [path] in an inline SunPKCS#11 configuration, to stand between the double
 * quotes of its `library` value. The JDK reads exactly [path] back from it, whatever characters the path holds.
 *
 * The JDK (`sun.security.pkcs11.Config` and `sun.security.util.PropertyExpander`) reads such a value in four steps,
 * each of which would change some paths written as they are:
 * 1. Each backslash followed by an `n`, anywhere in the configuration, becomes a line break, before anything is read
 *    as quoted. Doubling the backslashes does not help: `C:\\Program Files\\nCipher` still holds a `\n`.
 * 2. In the quoted value, a backslash starts an escape, and a double quote or a line break ends the value. A backslash,
 *    a double quote, a line feed and a carriage return are therefore written as octal escapes, such as `\134` for a
 *    backslash, which hold no `\n` for the first step to find.
 * 3. Each `${name}` becomes the value of the system property `name`, and the configuration is refused when there is
 *    none. The `$` of each `${` is therefore written as a property of its own, [DOLLAR_PROPERTY], which this function
 *    sets to `$`; the JDK does not expand the value of a property again.
 * 4. The first `/$ISA/` becomes `/`. It is therefore written twice, as `/$ISA/$ISA/`, of which one is left.
 */
internal fun sunPkcs11LibraryText(path: String): String {
	if (EXPANSION_START in path) System.setProperty(DOLLAR_PROPERTY, "$")
	return path
		.replaceFirst(ISA_FOLDER, "$ISA_FOLDER\$ISA/")
		.replace(EXPANSION_START, "$EXPANSION_START$DOLLAR_PROPERTY}{")
		.replace(Regex("[\\\\\"\n\r]")) { "\\" + it.value.single().code.toString(radix = 8).padStart(3, '0') }
}

/** What starts the name of a system property in the value of a SunPKCS#11 configuration. */
private const val EXPANSION_START = "\${"

/** The folder that SunPKCS#11 drops from the path of a library, where it occurs first. */
private const val ISA_FOLDER = "/\$ISA/"

/** The system property that stands for a `$` in the paths [sunPkcs11LibraryText] writes. */
private const val DOLLAR_PROPERTY = "omnisign.pkcs11.dollar"
