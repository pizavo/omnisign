package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.error.LocalizableError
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
 * timestamp server, the options that configure one; for a hash algorithm, of the signature or of a timestamp
 * request, or a signing key whose expiration date has passed under a FAIL level, the option that extends it alone
 * and those that lower the level for every algorithm; for a signing certificate that has expired, the option that
 * signs with it all the same; for a certificate alias that is missing or matches no certificate, the commands that
 * list the aliases; and for a new profile named `none`, why the name is refused and how an import takes another.
 */
fun OperationError.cliHint(): String? = when {
	this is SigningError.TimestampError && messageKey == MessageKey.SIGNING_TSA_REQUIRED ->
		"Use 'omnisign config set --timestamp-url <url>' or supply '--timestamp-url' for this operation."

	this is SigningError.ExpiredAlgorithm || this is SigningError.ExpiredKey ||
		messageKey == MessageKey.TIMESTAMP_ALGORITHM_EXPIRED ->
		"To go on with this algorithm alone, give it a later date with --algo-expiry-override, such as " +
			"RIPEMD160=2030-12-31 or RSA:1900=2030-12-31, in 'omnisign config set' or 'omnisign config profile " +
			"edit'. --algo-expiration-level WARN there, or --algo-expiration-level-after-update WARN for one that " +
			"has expired since the validation policy was issued, accepts every expired algorithm."

	this is SigningError.ExpiredCertificate ->
		"Add --allow-expired-certificate to sign with this certificate all the same. Such a signature fails " +
			"validation."

	messageKey == MessageKey.SIGNING_KEYSTORE_CERT_REQUIRED ->
		"Run 'omnisign certificates list --keystore <file>' to see the aliases of its certificates, and pass " +
			"one with --certificate."

	messageKey == MessageKey.SIGNING_NO_CERT_FOUND_FOR_ALIAS ->
		"Run 'omnisign certificates list' to see the aliases of the certificates on your tokens, or " +
			"'omnisign certificates list --keystore <file>' for those of a PKCS#12 file."

	messageKey == MessageKey.CONFIG_PROFILE_NAME_RESERVED ->
		"'omnisign config profile use none' clears the active profile, so it could never activate a profile " +
			"of that name. Choose another name; 'omnisign config profile import' takes one with --name."

	else -> null
}

/** The key of this error's message, or `null` for an error whose message is not a keyed text. */
private val OperationError.messageKey: MessageKey?
	get() = ((this as? LocalizableError)?.text as? LocalizableText.Keyed)?.key
