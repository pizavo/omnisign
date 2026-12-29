package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.model.GlobalConfigEditState
import cz.pizavo.omnisign.ui.model.PendingTrustedCert
import cz.pizavo.omnisign.ui.model.ProxyEditState
import cz.pizavo.omnisign.ui.model.SettingsCategory
import cz.pizavo.omnisign.ui.model.SettingsError
import cz.pizavo.omnisign.ui.platform.readCertificateFileBytesFromPath
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.datetime.TimeZone
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_cancel
import omnisign.composeapp.generated.resources.action_save
import omnisign.composeapp.generated.resources.customtl_build_button
import omnisign.composeapp.generated.resources.err_truststore_operation_failed
import omnisign.composeapp.generated.resources.err_config_password_name_invalid
import omnisign.composeapp.generated.resources.err_config_password_store_failed
import omnisign.composeapp.generated.resources.hint_password_stored
import omnisign.composeapp.generated.resources.hint_password_stored_for_other_server
import omnisign.composeapp.generated.resources.label_password
import omnisign.composeapp.generated.resources.label_username
import omnisign.composeapp.generated.resources.settings_backup_export_description
import omnisign.composeapp.generated.resources.settings_backup_import_description
import omnisign.composeapp.generated.resources.settings_error_proxy_password_not_stored
import omnisign.composeapp.generated.resources.settings_error_proxy_password_not_stored_tsa_stored
import omnisign.composeapp.generated.resources.settings_pkcs11_add_path_label
import omnisign.composeapp.generated.resources.settings_policy_differences_accepted_until
import omnisign.composeapp.generated.resources.settings_policy_differences_all_accepted
import omnisign.composeapp.generated.resources.settings_policy_differences_all_rejected
import omnisign.composeapp.generated.resources.settings_policy_differences_expired_on
import omnisign.composeapp.generated.resources.settings_policy_differences_follow
import omnisign.composeapp.generated.resources.settings_policy_differences_follow_on_save
import omnisign.composeapp.generated.resources.settings_policy_differences_since_not_warned
import omnisign.composeapp.generated.resources.settings_policy_differences_since_warned
import omnisign.composeapp.generated.resources.settings_policy_differences_title
import omnisign.composeapp.generated.resources.settings_proxy_bypass_label
import omnisign.composeapp.generated.resources.settings_proxy_host_label
import omnisign.composeapp.generated.resources.settings_proxy_port_label
import omnisign.composeapp.generated.resources.settings_validation_check_revocation
import omnisign.composeapp.generated.resources.settings_validation_custom_policy_path_label
import omnisign.composeapp.generated.resources.settings_validation_refresh_tl_tooltip
import omnisign.composeapp.generated.resources.settings_validation_tl_last_refreshed
import omnisign.composeapp.generated.resources.settings_validation_tl_last_refreshed_never
import omnisign.composeapp.generated.resources.settings_validation_tl_not_downloaded
import omnisign.composeapp.generated.resources.settings_validation_tl_refreshed_by_server
import omnisign.composeapp.generated.resources.settingscat_backup_desc
import omnisign.composeapp.generated.resources.settingscat_config_backup
import omnisign.composeapp.generated.resources.settingscat_config_backup_desc
import omnisign.composeapp.generated.resources.settingscat_config_backup_desc_server
import omnisign.composeapp.generated.resources.settingscat_config_backup_server
import omnisign.composeapp.generated.resources.settingscat_custom_trusted_lists
import omnisign.composeapp.generated.resources.settingscat_network
import omnisign.composeapp.generated.resources.trustedcerts_cd_add
import omnisign.composeapp.generated.resources.trustedcerts_cd_undo_removal
import omnisign.composeapp.generated.resources.trustedcerts_empty
import omnisign.composeapp.generated.resources.trustedcerts_label_certificate_file
import omnisign.composeapp.generated.resources.warning_affected_trusted_lists
import omnisign.composeapp.generated.resources.warning_timestamp_password_in_clear
import omnisign.composeapp.generated.resources.warning_tl_content_unreadable
import omnisign.composeapp.generated.resources.warning_tl_signature_unverified
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import java.io.IOException
import java.util.Locale
import kotlin.time.Instant

