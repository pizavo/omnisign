package cz.pizavo.omnisign.ui.model

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.ConfigLayer
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.Locale

/**
 * Verifies that the desktop and web apps word the errors about an algorithm the configuration disables, about a
 * signature level that needs a timestamp, and about a trusted list that could not be compiled or written, in Czech and
 * Slovak, with the names of the configuration layers in the form the sentence needs, and in English as the CLI and the
 * server do.
 */
@OptIn(ExperimentalTestApi::class)
class ConfigurationErrorTextTest : FunSpec({

	val selectedInProfile = ConfigurationError.hashSelectedButDisabled(
		"SHA384", ConfigLayer.PROFILE, listOf(ConfigLayer.GLOBAL, ConfigLayer.PROFILE),
	).text
	val selectedInOperation = ConfigurationError.encryptionSelectedButDisabled(
		"ECDSA", ConfigLayer.OPERATION, ConfigLayer.entries,
	).text
	val texts = listOf(
		ConfigurationError.hashDisabled("SHA512").text,
		ConfigurationError.encryptionDisabled("ECDSA").text,
		ConfigurationError.timestampHashDisabled("SHA384").text,
		SigningError.levelNeedsTimestamp("PADES_BASELINE_LT").text,
		selectedInProfile,
		selectedInOperation,
		ConfigurationError.trustedListCompileFailed("Corp", "absent.der").text,
		ConfigurationError.trustedListWriteFailed("Corp", "/srv/corp.xml", "Read-only file system").text,
	)

	/** Do [block] and restore the JVM's default locale, which the desktop's [LocalAppLocale] sets, afterwards. */
	suspend fun restoringLocale(block: suspend () -> Unit) {
		val locale = Locale.getDefault()
		try {
			block()
		} finally {
			Locale.setDefault(locale)
		}
	}

	/** Resolve each of [resolved] as the app does under the language [tag]. */
	fun localizedIn(tag: String, resolved: List<LocalizableText>): List<String> {
		var shown = emptyList<String>()
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalAppLocale provides tag) {
					shown = resolved.map { it.localized() }
				}
			}
			waitUntil { shown.isNotEmpty() }
		}
		return shown
	}

	test("each error has its Czech text") {
		restoringLocale {
			localizedIn("cs", texts) shouldBe listOf(
				"Hašovací algoritmus SHA512 je v konfiguraci zakázán",
				"Šifrovací algoritmus ECDSA je v konfiguraci zakázán",
				"Hašovací algoritmus časového razítka SHA384 je v konfiguraci zakázán",
				"Podpis na úrovni PADES_BASELINE_LT obsahuje časové razítko podle RFC 3161, takže bez razítka jej " +
					"nelze vytvořit. Chcete-li časové razítko vynechat, podepište na úrovni PADES_BASELINE_B.",
				"Hašovací algoritmus SHA384 je vybrán v profilu, ale zakázán v globálním nastavení a v profilu",
				"Šifrovací algoritmus ECDSA je vybrán v nastavení této operace, ale zakázán v globálním nastavení " +
					"a v profilu a v nastavení této operace",
				"Důvěryhodný seznam 'Corp' se nepodařilo sestavit: absent.der",
				"Důvěryhodný seznam 'Corp' se nepodařilo zapsat do souboru /srv/corp.xml: Read-only file system",
			)
		}
	}

	test("each error has its Slovak text") {
		restoringLocale {
			localizedIn("sk", texts) shouldBe listOf(
				"Hašovací algoritmus SHA512 je v konfigurácii zakázaný",
				"Šifrovací algoritmus ECDSA je v konfigurácii zakázaný",
				"Hašovací algoritmus časovej pečiatky SHA384 je v konfigurácii zakázaný",
				"Podpis na úrovni PADES_BASELINE_LT obsahuje časovú pečiatku podľa RFC 3161, takže bez pečiatky ho " +
					"nemožno vytvoriť. Ak chcete časovú pečiatku vynechať, podpíšte na úrovni PADES_BASELINE_B.",
				"Hašovací algoritmus SHA384 je vybraný v profile, ale zakázaný v globálnych nastaveniach a v profile",
				"Šifrovací algoritmus ECDSA je vybraný v nastaveniach tejto operácie, ale zakázaný v globálnych " +
					"nastaveniach a v profile a v nastaveniach tejto operácie",
				"Dôveryhodný zoznam 'Corp' sa nepodarilo zostaviť: absent.der",
				"Dôveryhodný zoznam 'Corp' sa nepodarilo zapísať do súboru /srv/corp.xml: Read-only file system",
			)
		}
	}

	test("each error has the English text of the CLI and the server") {
		restoringLocale {
			localizedIn("en", texts) shouldBe texts.map { it.english() }
		}
	}

	test("outside the composition each error reads as it does inside") {
		restoringLocale {
			listOf("en", "cs", "sk").forEach { tag ->
				val inside = localizedIn(tag, texts)
				Locale.setDefault(Locale.forLanguageTag(tag))

				renderInAppLanguage { render -> texts.map(render) } shouldBe inside
			}
		}
	}

	test("an argument that names no layer is shown as it is") {
		restoringLocale {
			val key = MessageKey.CONFIG_HASH_SELECTED_BUT_DISABLED
			val text = LocalizableText.of(key, "SHA384", "a file", "global config")

			localizedIn("cs", listOf(text)) shouldBe
				listOf("Hašovací algoritmus SHA384 je vybrán a file, ale zakázán v globálním nastavení")
		}
	}
})
