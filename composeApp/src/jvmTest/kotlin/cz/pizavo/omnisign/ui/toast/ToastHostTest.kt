package cz.pizavo.omnisign.ui.toast

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.error.TrustStoreError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.ui.model.TrustedCertAddError
import cz.pizavo.omnisign.ui.model.TrustedCertificateAddOutcome
import cz.pizavo.omnisign.ui.model.toToastText
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.certdetails_trust_failed
import omnisign.composeapp.generated.resources.certdetails_trust_widened
import omnisign.composeapp.generated.resources.signing_rescan_detected
import java.util.Locale

/**
 * Verifies that [ToastHost] shows a toast wholly in the language of the app: the message of an error inside the toast's
 * sentence is translated with it, and any other argument is shown as it is.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ToastHostTest : FunSpec({

	/**
	 * Show [toast] in the app's language [tag] and expect it to read [expected]. The toast's own time never runs out,
	 * and the JVM's default locale, which the desktop's [LocalAppLocale] sets, is restored afterwards.
	 */
	fun shows(tag: String, toast: ToastText, expected: String) {
		val service = ToastService(CoroutineScope(StandardTestDispatcher()))
		service.show(ToastMessage(toast))
		val locale = Locale.getDefault()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) { ToastHost(service) }
				}
				waitForIdle()
				onNodeWithText(expected).assertExists()
			}
		} finally {
			Locale.setDefault(locale)
		}
	}

	test("why the trust store refused a certificate is in the language of the toast around it") {
		val failure = TrustedCertificateAddOutcome.NotAdded(
			TrustedCertAddError.Domain(TrustStoreError.storageFailed("Disk full").text)
		).toToastText()

		shows("cs", failure, "Nelze přidat: Nepodařilo se uložit důvěryhodný certifikát")
		shows("sk", failure, "Nepodarilo sa pridať: Dôveryhodný certifikát sa nepodarilo uložiť")
		shows("en", failure, "Couldn't add: Could not store the trusted certificate")
	}

	test("a text that is final already is shown as it is, beside a plain argument") {
		shows(
			"cs",
			ToastText.Resource(Res.string.certdetails_trust_failed, listOf(LocalizableText.Literal("Disk full"))),
			"Nelze přidat: Disk full",
		)
		shows(
			"cs",
			ToastText.Resource(Res.string.certdetails_trust_widened, listOf("TSA")),
			"Již důvěryhodný jako TSA; nyní důvěryhodný jako ANY.",
		)
	}

	test("the argument of a plural is translated as well, and a count is shown as it is") {
		shows(
			"cs",
			ToastText.Plural(Res.plurals.signing_rescan_detected, 2, listOf(2)),
			"Vyhledávání dokončeno – nalezeny 2 položky PKCS#11",
		)
		shows(
			"cs",
			ToastText.Plural(
				Res.plurals.signing_rescan_detected, 2, listOf(LocalizableText.of(MessageKey.REPORT_DATE_UNKNOWN)),
			),
			"Vyhledávání dokončeno – nalezeny Není známo položky PKCS#11",
		)
	}
})
