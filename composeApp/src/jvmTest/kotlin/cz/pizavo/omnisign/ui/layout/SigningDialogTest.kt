package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.LockedTokenInfo
import cz.pizavo.omnisign.ui.model.SigningDialogState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.label_add_to_renewal_job
import omnisign.composeapp.generated.resources.signing_import_pkcs12_file
import omnisign.composeapp.generated.resources.signing_locked_token_on_server
import omnisign.composeapp.generated.resources.signing_no_server_certificates
import omnisign.composeapp.generated.resources.signing_no_tokens_detected
import omnisign.composeapp.generated.resources.signing_no_tokens_hint_library
import omnisign.composeapp.generated.resources.signing_no_tokens_hint_smartcard
import omnisign.composeapp.generated.resources.signing_rescan_tokens
import omnisign.composeapp.generated.resources.signing_show_diagnostic_info
import omnisign.composeapp.generated.resources.signing_show_pkcs11_diagnostic_info
import omnisign.composeapp.generated.resources.signing_unlock
import org.jetbrains.compose.resources.getString
import java.util.Locale

/**
 * UI tests for what [SigningDialog] offers when a server signs, as for the web app, and when the app signs with the
 * tokens of this computer. For a server's locked token it says that the server lacks the PIN and offers no Unlock
 * button, which could never work there, and for a server without a certificate it says who can add one, where the
 * desktop app names what the user can do: insert a card, import a file or add a library.
 *
 * Of a signature below the level asked for it names the level reached, the one asked for and the reason, and leaves
 * the choice to save, and the page after saving names the level reached.
 */
