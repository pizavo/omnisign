package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.validation.ReportExportFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.Locale

/**
 * Verifies that the validation report's export menu names each [ReportExportFormat] and says what it holds in the
 * UI language, English, Czech or Slovak, through [exportFormatLabel] and [exportFormatDescription].
 */
@OptIn(ExperimentalTestApi::class)
class ExportFormatTextTest : FunSpec({

	/**
	 * Each format with its name and description as the export menu shows them under the language [tag], with the
	 * JVM's default locale, which the desktop's [LocalAppLocale] sets, restored afterwards.
	 */
	fun textsIn(tag: String): Map<ReportExportFormat, Pair<String, String>> {
		val locale = Locale.getDefault()
		var resolved = emptyMap<ReportExportFormat, Pair<String, String>>()
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) {
						resolved = ReportExportFormat.entries.associateWith {
							exportFormatLabel(it) to exportFormatDescription(it)
						}
					}
				}
				waitUntil { resolved.isNotEmpty() }
			}
		} finally {
			Locale.setDefault(locale)
		}
		return resolved
	}

	test("the menu names and describes every format in English") {
		textsIn("en") shouldBe mapOf(
			ReportExportFormat.TXT to ("Plain Text" to
				"Human-readable summary with signature details, timestamps, and warnings."),
			ReportExportFormat.JSON to ("JSON" to
				"Machine-readable JSON with signatures, certificates, timestamps, and a summary."),
			ReportExportFormat.XML_DETAILED to ("XML — Detailed Report" to
				"ETSI EN 319 102-1 detailed report with per-check building-block results."),
			ReportExportFormat.XML_SIMPLE to ("XML — Simple Report" to
				"DSS simple report — concise per-signature summary in XML."),
			ReportExportFormat.XML_DIAGNOSTIC to ("XML — Diagnostic Data" to
				"Full low-level cryptographic evidence (certificates, revocation data, timestamps)."),
			ReportExportFormat.XML_ETSI to ("XML — ETSI Validation Report" to
				"ETSI TS 119 102-2 SVR — standardised interoperable validation report."),
		)
	}

	test("the menu names and describes every format in Czech") {
		textsIn("cs") shouldBe mapOf(
			ReportExportFormat.TXT to ("Prostý text" to
				"Čitelný souhrn s podrobnostmi o podpisech, časovými razítky a varováními."),
			ReportExportFormat.JSON to ("JSON" to
				"Strojově čitelný JSON s podpisy, certifikáty, časovými razítky a souhrnem."),
			ReportExportFormat.XML_DETAILED to ("XML – podrobný protokol" to
				"Podrobný protokol podle ETSI EN 319 102-1 s výsledky jednotlivých kontrol stavebních bloků."),
			ReportExportFormat.XML_SIMPLE to ("XML – jednoduchý protokol" to
				"Jednoduchý protokol DSS – stručný souhrn každého podpisu v XML."),
			ReportExportFormat.XML_DIAGNOSTIC to ("XML – diagnostická data" to
				"Úplné nízkoúrovňové kryptografické důkazy (certifikáty, data o zneplatnění, časová razítka)."),
			ReportExportFormat.XML_ETSI to ("XML – protokol ETSI o ověření platnosti" to
				"ETSI TS 119 102-2 SVR – standardizovaný interoperabilní protokol o ověření platnosti."),
		)
	}

	test("the menu names and describes every format in Slovak") {
		textsIn("sk") shouldBe mapOf(
			ReportExportFormat.TXT to ("Obyčajný text" to
				"Čitateľný súhrn s podrobnosťami o podpisoch, časovými pečiatkami a upozorneniami."),
			ReportExportFormat.JSON to ("JSON" to
				"Strojovo čitateľný JSON s podpismi, certifikátmi, časovými pečiatkami a súhrnom."),
			ReportExportFormat.XML_DETAILED to ("XML – podrobná správa" to
				"Podrobná správa podľa ETSI EN 319 102-1 s výsledkami jednotlivých kontrol stavebných blokov."),
			ReportExportFormat.XML_SIMPLE to ("XML – jednoduchá správa" to
				"Jednoduchá správa DSS – stručný súhrn každého podpisu v XML."),
			ReportExportFormat.XML_DIAGNOSTIC to ("XML – diagnostické údaje" to
				"Úplné nízkoúrovňové kryptografické dôkazy (certifikáty, údaje o zrušení, časové pečiatky)."),
			ReportExportFormat.XML_ETSI to ("XML – validačná správa ETSI" to
				"ETSI TS 119 102-2 SVR – štandardizovaná interoperabilná validačná správa."),
		)
	}
})
