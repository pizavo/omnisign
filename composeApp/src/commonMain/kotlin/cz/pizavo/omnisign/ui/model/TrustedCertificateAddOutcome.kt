package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.ui.toast.ToastText
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.certdetails_trust_failed
import omnisign.composeapp.generated.resources.certdetails_trust_success
import omnisign.composeapp.generated.resources.certdetails_trust_widened
import omnisign.composeapp.generated.resources.profile_certadd_already_trusted
import omnisign.composeapp.generated.resources.settings_certadd_already_trusted

/**
 * What adding a certificate to the trust store from the certificate-details dialog did; see
 * [cz.pizavo.omnisign.ui.layout.TrustedCertificateAdder].
 */
sealed interface TrustedCertificateAddOutcome {
	/** The certificate was not trusted where it was added and now is, in the role asked for. */
	data object Added : TrustedCertificateAddOutcome

	/**
	 * The certificate was trusted for [previous], the other role, where it was added, and is now
	 * trusted there as [TrustedCertificateType.ANY], keeping both roles.
	 *
	 * @property previous The role the certificate was trusted for before.
	 */
	data class Widened(val previous: TrustedCertificateType) : TrustedCertificateAddOutcome

	/**
	 * Nothing was written, for [reason]: the certificate is already trusted in the role asked for, or
	 * the trust store failed.
	 *
	 * @property reason Why the certificate was not added.
	 */
	data class NotAdded(val reason: TrustedCertAddError) : TrustedCertificateAddOutcome
}

/**
 * The toast that reports this outcome. A trust store failure is reported with its English message, as
 * the toast takes only text it can show as it is.
 */
fun TrustedCertificateAddOutcome.toToastText(): ToastText = when (this) {
	TrustedCertificateAddOutcome.Added -> ToastText.Resource(Res.string.certdetails_trust_success)
	is TrustedCertificateAddOutcome.Widened ->
		ToastText.Resource(Res.string.certdetails_trust_widened, listOf(previous.name))
	is TrustedCertificateAddOutcome.NotAdded -> when (reason) {
		TrustedCertAddError.AlreadyTrusted -> ToastText.Resource(Res.string.settings_certadd_already_trusted)
		TrustedCertAddError.AlreadyTrustedInProfile -> ToastText.Resource(Res.string.profile_certadd_already_trusted)
		is TrustedCertAddError.Domain ->
			ToastText.Resource(Res.string.certdetails_trust_failed, listOf(reason.text.english()))
	}
}