@OptIn(ExperimentalTestApi::class)
class SigningDialogTest : FunSpec({

	val lockedToken = LockedTokenInfo(tokenId = "pkcs11-1", tokenName = "Seal card", tokenTypeName = "PKCS11")

	/**
	 * Show [SigningDialog] in [state] under the language [language], with the server signing when [signsOnServer], and
	 * run [check] on it. Returns the ids of the tokens it was asked to unlock. A link handler that opens nothing stands
	 * in for the app's, and asserts that nothing asked it to; the JVM's default locale, which the desktop's
	 * [LocalAppLocale] sets, is restored afterwards.
	 */
	fun show(
		state: SigningDialogState,
		signsOnServer: Boolean,
		language: String = "en",
		check: ComposeUiTest.() -> Unit,
	): List<String> {
		val locale = Locale.getDefault()
		val opened = mutableListOf<String>()
		val unlocked = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides language, LocalUriHandler provides uriHandler) {
						SigningDialog(
							state = state,
							signsOnServer = signsOnServer,
							onFieldChange = {},
							onSign = {},
							onAbortRevocation = {},
							onAcceptRevocation = {},
							onUnlockToken = { unlocked += it },
							onImportPkcs12 = {},
							onRescan = {},
							onShowDiagnostic = {},
							onDismiss = {},
						)
					}
				}
				waitForIdle()
				check()
			}
		} finally {
			Locale.setDefault(locale)
		}
		opened.shouldBeEmpty()
		return unlocked
	}

	test("a locked token of the server shows no Unlock button, and says that the server lacks its PIN") {
		val notes = mapOf(
			"en" to "The server has no valid PIN for this token, so its certificates cannot be listed. " +
				"The server administrator can set the PIN.",
			"cs" to "Server nemá k tomuto tokenu platný PIN, takže jeho certifikáty nelze vypsat. " +
				"PIN může nastavit správce serveru.",
			"sk" to "Server nemá k tomuto tokenu platný PIN, takže jeho certifikáty nemožno vypísať. " +
				"PIN môže nastaviť správca servera.",
		)
		val unlockLabels = mapOf("en" to "Unlock", "cs" to "Odemknout", "sk" to "Odomknúť")

		for ((language, note) in notes) {
			show(SigningDialogState.Ready(lockedTokens = listOf(lockedToken)), signsOnServer = true, language) {
				onNodeWithText("Seal card").assertIsDisplayed()
				onNodeWithText(note).assertIsDisplayed()
				onNodeWithContentDescription(unlockLabels.getValue(language)).assertDoesNotExist()
			}
		}
	}

	test("a server without a certificate is said to offer none, with whom to ask instead of what to insert") {
		val texts = mapOf(
			"en" to listOf("The server offers no signing certificate.", "Ask the server administrator to add one."),
			"cs" to listOf(
				"Server nenabízí žádný podpisový certifikát.",
				"Požádejte správce serveru, aby nějaký přidal.",
			),
			"sk" to listOf(
				"Server neponúka žiadny podpisový certifikát.",
				"Požiadajte správcu servera, aby nejaký pridal.",
			),
		)

		for ((language, shown) in texts) {
			show(SigningDialogState.Ready(), signsOnServer = true, language) {
				shown.forEach { onNodeWithText(it).assertIsDisplayed() }
			}
		}
	}

	test("nothing that reaches a token or a file of this computer is offered when a server signs") {
		val desktopTexts = listOf(
			getString(Res.string.signing_no_tokens_detected),
			getString(Res.string.signing_no_tokens_hint_smartcard),
			getString(Res.string.signing_no_tokens_hint_library),
			getString(Res.string.signing_show_diagnostic_info),
			getString(Res.string.label_add_to_renewal_job),
		)
		val desktopButtons = listOf(
			getString(Res.string.signing_import_pkcs12_file),
			getString(Res.string.signing_rescan_tokens),
			getString(Res.string.signing_show_pkcs11_diagnostic_info),
		)

		show(SigningDialogState.Ready(), signsOnServer = true) {
			desktopTexts.forEach { onNodeWithText(it).assertDoesNotExist() }
			desktopButtons.forEach { onNodeWithContentDescription(it).assertDoesNotExist() }
		}
		show(SigningDialogState.Ready(), signsOnServer = false) {
			desktopTexts.forEach { onNodeWithText(it).assertExists() }
			desktopButtons.forEach { onNodeWithContentDescription(it).assertExists() }
		}
	}

	/** What the dialog calls a signature below its level, the level it reached and the one asked for, by language. */
	val shortfallTexts = mapOf(
		"en" to listOf("Signature below the level asked for", "Level reached:", "Level asked for:"),
		"cs" to listOf("Podpis nedosáhl požadované úrovně", "Dosažená úroveň:", "Požadovaná úroveň:"),
		"sk" to listOf("Podpis nedosiahol požadovanú úroveň", "Dosiahnutá úroveň:", "Požadovaná úroveň:"),
	)

	test("a signature below its level is shown with the level reached, the one asked for and the reason, by language") {
		val reasons = mapOf(
			"en" to "The signature reached level PADES_BASELINE_T, not the PADES_BASELINE_LT asked for,",
			"cs" to "Podpis dosáhl úrovně PADES_BASELINE_T, nikoli požadované PADES_BASELINE_LT,",
			"sk" to "Podpis dosiahol úroveň PADES_BASELINE_T, nie požadovanú PADES_BASELINE_LT,",
		)
		val buttons = mapOf(
			"en" to listOf("Continue anyway", "Abort"),
			"cs" to listOf("Přesto pokračovat", "Přerušit"),
			"sk" to listOf("Napriek tomu pokračovať", "Prerušiť"),
		)
		val state = SigningDialogState.RevocationWarning(
			warnings = listOf(
				AnnotatedWarning(
					LocalizableText.of(
						MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING, "PADES_BASELINE_T", "PADES_BASELINE_LT",
					),
				),
			),
			signatureId = "S-1",
			signatureLevel = "PADES_BASELINE_T",
			missedLevel = SignatureLevel.PADES_BASELINE_LT,
		)

		for ((language, texts) in shortfallTexts) {
			show(state, signsOnServer = false, language) {
				(texts + buttons.getValue(language) + "PADES_BASELINE_T" + "PADES_BASELINE_LT")
					.forEach { onNodeWithText(it).assertIsDisplayed() }
				onNodeWithText(reasons.getValue(language), substring = true).assertIsDisplayed()
			}
		}
	}

	test("a level that could not be read back is said to be unknown, in the question and on the page after saving") {
		val unknown = mapOf(
			"en" to "could not be determined", "cs" to "nepodařilo se zjistit", "sk" to "nepodarilo sa zistiť",
		)

		for ((language, phrase) in unknown) {
			show(
				SigningDialogState.RevocationWarning(
					warnings = emptyList(),
					signatureId = "S-1",
					signatureLevel = SigningResult.UNKNOWN_LEVEL,
					missedLevel = SignatureLevel.PADES_BASELINE_B,
				),
				signsOnServer = true,
				language,
			) {
				(shortfallTexts.getValue(language) + phrase + "PADES_BASELINE_B")
					.forEach { onNodeWithText(it).assertIsDisplayed() }
			}
			show(
				SigningDialogState.Success("signed.pdf", "S-1", SigningResult.UNKNOWN_LEVEL),
				signsOnServer = true,
				language,
			) {
				onNodeWithText(phrase).assertIsDisplayed()
				onNodeWithText(SigningResult.UNKNOWN_LEVEL).assertDoesNotExist()
			}
		}
	}

	test("a signature with its level but without revocation data is asked about as before, and names no level") {
		show(
			SigningDialogState.RevocationWarning(
				warnings = emptyList(), signatureId = "S-1", signatureLevel = "PADES_BASELINE_LT",
			),
			signsOnServer = false,
		) {
			onNodeWithText("Revocation data unavailable").assertIsDisplayed()
			onNodeWithText("(CRL/OCSP) could not be embedded", substring = true).assertIsDisplayed()
			shortfallTexts.getValue("en").forEach { onNodeWithText(it).assertDoesNotExist() }
			onNodeWithText("PADES_BASELINE_LT").assertDoesNotExist()
		}
	}

	test("the page after saving names the level the signature reached") {
		show(SigningDialogState.Success("signed.pdf", "S-1", "PADES_BASELINE_T"), signsOnServer = false) {
			onNodeWithText("Signature level:").assertIsDisplayed()
			onNodeWithText("PADES_BASELINE_T").assertIsDisplayed()
		}
	}

	test("on the desktop a locked token offers Unlock, which asks for that token, and nothing speaks of a server") {
		val unlock = getString(Res.string.signing_unlock)
		val serverTexts = listOf(
			getString(Res.string.signing_locked_token_on_server),
			getString(Res.string.signing_no_server_certificates),
		)

		val unlocked = show(SigningDialogState.Ready(lockedTokens = listOf(lockedToken)), signsOnServer = false) {
			onNodeWithText("Seal card").assertIsDisplayed()
			serverTexts.forEach { onNodeWithText(it).assertDoesNotExist() }
			onNodeWithContentDescription(unlock).performClick()
		}

		unlocked shouldContainExactly listOf("pkcs11-1")
	}
})
