package cz.pizavo.omnisign.domain.model.result

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey

/**
 * What an operation that was asked for a PAdES level achieved, a signature ([SigningResult]) as much as
 * an extension ([ArchivingResult]), and the rule by which every caller tells whether that is the level
 * asked for ([fallsShortOf]). DSS does not fail when it is not: it makes the best document it can.
 *
 * A caller must not present a document that falls short as one of the level asked for: the CLI writes
 * nothing and ends with status 1, and the desktop and web apps ask their user before they save.
 */
interface LevelOutcome {

	/**
	 * Warnings of the operation. When the document falls short of the level asked for, the first says so,
	 * and why ([levelShortfall]).
	 */
	val annotatedWarnings: List<AnnotatedWarning>

	/** The level reached, or `null` when it is not known. */
	val achievedLevel: SignatureLevel?

	/**
	 * The message among [annotatedWarnings] that says that the level asked for was not reached, or that the
	 * level reached is not known, and why, or `null` when there is none. [fallsShortOf] tells whether it
	 * was not, whether or not a message came along: a server older than the message sends none.
	 */
	val levelShortfall: LocalizableText?
		get() = annotatedWarnings.map { it.summary }
			.firstOrNull { (it as? LocalizableText.Keyed)?.key in SHORTFALL_KEYS }

	/** Whether the [requested] level was not reached, or may not have been, as the level is not known. */
	fun fallsShortOf(requested: SignatureLevel): Boolean = achievedLevel?.let { it < requested } ?: true

	private companion object {
		/** The messages that say that a level was not reached. */
		private val SHORTFALL_KEYS = setOf(
			MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING,
			MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED,
			MessageKey.WARNING_LEVEL_ISSUER_MISSING,
			MessageKey.WARNING_LEVEL_TIMESTAMP_MISSING,
			MessageKey.WARNING_LEVEL_UNCONFIRMED,
		)
	}
}