/**
 * UI tests for [SettingsDialog]: a trusted list the Trusted List builder compiles from Settings is
 * staged into the global trusted lists being edited, as one added with the add form is, and the form
 * is view-only while the configuration is still being read. A configuration the server owns, as the
 * web app shows it, says that the server refreshes its trusted lists rather than that they were never
 * refreshed, and its Backup panel is named for, describes and offers the export alone. The app's own
 * configuration names the trusted lists the last refresh could not download below the time of that
 * refresh, and offers the proxy settings, which a configuration the server owns leaves out. Undoing the
 * staged removal of a certificate keeps the certificate as it was, so its staged addition in another role
 * is dropped too. While a certificate file is read, nothing can be saved, since the certificate would be left out.
 * The validation policies to choose from and the example paths in the empty fields are in the app's language.
 * The dialog offers no level for expired algorithms. It names what the stored ones and the algorithms' own dates
 * change about the chosen validation policy, and removes them only once the user chose to follow the policy and saved.
 */
@OptIn(ExperimentalTestApi::class)
class SettingsDialogTest : FunSpec({

	val uriHandler = object : UriHandler {
		/** Open nothing: a test never leaves the dialog. */
		override fun openUri(uri: String) = Unit
	}

	/**
	 * Show [SettingsDialog] on [category], with the configuration the server's when [readOnly], as the web app
	 * shows it, the trusted lists last refreshed at [lastRefreshAt], the lists that refresh could not
	 * download at [notDownloaded] and the warnings about those it could not use in [notUsable], and run
	 * [check] on it. The settings shown are [state].
	 */
	fun showSettings(
		category: SettingsCategory,
		readOnly: Boolean,
		lastRefreshAt: Instant? = null,
		notDownloaded: List<String> = emptyList(),
		notUsable: List<LocalizableText> = emptyList(),
		state: GlobalConfigEditState = GlobalConfigEditState(),
		check: ComposeUiTest.() -> Unit,
	) {
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides uriHandler) {
					LumoTheme {
						SettingsDialog(
							state = state,
							hasChanges = false,
							onFieldChange = {},
							onSave = {},
							onDismiss = {},
							initialCategory = category,
							trustedListLastRefreshAt = lastRefreshAt,
							trustedListsNotDownloaded = notDownloaded,
							trustedListsNotUsable = notUsable,
							backupEnabled = true,
							readOnly = readOnly,
						)
					}
				}
			}
			waitForIdle()
			check()
		}
	}

	test("a list the builder compiles from Settings is staged into the global lists, replacing one of its name") {
		val build = getString(Res.string.customtl_build_button)
		val replaced = CustomTrustedListConfig(name = "corporate", source = "file:///C:/lists/old.xml")
		val kept = CustomTrustedListConfig(name = "partners", source = "https://tl.omnisign.test/partners.xml")
		val built = CustomTrustedListConfig(name = "corporate", source = "file:///C:/lists/corporate.xml")
		var staged = GlobalConfigEditState(customTrustedLists = listOf(replaced, kept))

		runComposeUiTest {
			setContent {
				LumoTheme {
					var state by remember { mutableStateOf(staged) }
					SettingsDialog(
						state = state,
						hasChanges = false,
						onFieldChange = { transform ->
							state = transform(state)
							staged = state
						},
						onSave = {},
						onDismiss = {},
						onBuildTl = { register -> register(built) },
						initialCategory = SettingsCategory.CustomTrustedLists,
					)
				}
			}
			onNodeWithText(build).performScrollTo().performClick()
		}

		staged.customTrustedLists shouldBe listOf(kept, built)
	}

	test("undoing a global certificate's removal drops its staged addition in another role") {
		val undo = getString(Res.string.trustedcerts_cd_undo_removal, "CN=Kept CA")
		val validUntil = Instant.parse("2030-01-01T00:00:00Z")
		val kept = TrustedCertificate(
			fingerprint = "sha256-kept",
			subjectDN = "CN=Kept CA",
			notBefore = Instant.parse("2024-01-01T00:00:00Z"),
			notAfter = validUntil,
			type = TrustedCertificateType.CA,
		)
		val readded = PendingTrustedCert(
			"kept.pem", TrustedCertificateType.TSA, byteArrayOf(1), "sha256-kept", "CN=Kept CA", validUntil,
		)
		val other = PendingTrustedCert(
			"other.pem", TrustedCertificateType.CA, byteArrayOf(2), "sha256-other", "CN=Other CA", validUntil,
		)
		var staged = GlobalConfigEditState(
			trustedCertificates = listOf(kept),
			pendingTrustedCertAdds = listOf(readded, other),
			pendingTrustedCertRemovals = setOf("sha256-kept"),
		)

		runComposeUiTest {
			setContent {
				LumoTheme {
					var state by remember { mutableStateOf(staged) }
					SettingsDialog(
						state = state,
						hasChanges = false,
						onFieldChange = { transform ->
							state = transform(state)
							staged = state
						},
						onSave = {},
						onDismiss = {},
						initialCategory = SettingsCategory.TrustedCertificates,
					)
				}
			}
			onNodeWithContentDescription(undo).performScrollTo().performClick()
			waitForIdle()
		}

		staged.pendingTrustedCertRemovals.shouldBeEmpty()
		staged.pendingTrustedCertAdds shouldBe listOf(other)
	}

	test("while the configuration is read, no toggle of the form can be changed") {
		/** The number of toggles in the Signing defaults that can be changed, while [loading] or once loaded. */
		fun changeableToggles(loading: Boolean): Int {
			var count = 0
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalUriHandler provides uriHandler) {
						LumoTheme {
							SettingsDialog(
								state = GlobalConfigEditState(),
								hasChanges = false,
								onFieldChange = {},
								onSave = {},
								onDismiss = {},
								initialCategory = SettingsCategory.SigningDefaults,
								loading = loading,
							)
						}
					}
				}
				count = onAllNodes(isToggleable() and isEnabled()).fetchSemanticsNodes().size
			}
			return count
		}

		changeableToggles(loading = true) shouldBe 0
		(changeableToggles(loading = false) > 0) shouldBe true
	}

	test("a configuration the server owns says the server refreshes its trusted lists, with nothing to refresh them") {
		val byServer = getString(Res.string.settings_validation_tl_refreshed_by_server)
		val never = getString(Res.string.settings_validation_tl_last_refreshed_never)
		val refresh = getString(Res.string.settings_validation_refresh_tl_tooltip)

		showSettings(SettingsCategory.ValidationPolicy, readOnly = true) {
			onNodeWithText(byServer).assertExists()
			onAllNodesWithText(never).fetchSemanticsNodes().shouldBeEmpty()
			onAllNodesWithContentDescription(refresh).fetchSemanticsNodes().shouldBeEmpty()
		}
	}

	test("a configuration of the app's own tells when its trusted lists were last refreshed, and offers to refresh") {
		val byServer = getString(Res.string.settings_validation_tl_refreshed_by_server)
		val never = getString(Res.string.settings_validation_tl_last_refreshed_never)
		val refreshedAt = getString(Res.string.settings_validation_tl_last_refreshed, "")
		val refresh = getString(Res.string.settings_validation_refresh_tl_tooltip)

		showSettings(SettingsCategory.ValidationPolicy, readOnly = false) {
			onNodeWithText(never).assertExists()
			onNodeWithContentDescription(refresh).assertExists()
			onAllNodesWithText(byServer).fetchSemanticsNodes().shouldBeEmpty()
		}
		showSettings(SettingsCategory.ValidationPolicy, readOnly = false, lastRefreshAt = Instant.fromEpochSeconds(0)) {
			onNodeWithText(refreshedAt, substring = true).assertExists()
			onAllNodesWithText(never).fetchSemanticsNodes().shouldBeEmpty()
		}
	}

	test("the trusted lists the last refresh could not download are named below it, and nothing when there are none") {
		val hosts = listOf("eidas.gov.ie", "www.gns.gov.pt")
		val named = getPluralString(Res.plurals.settings_validation_tl_not_downloaded, 2, hosts.joinToString(", "))
		val namedNone = getPluralString(Res.plurals.settings_validation_tl_not_downloaded, 0, "")
		val refreshedAt = Instant.fromEpochSeconds(0)

		showSettings(
			SettingsCategory.ValidationPolicy,
			readOnly = false,
			lastRefreshAt = refreshedAt,
			notDownloaded = hosts,
		) {
			onNodeWithText(named).assertExists()
		}
		showSettings(SettingsCategory.ValidationPolicy, readOnly = false, lastRefreshAt = refreshedAt) {
			onAllNodesWithText(namedNone).fetchSemanticsNodes().shouldBeEmpty()
		}
	}

	test("the trusted lists the last refresh could not use are named below it, each with the reason") {
		val two = getPluralString(Res.plurals.warning_affected_trusted_lists, 2, 2)
		val one = getPluralString(Res.plurals.warning_affected_trusted_lists, 1, 1)
		val unverified = getString(Res.string.warning_tl_signature_unverified, two, "tl.bnetza.de, www.gns.gov.pt")
		val unreadable = getString(Res.string.warning_tl_content_unreadable, one, "sede.minetur.gob.es")

		showSettings(
			SettingsCategory.ValidationPolicy,
			readOnly = false,
			lastRefreshAt = Instant.fromEpochSeconds(0),
			notUsable = listOf(
				LocalizableText.of(
					MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED,
					"2 trusted lists",
					"tl.bnetza.de, www.gns.gov.pt",
				),
				LocalizableText.of(
					MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE,
					"1 trusted list",
					"sede.minetur.gob.es",
				),
			),
		) {
			onNodeWithText(unverified).assertExists()
			onNodeWithText(unreadable).assertExists()
		}
	}

	test("a configuration the server owns is described and offered in Backup for export alone") {
		val described = getString(Res.string.settingscat_config_backup_desc_server)
		val export = getString(Res.string.settings_backup_export_description)
		val import = getString(Res.string.settings_backup_import_description)

		for (category in listOf(SettingsCategory.Backup, SettingsCategory.ConfigBackup)) {
			showSettings(category, readOnly = true) {
				onNodeWithText(described).assertExists()
				onNodeWithContentDescription(export).assertExists()
				onAllNodesWithContentDescription(import).fetchSemanticsNodes().shouldBeEmpty()
			}
		}
	}

	test("a configuration of the app's own is described and offered in Backup for export and import") {
		val serverOnly = getString(Res.string.settingscat_config_backup_desc_server)
		val import = getString(Res.string.settings_backup_import_description)

		mapOf(
			SettingsCategory.Backup to getString(Res.string.settingscat_backup_desc),
			SettingsCategory.ConfigBackup to getString(Res.string.settingscat_config_backup_desc),
		).forEach { (category, described) ->
			showSettings(category, readOnly = false) {
				onNodeWithText(described).assertExists()
				onNodeWithContentDescription(import).assertExists()
				onAllNodesWithText(serverOnly).fetchSemanticsNodes().shouldBeEmpty()
			}
		}
	}

	test("a configuration the server owns names its Backup panel Export, in the navigation and over the panel") {
		val export = getString(Res.string.settingscat_config_backup_server)
		val importAndExport = getString(Res.string.settingscat_config_backup)

		showSettings(SettingsCategory.ConfigBackup, readOnly = true) {
			onAllNodesWithText(export).fetchSemanticsNodes() shouldHaveSize 2
			onAllNodesWithText(importAndExport).fetchSemanticsNodes().shouldBeEmpty()
		}
	}

	test("a configuration of the app's own names its Backup panel Import & Export, in the navigation and over it") {
		val export = getString(Res.string.settingscat_config_backup_server)
		val importAndExport = getString(Res.string.settingscat_config_backup)

		showSettings(SettingsCategory.ConfigBackup, readOnly = false) {
			onAllNodesWithText(importAndExport).fetchSemanticsNodes() shouldHaveSize 2
			onAllNodesWithText(export).fetchSemanticsNodes().shouldBeEmpty()
		}
	}

	test("trusted certificates that cannot be read are reported in place of the list, not as none") {
		val none = getString(Res.string.trustedcerts_empty)
		val failure = getString(Res.string.err_truststore_operation_failed)
		val unread = GlobalConfigEditState(
			trustedCertsReadError = LocalizableText.of(MessageKey.TRUSTSTORE_OPERATION_FAILED),
		)

		for (readOnly in listOf(false, true)) {
			showSettings(SettingsCategory.TrustedCertificates, readOnly, state = unread) {
				onNodeWithText(failure).assertExists()
				onNodeWithText(none).assertDoesNotExist()
			}
			showSettings(SettingsCategory.TrustedCertificates, readOnly) {
				onNodeWithText(failure).assertDoesNotExist()
				onNodeWithText(none).assertExists()
			}
		}
	}

	test("the timestamp server settings warn that a plain http server with a username receives the password in clear") {
		val warning = getString(Res.string.warning_timestamp_password_in_clear)
		val overHttp = GlobalConfigEditState(
			timestampEnabled = true,
			timestampUrl = "http://tsa.example.com/tsr",
			timestampUsername = "alice",
		)

		showSettings(SettingsCategory.TimestampServer, readOnly = false, state = overHttp) {
			onNodeWithText(warning).assertExists()
		}
		showSettings(
			SettingsCategory.TimestampServer,
			readOnly = false,
			state = overHttp.copy(timestampUrl = "https://tsa.example.com/tsr"),
		) {
			onNodeWithText(warning).assertDoesNotExist()
		}
	}

	test("the network settings are offered for a configuration of the app's own, not for one the server owns") {
		val network = getString(Res.string.settingscat_network)

		showSettings(SettingsCategory.SigningDefaults, readOnly = false) {
			onNodeWithText(network).assertExists()
		}
		showSettings(SettingsCategory.SigningDefaults, readOnly = true) {
			onAllNodesWithText(network).fetchSemanticsNodes().shouldBeEmpty()
		}
	}

	for ((language, texts) in mapOf(
		"en" to listOf("Default ETSI policy", "Custom policy file", "/path/to/policy.xml", "/path/to/library.so"),
		"cs" to listOf(
			"Výchozí zásady ETSI", "Vlastní soubor zásad", "/cesta/k/zasadam.xml", "/cesta/ke/knihovne.so",
		),
		"sk" to listOf(
			"Predvolená politika ETSI", "Vlastný súbor politiky", "/cesta/k/politike.xml", "/cesta/ku/kniznici.so",
		),
	)) {
		test("the validation policies and the example paths are in the app's language: $language") {
			val (etsiPolicy, customPolicy, policyPath, libraryPath) = texts
			val locale = Locale.getDefault()
			try {
				Locale.setDefault(Locale.forLanguageTag(language))
				val policyPathLabel = getString(Res.string.settings_validation_custom_policy_path_label)
				val libraryPathLabel = getString(Res.string.settings_pkcs11_add_path_label)

				showSettings(SettingsCategory.ValidationPolicy, readOnly = false) {
					onNodeWithText(etsiPolicy).performClick()
					waitForIdle()
					onNodeWithText(customPolicy).assertExists()
				}
				showSettings(
					SettingsCategory.ValidationPolicy,
					readOnly = false,
					state = GlobalConfigEditState(validationPolicyType = ValidationPolicyType.CUSTOM_FILE),
				) {
					onNodeWithText(customPolicy).assertExists()
					onNode(hasSetTextAction() and hasText(policyPathLabel)).performScrollTo().performClick()
					waitForIdle()
					onNodeWithText(policyPath).assertExists()
				}
				showSettings(SettingsCategory.Pkcs11Libraries, readOnly = false) {
					onNode(hasSetTextAction() and hasText(libraryPathLabel)).performScrollTo().performClick()
					waitForIdle()
					onNodeWithText(libraryPath).assertExists()
				}
			} finally {
				Locale.setDefault(locale)
			}
		}
	}

	test("the dialog offers no category for expired algorithms, on the desktop and on the web") {
		for (readOnly in listOf(false, true)) {
			showSettings(SettingsCategory.ValidationPolicy, readOnly) {
				onNodeWithText("Algorithm Constraints", ignoreCase = true).assertDoesNotExist()
			}
		}
	}

	test("the validation policy names what the stored settings change about it, and nothing when they change nothing") {
		val title = getString(Res.string.settings_policy_differences_title)
		val follow = getString(Res.string.settings_policy_differences_follow)
		val since = getString(Res.string.settings_policy_differences_since_warned)
		val policyEqual = AlgorithmConstraintsConfig(expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN)
		val (ahead, passed) = listOf("2999-12-31", "2020-12-01").map {
			Instant.parse("${it}T00:00:00Z")
				.formatDate(TimeZone.UTC, language = Locale.getDefault().toLanguageTag())
		}
		val differing = mapOf(
			AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("RIPEMD160" to "2999-12-31")) to
				getString(Res.string.settings_policy_differences_accepted_until, "RIPEMD160", ahead),
			AlgorithmConstraintsConfig(expirationDateOverrides = mapOf("RIPEMD160" to "2020-12-01")) to
				getString(Res.string.settings_policy_differences_expired_on, "RIPEMD160", passed),
			AlgorithmConstraintsConfig(expirationLevel = AlgorithmConstraintLevel.WARN) to
				getString(Res.string.settings_policy_differences_all_accepted),
			AlgorithmConstraintsConfig(expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL) to
				getString(Res.string.settings_policy_differences_all_rejected),
			AlgorithmConstraintsConfig(expirationLevelAfterUpdate = AlgorithmConstraintLevel.INFORM) to
				getString(Res.string.settings_policy_differences_since_not_warned),
		)

		for ((constraints, line) in differing) {
			val state = GlobalConfigEditState(algorithmConstraints = constraints)
			showSettings(SettingsCategory.ValidationPolicy, readOnly = false, state = state) {
				onNodeWithText(title).assertExists()
				onNodeWithText(line).assertExists()
				onNodeWithText(follow).assertExists()
			}
		}
		for (constraints in listOf(AlgorithmConstraintsConfig(), policyEqual)) {
			val state = GlobalConfigEditState(algorithmConstraints = constraints)
			showSettings(SettingsCategory.ValidationPolicy, readOnly = false, state = state) {
				onNodeWithText(title).assertDoesNotExist()
				onNodeWithText(follow).assertDoesNotExist()
			}
		}
		showSettings(
			SettingsCategory.ValidationPolicy,
			readOnly = false,
			state = GlobalConfigEditState(
				algorithmConstraints = policyEqual,
				validationPolicyType = ValidationPolicyType.CUSTOM_FILE,
			),
		) {
			onNodeWithText(title).assertExists()
			onNodeWithText(since).assertExists()
		}
	}

	/**
	 * Show the settings of [stored] on the validation policy, run [steps] on them, and return what the dialog has saved
	 * by then: one configuration for each click on Save.
	 */
	fun savedAfter(stored: GlobalConfig, steps: ComposeUiTest.() -> Unit): List<GlobalConfig> {
		val saved = mutableListOf<GlobalConfig>()
		val loaded = GlobalConfigEditState.from(stored)
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides uriHandler) {
					LumoTheme {
						var state by remember { mutableStateOf(loaded) }
						var shown by remember { mutableStateOf(true) }
						if (shown) {
							SettingsDialog(
								state = state,
								hasChanges = !state.contentEquals(loaded),
								onFieldChange = { transform -> state = transform(state) },
								onSave = { saved += state.appliedTo(stored) },
								onDismiss = { shown = false },
								initialCategory = SettingsCategory.ValidationPolicy,
							)
						}
					}
				}
			}
			waitForIdle()
			steps()
			waitForIdle()
		}
		return saved
	}

	test("following the validation policy removes the stored levels and dates with the next save, and not before") {
		val follow = getString(Res.string.settings_policy_differences_follow)
		val onSave = getString(Res.string.settings_policy_differences_follow_on_save)
		val save = getString(Res.string.action_save)
		val cancel = getString(Res.string.action_cancel)
		val revocation = getString(Res.string.settings_validation_check_revocation)
		val stored = GlobalConfig(
			disabledHashAlgorithms = setOf(HashAlgorithm.WHIRLPOOL),
			validation = ValidationConfig(
				policyType = ValidationPolicyType.DEFAULT_ETSI,
				checkRevocation = true,
				allowExpiredCertificate = false,
				useEuLotl = true,
				alertIfNotEuLotl = true,
				algorithmConstraints = AlgorithmConstraintsConfig(
					expirationLevel = AlgorithmConstraintLevel.WARN,
					expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
					expirationDateOverrides = mapOf("RSA:1900" to "2999-12-31", "RIPEMD160" to "2020-12-01"),
				),
			),
		)

		savedAfter(stored) {
			onNodeWithText(save).assertIsNotEnabled()
			onNodeWithText(follow).performScrollTo().performClick()
			waitForIdle()
			onNodeWithText(follow).assertDoesNotExist()
			onNodeWithText(onSave).assertExists()
			onNodeWithText(save).assertIsEnabled().performClick()
		} shouldBe listOf(
			stored.copy(validation = stored.validation.copy(algorithmConstraints = AlgorithmConstraintsConfig())),
		)
		savedAfter(stored) {
			onNodeWithText(follow).performScrollTo().performClick()
			waitForIdle()
			onNodeWithText(cancel).performClick()
			waitForIdle()
			onNodeWithText(revocation).assertDoesNotExist()
		}.shouldBeEmpty()
		savedAfter(stored) {
			onAllNodes(isToggleable())[0].performScrollTo().performClick()
			waitForIdle()
			onNodeWithText(save).assertIsEnabled().performClick()
		} shouldBe listOf(stored.copy(validation = stored.validation.copy(checkRevocation = false)))
	}

	test("switching the proxy on shows its fields, and what is typed into them becomes the proxy being edited") {
		val host = getString(Res.string.settings_proxy_host_label)
		val port = getString(Res.string.settings_proxy_port_label)
		val username = getString(Res.string.label_username)
		val password = getString(Res.string.label_password)
		val bypass = getString(Res.string.settings_proxy_bypass_label)
		var edited = GlobalConfigEditState()

		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides uriHandler) {
					LumoTheme {
						var state by remember { mutableStateOf(edited) }
						SettingsDialog(
							state = state,
							hasChanges = false,
							onFieldChange = { transform ->
								state = transform(state)
								edited = state
							},
							onSave = {},
							onDismiss = {},
							initialCategory = SettingsCategory.Proxy,
						)
					}
				}
			}
			waitForIdle()
			onAllNodesWithText(host).fetchSemanticsNodes().shouldBeEmpty()

			onNode(isToggleable()).performClick()
			onNode(hasSetTextAction() and hasText(host)).performTextInput("proxy.example")
			onNode(hasSetTextAction() and hasText(port)).performTextInput("31a28")
			onNode(hasSetTextAction() and hasText(port)).performTextInput("312800")
			onNode(hasSetTextAction() and hasText(port)).performTextInput("3128")
			onNode(hasSetTextAction() and hasText(username)).performTextInput("alice")
			onNode(hasSetTextAction() and hasText(password)).performTextInput("s3cret")
			onNode(hasSetTextAction() and hasText(bypass)).performTextInput("localhost")
			waitForIdle()
		}

		edited.proxy shouldBe ProxyEditState(
			enabled = true,
			host = "proxy.example",
			port = "3128",
			username = "alice",
			password = Sensitive("s3cret"),
			bypassHosts = "localhost",
		)
	}

	test("what is typed into the timestamp server's password field becomes the password edited, exactly as typed") {
		val password = getString(Res.string.label_password)
		var edited = GlobalConfigEditState(timestampEnabled = true)

		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides uriHandler) {
					LumoTheme {
						var state by remember { mutableStateOf(edited) }
						SettingsDialog(
							state = state,
							hasChanges = false,
							onFieldChange = { transform ->
								state = transform(state)
								edited = state
							},
							onSave = {},
							onDismiss = {},
							initialCategory = SettingsCategory.TimestampServer,
						)
					}
				}
			}
			waitForIdle()
			onNode(hasSetTextAction() and hasText(password)).performScrollTo().performTextInput(" Řeřicha € ")
			waitForIdle()
		}

		edited.timestampPassword shouldBe Sensitive(" Řeřicha € ")
	}

	test("the proxy password field says whether the stored password is kept or belongs to another proxy") {
		val kept = getString(Res.string.hint_password_stored)
		val other = getString(Res.string.hint_password_stored_for_other_server)
		val stored = ProxyEditState.from(
			HttpProxyConfig(
				host = "proxy.example",
				port = 3128,
				username = "alice",
				credentialKey = "alice@proxy.example:3128",
			),
			hasStoredPassword = true,
		)

		showSettings(SettingsCategory.Proxy, readOnly = false, state = GlobalConfigEditState(proxy = stored)) {
			onNodeWithText(kept).assertExists()
			onNodeWithText(other).assertDoesNotExist()
		}
		showSettings(
			SettingsCategory.Proxy,
			readOnly = false,
			state = GlobalConfigEditState(proxy = stored.copy(port = "8080")),
		) {
			onNodeWithText(other).assertExists()
			onNodeWithText(kept).assertDoesNotExist()
		}
	}

	test("a proxy whose username holds a NUL keeps no stored password, and the dialog says why none can be stored") {
		val kept = getString(Res.string.hint_password_stored)
		val reason = getString(Res.string.err_config_password_name_invalid)
		val username = "alice@proxy.example:3128\u0000"
		val key = HttpProxyConfig.credentialKeyFor("evil.example", 3128, username)
		val state = GlobalConfigEditState(
			proxy = ProxyEditState.from(HttpProxyConfig("evil.example", 3128, username, key), hasStoredPassword = true),
			error = SettingsError.Domain(ConfigurationError.passwordNameInvalid(key).text),
		)

		showSettings(SettingsCategory.Proxy, readOnly = false, state = state) {
			onNodeWithText("evil.example").assertExists()
			onNodeWithText(reason).assertExists()
			onNodeWithText(kept).assertDoesNotExist()
		}
	}

	test("a proxy password that was not stored is reported with what became of the timestamp server's") {
		val failure = ConfigurationError.passwordStoreFailed("The keyring is locked").text
		val reason = getString(Res.string.err_config_password_store_failed)
		for ((tsaPasswordStored, text) in mapOf(
			false to getString(Res.string.settings_error_proxy_password_not_stored, reason),
			true to getString(Res.string.settings_error_proxy_password_not_stored_tsa_stored, reason),
		)) {
			val error = SettingsError.ProxyPasswordNotStored(failure, tsaPasswordStored)

			showSettings(SettingsCategory.Proxy, readOnly = false, state = GlobalConfigEditState(error = error)) {
				onNodeWithText(text).assertExists()
			}
		}
	}

	/**
	 * Show [SettingsDialog] on the trusted certificates, with something to save, and add the certificate of a file
	 * that is read as [read] says. Then run [check], with Save's label and the list of what the dialog has asked for
	 * since: `staged` for a certificate and `saved` for a save.
	 */
	suspend fun addCertificateReadAs(
		read: suspend () -> ByteArray?,
		check: ComposeUiTest.(save: String, events: List<String>) -> Unit,
	) {
		val save = getString(Res.string.action_save)
		val add = getString(Res.string.trustedcerts_cd_add)
		val label = getString(Res.string.trustedcerts_label_certificate_file)
		val events = mutableListOf<String>()
		mockkStatic(::readCertificateFileBytesFromPath)
		try {
			coEvery { readCertificateFileBytesFromPath("ca.pem") } coAnswers { read() }
			runComposeUiTest {
				setContent {
					LumoTheme {
						SettingsDialog(
							state = GlobalConfigEditState(trustedCertsAvailable = true),
							hasChanges = true,
							onFieldChange = {},
							onSave = { events += "saved" },
							onDismiss = {},
							initialCategory = SettingsCategory.TrustedCertificates,
							onStageTrustedCert = { _, _, _ -> events += "staged" },
						)
					}
				}
				onNodeWithText(save).assertIsEnabled()
				onNode(hasSetTextAction() and hasText(label)).performScrollTo().performTextInput("ca.pem")
				onNodeWithContentDescription(add).performScrollTo().performClick()
				waitForIdle()
				check(save, events)
			}
		} finally {
			unmockkStatic(::readCertificateFileBytesFromPath)
		}
	}

	test("while a certificate file is read, nothing can be saved, and once it is staged, it can") {
		val read = CompletableDeferred<ByteArray?>()

		addCertificateReadAs({ read.await() }) { save, events ->
			onNodeWithText(save).assertIsNotEnabled().performClick()
			waitForIdle()
			events.shouldBeEmpty()

			read.complete(byteArrayOf(1))
			waitUntil(timeoutMillis = 5_000) { events.isNotEmpty() }

			onNodeWithText(save).assertIsEnabled().performClick()
			waitForIdle()
			events shouldBe listOf("staged", "saved")
		}
	}

	test("a certificate file that cannot be read leaves the other settings to save") {
		addCertificateReadAs({ throw IOException("The network path was not found") }) { save, events ->
			onNodeWithText(save).assertIsEnabled().performClick()
			waitForIdle()

			events shouldBe listOf("saved")
		}
	}

	test("leaving the certificates gives up a file still being read, and the other settings can be saved") {
		val trustedLists = getString(Res.string.settingscat_custom_trusted_lists)
		val read = CompletableDeferred<ByteArray?>()

		addCertificateReadAs({ read.await() }) { save, events ->
			onNodeWithText(trustedLists).performClick()
			waitForIdle()

			onNodeWithText(save).assertIsEnabled().performClick()
			read.complete(byteArrayOf(1))
			waitForIdle()

			events shouldBe listOf("saved")
		}
	}
})
