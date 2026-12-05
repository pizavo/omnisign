package cz.pizavo.omnisign.domain.model.config

/**
 * The characters a renewal glob reads as wildcards: `*`, `?`, `[` and `{`.
 */
private const val RENEWAL_GLOB_WILDCARDS = "*?[{"

/**
 * [path] written as a renewal glob ([RenewalJob.globs]) that names that path and nothing else.
 *
 * A file or folder name may hold a character that a glob reads as a wildcard, such as the `[` of
 * `Faktura [2024-01].pdf`, which would turn the path into a pattern: one that selects other names, or
 * one the platform cannot parse at all. Each such character (`*`, `?`, `[` and `{`) is therefore put
 * in a class of its own, as `[[]`, which matches that character alone. `]` and `}` stay as they are,
 * as a glob reads them as plain characters outside a class or a group. A run takes a glob whose only
 * wildcards are these classes as the one path it names ([renewalGlobLiteralPath]), as it takes a
 * glob with no wildcard at all.
 */
fun literalRenewalGlob(path: String): String = buildString(path.length) {
	for (char in path) {
		if (char in RENEWAL_GLOB_WILDCARDS) append('[').append(char).append(']') else append(char)
	}
}

/**
 * The index in [glob] of its first wildcard, passing over the one-character classes [literalRenewalGlob] writes, as
 * they stand for a character of a path; `-1` when [glob] has no other wildcard, so that it names a single path.
 */
fun firstRenewalGlobWildcard(glob: String): Int {
	var index = 0
	while (index < glob.length) {
		when {
			isLiteralClassAt(glob, index) -> index += 3
			glob[index] in RENEWAL_GLOB_WILDCARDS -> return index
			else -> index++
		}
	}
	return -1
}

/**
 * The path [text] names, where [text] is a renewal glob with no wildcard but the one-character classes
 * [literalRenewalGlob] writes, or the part of a glob before its first other wildcard ([firstRenewalGlobWildcard]):
 * [text] with each of those classes read back as the character it matches.
 */
fun renewalGlobLiteralPath(text: String): String = buildString(text.length) {
	var index = 0
	while (index < text.length) {
		if (isLiteralClassAt(text, index)) {
			append(text[index + 1])
			index += 3
		} else {
			append(text[index])
			index++
		}
	}
}

/**
 * Whether one of the classes [literalRenewalGlob] writes, such as `[[]`, starts in [text] at [index].
 */
private fun isLiteralClassAt(text: String, index: Int): Boolean =
	text[index] == '[' && index + 2 < text.length &&
		text[index + 1] in RENEWAL_GLOB_WILDCARDS && text[index + 2] == ']'
