package cz.pizavo.omnisign.ui.model

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.ui.toast.ToastText
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.certdetails_trust_failed
import omnisign.composeapp.generated.resources.certdetails_trust_success
import omnisign.composeapp.generated.resources.certdetails_trust_widened
import omnisign.composeapp.generated.resources.profile_certadd_already_trusted
import omnisign.composeapp.generated.resources.settings_certadd_already_trusted

/**
 * Unit tests for [toToastText]: each outcome of adding a certificate from the certificate-details dialog is reported
 * with a toast of its own, so a certificate already trusted is never reported as added, and a trust store failure with
 * its message still to translate.
 */
class TrustedCertificateAddOutcomeTest : FunSpec({

	test("each outcome is reported with its own toast") {
		TrustedCertificateAddOutcome.Added.toToastText() shouldBe
			ToastText.Resource(Res.string.certdetails_trust_success)
		TrustedCertificateAddOutcome.Widened(TrustedCertificateType.TSA).toToastText() shouldBe
			ToastText.Resource(Res.string.certdetails_trust_widened, listOf("TSA"))
		TrustedCertificateAddOutcome.NotAdded(TrustedCertAddError.AlreadyTrusted).toToastText() shouldBe
			ToastText.Resource(Res.string.settings_certadd_already_trusted)
		TrustedCertificateAddOutcome.NotAdded(TrustedCertAddError.AlreadyTrustedInProfile).toToastText() shouldBe
			ToastText.Resource(Res.string.profile_certadd_already_trusted)
		val failure = LocalizableText.of(MessageKey.TRUSTSTORE_STORE_FAILED)
		TrustedCertificateAddOutcome.NotAdded(TrustedCertAddError.Domain(failure)).toToastText() shouldBe
			ToastText.Resource(Res.string.certdetails_trust_failed, listOf(failure))
	}
})
