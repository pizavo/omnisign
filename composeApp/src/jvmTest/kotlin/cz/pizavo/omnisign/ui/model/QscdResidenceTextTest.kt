package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.validation.SignatureTrustTier
import cz.pizavo.omnisign.domain.model.validation.qscdResidenceInfo
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.Locale

/**
 * Verifies that the signature panel's confirmation that the private key resides in a QSCD reads, in English,
 * Czech and Slovak, as the positive counterpart of DSS's warning that it does not at (best) signing time, and
 * claims nothing about the certificate's issuance time, which DSS does not ask of the tier.
 */
@OptIn(ExperimentalTestApi::class)
class QscdResidenceTextTest : FunSpec({

	/**
	 * The confirmation of the [SignatureTrustTier.QUALIFIED_QSCD] tier as the app shows it under the language
	 * [tag], with the JVM's default locale, which the desktop's [LocalAppLocale] sets, restored afterwards.
	 */
	fun residenceIn(tag: String): String {
		val locale = Locale.getDefault()
		var resolved = ""
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) {
						resolved = SignatureTrustTier.QUALIFIED_QSCD.qscdResidenceInfo()!!.localized()
					}
				}
				waitUntil { resolved.isNotEmpty() }
			}
		} finally {
			Locale.setDefault(locale)
		}
		return resolved
	}

	test("English names the best-signature time alone") {
		residenceIn("en") shouldBe "The private key resides in a QSCD at (best) signing time."
	}

	test("Czech names the best-signature time alone") {
		residenceIn("cs") shouldBe "Soukromý klíč se nachází v QSCD v (nejlepším) čase podpisu."
	}

	test("Slovak names the best-signature time alone") {
		residenceIn("sk") shouldBe "Súkromný kľúč sa nachádza v QSCD v (najlepšom) čase podpisu."
	}
})
