package cz.pizavo.omnisign.auth

import java.text.BreakIterator

/** The most characters of a user's ID that the tables of the sessions database hold. */
const val MAX_USER_ID_LENGTH = 256

/** The most characters of a user's e-mail address that the tables of the sessions database hold. */
const val MAX_EMAIL_LENGTH = 320

/** The most characters of a user's display name that the tables of the sessions database hold. */
const val MAX_DISPLAY_NAME_LENGTH = 256

/** The most characters of an identity provider's configured name that the tables of the sessions database hold. */
const val MAX_PROVIDER_NAME_LENGTH = 64

/**
 * The characters in this text as Exposed counts them against the length of a column: Unicode code points, so an
 * emoji outside the basic plane is one and not two.
 */
internal fun String.characterCount(): Int = codePointCount(0, length)

/**
 * This display name, shortened to [MAX_DISPLAY_NAME_LENGTH] characters when it is longer.
 *
 * A name is only shown, so a part of it serves, where a sign-in would otherwise fail for want of room. The cut falls
 * between two characters as a reader sees them: neither a letter and its accent nor an emoji of several code points
 * is cut in half. Only a single such character that is longer than the limit by itself is cut inside, between two of
 * its code points.
 */
internal fun String.shortenedDisplayName(): String {
    if (characterCount() <= MAX_DISPLAY_NAME_LENGTH) return this
    val limit = offsetByCodePoints(0, MAX_DISPLAY_NAME_LENGTH)
    val characters = BreakIterator.getCharacterInstance().also { it.setText(this) }
    val end = if (characters.isBoundary(limit)) limit else characters.preceding(limit)
    return substring(0, if (end > 0) end else limit)
}

/**
 * Say which text that identifies this user is too long for the tables of the sessions database.
 *
 * Such a text is not shortened as the display name is ([shortenedDisplayName]): two users could then share one ID or
 * one address.
 *
 * @return What is too long and how long it may be, or `null` when the user's ID and address both fit.
 */
internal fun AuthenticatedPrincipal.tooLongToStore(): String? = when {
    userId.characterCount() > MAX_USER_ID_LENGTH -> "an ID of more than $MAX_USER_ID_LENGTH characters"
    email.orEmpty().characterCount() > MAX_EMAIL_LENGTH -> "an e-mail address of more than $MAX_EMAIL_LENGTH characters"
    else -> null
}
