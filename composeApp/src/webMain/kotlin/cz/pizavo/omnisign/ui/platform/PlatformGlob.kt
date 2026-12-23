package cz.pizavo.omnisign.ui.platform

/**
 * Web stubs — the browser has no filesystem, so renewal globs are not run here. A string heuristic
 * (leading `/`, a drive letter, or a UNC prefix) keeps the shared form usable.
 */
actual fun isAbsoluteGlob(glob: String): Boolean {
	val wildcardIndex = glob.indexOfFirst { it == '*' || it == '?' || it == '[' || it == '{' }
	val root = if (wildcardIndex == -1) glob else glob.substring(0, wildcardIndex)
	return root.startsWith("/") ||
		root.startsWith("\\\\") ||
		Regex("^[A-Za-z]:[\\\\/].*").matches(root)
}

/** Always a POSIX path, as there is no file system here to take the form from. */
actual fun absoluteGlobExample(): String = "/srv/docs/**/*.pdf"

/** Always `true`: the browser cannot look for the target, so it does not warn that it is missing. */
actual fun globTargetExists(glob: String): Boolean = true

/** Always `false`: the browser cannot tell whether [glob] is an existing file, so it does not refuse it. */
actual fun globNeedsFilePattern(glob: String): Boolean = false

/** Always `true`: there is no file system here to parse [glob] with, so the check is left to the run. */
actual fun isParseableGlob(glob: String): Boolean = true

/**
 * Always `false`: the browser runs no renewal jobs, so no job's run would select a file here.
 */
actual fun renewalGlobSelects(glob: String, filePath: String): Boolean = false
