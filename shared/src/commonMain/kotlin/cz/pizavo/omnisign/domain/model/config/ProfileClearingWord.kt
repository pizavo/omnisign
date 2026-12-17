package cz.pizavo.omnisign.domain.model.config

/**
 * The word that stands for no profile: `config profile use none` clears the active profile instead of
 * activating a profile of that name.
 */
const val PROFILE_CLEARING_WORD: String = "none"

/**
 * Whether [name] is [PROFILE_CLEARING_WORD] in any case, as `config profile use` reads it, so that a profile
 * of that name could never be activated there. No new profile may take such a name, while one saved under
 * it before keeps working wherever it is named otherwise, as with `--profile`.
 */
fun isProfileClearingWord(name: String): Boolean = name.lowercase() == PROFILE_CLEARING_WORD
