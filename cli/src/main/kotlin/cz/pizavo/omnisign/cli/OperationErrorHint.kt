package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey

/**
 * The CLI options that remedy this error, for the errors whose remedy is a setting the CLI sets
 * through an option, or `null` for every other error.
 *
 * The error's own message names no option, since the desktop app and the server show it too, so
 * [failWith] prints the hint after it: for signing at a level that carries a timestamp without a
 * timestamp server, the options that configure one, and for a hash algorithm whose expiration date
 * has passed under a FAIL level, the options that lower the level.
 */
fun OperationError.cliHint(): String? = when {
	this is SigningError.TimestampError && (text as? LocalizableText.Keyed)?.key == MessageKey.SIGNING_TSA_REQUIRED ->
		"Use 'omnisign config set --timestamp-url <url>' or supply '--timestamp-url' for this operation."

	this is SigningError.ExpiredAlgorithm ->
		"Lower the algorithm expiration level to WARN with --algo-expiration-level, or with " +
			"--algo-expiration-level-after-update for an algorithm that expires after the policy update, " +
			"in 'omnisign config set' or 'omnisign config profile edit'."

	else -> null
}
