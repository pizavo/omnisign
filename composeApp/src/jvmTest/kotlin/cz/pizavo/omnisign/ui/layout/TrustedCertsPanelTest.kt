package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.model.TrustedCertsPanelState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.err_config_load_from_server_failed
import omnisign.composeapp.generated.resources.err_truststore_operation_failed
import omnisign.composeapp.generated.resources.trustedcerts_empty
import omnisign.composeapp.generated.resources.trustedcertspanel_profile_unknown
import omnisign.composeapp.generated.resources.trustedcertspanel_section_global
import omnisign.composeapp.generated.resources.trustedcertspanel_section_profile
import omnisign.composeapp.generated.resources.trustedcertspanel_server_managed_hint
import omnisign.composeapp.generated.resources.trustedcertspanel_view_only_hint
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import java.util.Locale
import kotlin.time.Instant

/**
 * UI tests for [TrustedCertsPanel]: over a store the app can change, the panel says where certificates are added and
 * removed, and over the server's read-only store, as the web app shows it, that the server's operator manages them,
 * in English, Czech and Slovak alike. A store that cannot be read is reported in the user's language too, and so is a
 * configuration that cannot be, with the word that the active profile is not known.
 */
@OptIn(ExperimentalTestApi::class)
class TrustedCertsPanelTest : FunSpec({

	val languages = listOf("en", "cs", "sk")

	/**
	 * Runs [block] and restores the JVM's default locale, which the desktop's [LocalAppLocale] sets, afterwards.
	 */
	suspend fun <T> restoringLocale(block: suspend () -> T): T {
		val locale = Locale.getDefault()
		try {
			return block()
		} finally {
			Locale.setDefault(locale)
		}
	}

	/**
	 * The text [resource] holds in the language [tag].
	 */
	suspend fun textIn(tag: String, resource: StringResource): String = restoringLocale {
		Locale.setDefault(Locale.forLanguageTag(tag))
		getString(resource)
	}

	/**
	 * Shows the panel with [state] in the language [tag] and runs [check] on it.
	 */
	suspend fun showPanel(tag: String, state: TrustedCertsPanelState, check: ComposeUiTest.() -> Unit) =
		restoringLocale {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides tag) {
						LumoTheme { Column { TrustedCertsPanel(state) } }
					}
				}
				waitForIdle()
				check()
			}
		}

	/**
	 * How many nodes show [text].
	 */
	fun ComposeUiTest.count(text: String): Int = onAllNodesWithText(text).fetchSemanticsNodes().size

	test("over the server's read-only store the panel says who manages the certificates, not where to change them") {
		for (tag in languages) {
			val serverManaged = textIn(tag, Res.string.trustedcertspanel_server_managed_hint)
			val changedInTheApp = textIn(tag, Res.string.trustedcertspanel_view_only_hint)

			showPanel(tag, TrustedCertsPanelState(readOnly = true)) {
				count(serverManaged) shouldBe 1
				count(changedInTheApp) shouldBe 0
			}
		}
	}

	test("over a store of the app's own the panel says where certificates are added and removed") {
		for (tag in languages) {
			val serverManaged = textIn(tag, Res.string.trustedcertspanel_server_managed_hint)
			val changedInTheApp = textIn(tag, Res.string.trustedcertspanel_view_only_hint)

			showPanel(tag, TrustedCertsPanelState(readOnly = false)) {
				count(changedInTheApp) shouldBe 1
				count(serverManaged) shouldBe 0
			}
		}
	}

	test("the hint for the server's store differs in each language") {
		languages.map { textIn(it, Res.string.trustedcertspanel_server_managed_hint) }.toSet() shouldHaveSize 3
	}

	test("a store that cannot be read is reported in the user's language") {
		val error = LocalizableText.of(MessageKey.TRUSTSTORE_OPERATION_FAILED)
		for (tag in languages) {
			val message = textIn(tag, Res.string.err_truststore_operation_failed)

			showPanel(tag, TrustedCertsPanelState(readOnly = true, error = error)) {
				count(message) shouldBe 1
				count(error.english()) shouldBe if (tag == "en") 1 else 0
			}
		}
	}

	val certificate = TrustedCertificate(
		fingerprint = "sha256-0123",
		subjectDN = "CN=Global CA",
		notBefore = Instant.parse("2024-01-01T00:00:00Z"),
		notAfter = Instant.parse("2030-01-01T00:00:00Z"),
		type = TrustedCertificateType.CA,
	)

	test("a scope that cannot be read has no section, so that it is not said to hold no certificates") {
		val none = textIn("en", Res.string.trustedcerts_empty)
		val global = textIn("en", Res.string.trustedcertspanel_section_global)
		val profile = restoringLocale {
			Locale.setDefault(Locale.ENGLISH)
			getString(Res.string.trustedcertspanel_section_profile, "dev")
		}
		val unread = TrustedCertsPanelState(
			profileName = "dev",
			profileCertificates = null,
			globalCertificates = null,
			error = LocalizableText.of(MessageKey.TRUSTSTORE_OPERATION_FAILED),
		)

		showPanel("en", unread) {
			listOf(none, global, profile).map { count(it) } shouldBe listOf(0, 0, 0)
			count(unread.error?.english().orEmpty()) shouldBe 1
		}
		showPanel("en", unread.copy(globalCertificates = listOf(certificate))) {
			listOf(none, global, profile, "CN=Global CA").map { count(it) } shouldBe listOf(0, 1, 0, 1)
		}
		showPanel("en", unread.copy(profileCertificates = emptyList())) {
			listOf(none, global, profile).map { count(it) } shouldBe listOf(1, 0, 1)
		}
		showPanel("en", TrustedCertsPanelState(profileName = "dev")) {
			listOf(none, global, profile).map { count(it) } shouldBe listOf(2, 1, 1)
		}
	}

	test("a configuration that cannot be read is reported beside the global certificates, with the profile unknown") {
		val state = TrustedCertsPanelState(
			globalCertificates = listOf(certificate),
			error = LocalizableText.of(MessageKey.TRUSTSTORE_OPERATION_FAILED),
			configError = LocalizableText.of(MessageKey.CONFIG_LOAD_FROM_SERVER_FAILED),
		)
		for (tag in languages) {
			val configError = textIn(tag, Res.string.err_config_load_from_server_failed)
			val storeError = textIn(tag, Res.string.err_truststore_operation_failed)
			val profileUnknown = textIn(tag, Res.string.trustedcertspanel_profile_unknown)
			val global = textIn(tag, Res.string.trustedcertspanel_section_global)

			showPanel(tag, state) {
				count(configError) shouldBe 1
				count(storeError) shouldBe 1
				count(profileUnknown) shouldBe 1
				count(global) shouldBe 1
				count("CN=Global CA") shouldBe 1
			}
			showPanel(tag, state.copy(configError = null)) {
				count(profileUnknown) shouldBe 0
				count(global) shouldBe 1
			}
		}
		languages.map { textIn(it, Res.string.trustedcertspanel_profile_unknown) }.toSet() shouldHaveSize 3
	}
})
