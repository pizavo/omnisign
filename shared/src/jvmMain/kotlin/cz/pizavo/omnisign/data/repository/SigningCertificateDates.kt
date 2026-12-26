package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.InstantFormatter
import kotlinx.datetime.TimeZone
import kotlin.time.Instant

/**
 * The error that refuses to sign at [now] with the certificate of [holder], which is valid from [validFrom] to
 * [validTo], or `null` when it is valid then or has expired and [validation] lets an expired certificate sign.
 *
 * DSS refuses the same certificates, but only once the token is open and its PIN entered, and without a word about the
 * setting that allows them. No setting allows a certificate whose time has not come yet.
 */
internal fun certificateDateError(
	holder: String,
	validFrom: Instant,
	validTo: Instant,
	validation: ValidationConfig,
	now: Instant,
): SigningError? = when {
	now < validFrom -> SigningError.certificateNotYetValid(holder, validFrom.shown())
	now > validTo && validation.allowExpiredCertificate != true ->
		SigningError.certificateExpired(holder, validTo.shown())

	else -> null
}

/** This time as the message gives it: as an ISO 8601 date and time with the offset of the computer that signs. */
private fun Instant.shown(): String =
	InstantFormatter.formatDateTime(this, TimeZone.currentSystemDefault(), DateFormat.ISO_8601)
