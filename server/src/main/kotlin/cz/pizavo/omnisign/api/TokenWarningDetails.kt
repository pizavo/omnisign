package cz.pizavo.omnisign.api

import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning

/**
 * This result of token discovery as `GET /api/v1/certificates` answers with it: in [development] mode
 * as it is, and otherwise with warnings that say which token failed but not why.
 *
 * The reason is the message of an exception, which can name the server's files, drivers and libraries,
 * and no client can act on it. Discovery puts it into the warning's `details` and, as a
 * [LocalizableText.Literal], into its `message` too, so the first is left out and the second replaced
 * by the worded message of a token whose certificates could not be loaded. A message with a key is the
 * project's own and stays. The rule is the one `configureStatusPages` holds the errors to, whose
 * details it sends in development mode alone; [logLine] is what the server's log keeps.
 */
internal fun CertificateDiscoveryResult.shownToClients(development: Boolean): CertificateDiscoveryResult =
	if (development) this else copy(
		tokenWarnings = tokenWarnings.map { warning ->
			warning.copy(
				message = warning.message as? LocalizableText.Keyed
					?: SigningError.loadCertificatesFromTokenFailed(warning.tokenName).text,
				details = null,
			)
		},
	)

/**
 * This warning as the server's log gives it, whole and on one line: the token's name and identifier,
 * the message and, when there are any, the details. The name comes from the token and the rest from its
 * driver, so [shownInReport] writes a line break or a terminal's escape sequence in them as an escape,
 * which keeps them from starting a line that reads like one of the log's own.
 */
internal fun TokenDiscoveryWarning.logLine(): String = shownInReport(
	"The certificates of the token '$tokenName' ($tokenId) could not be listed: " +
		message.english() + details?.let { ": $it" }.orEmpty(),
)
