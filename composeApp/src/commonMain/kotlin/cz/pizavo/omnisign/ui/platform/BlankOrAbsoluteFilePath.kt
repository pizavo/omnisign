package cz.pizavo.omnisign.ui.platform

import cz.pizavo.omnisign.domain.model.config.literalRenewalGlob

/**
 * Whether [text], as typed into a field for an optional file, can be saved: blank, for no file, or once
 * trimmed a path that is absolute on this platform. The path is judged by [isAbsoluteGlob] as
 * [literalRenewalGlob] writes it, so that a `[`, `{`, `*` or `?` in a name stands for itself. A log file
 * that a scheduled run writes must be absolute, as the run does not start in a folder the user chooses.
 */
fun isBlankOrAbsoluteFilePath(text: String): Boolean =
	text.isBlank() || isAbsoluteGlob(literalRenewalGlob(text.trim()))
