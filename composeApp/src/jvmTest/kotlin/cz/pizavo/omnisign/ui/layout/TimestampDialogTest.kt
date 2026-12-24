package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.ui.model.TimestampDialogState
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import java.util.Locale

/**
 * UI tests for the revocation screens of [TimestampDialog]. In Czech, a warning that names a count of certificates
 * gives the count in the Czech plural form, not in the English phrase the sanitizer writes for the CLI and the server.
 * In any language, that count lists the certificates it means when clicked, as the signing dialog's revocation
 * warning does, and the details DSS gave of a failure show without the internal identifiers it writes into them.
 * A document below the level asked for shows the level it reached beside that one.
 */
@OptIn(ExperimentalTestApi::class)
class TimestampDialogTest : FunSpec({

	/**
	 * Show [TimestampDialog] in [state] under the language [language] and run [check] on it. A link handler that
	 * opens nothing stands in for the app's, and asserts that nothing asked it to; the JVM's default locale, which
	 * the desktop's [LocalAppLocale] sets, is restored afterwards.
	 */
	fun show(state: TimestampDialogState, language: String, check: ComposeUiTest.() -> Unit) {
		val locale = Locale.getDefault()
		val opened = mutableListOf<String>()
		val uriHandler = object : UriHandler {
			override fun openUri(uri: String) {
				opened += uri
			}
		}
		try {
			runComposeUiTest {
				setContent {
					CompositionLocalProvider(LocalAppLocale provides language, LocalUriHandler provides uriHandler) {
						TimestampDialog(
							state = state,
							onFieldChange = {},
							onExtend = {},
							onAbortRevocation = {},
							onAcceptRevocation = {},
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
	}

	/** Show [TimestampDialog] in [state] in Czech, run [check] on it, and assert that no English "certificate" shows. */
	fun showInCzech(state: TimestampDialogState, check: ComposeUiTest.() -> Unit) {
		show(state, "cs") {
			check()
			onAllNodesWithText("certificate", substring = true, ignoreCase = true)
				.fetchSemanticsNodes()
				.shouldBeEmpty()
		}
	}

	/** Click the count of certificates in the warning whose text holds [countPhrase], which lists them. */
	fun ComposeUiTest.clickCount(countPhrase: String) {
		onNode(hasClickAction() and hasAnyAncestor(hasText(countPhrase, substring = true))).performClick()
		waitForIdle()
	}

	test("the warning about missing revocation data gives the count of certificates in Czech") {
		showInCzech(
			TimestampDialogState.RevocationWarning(
				warnings = listOf(
					AnnotatedWarning(LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "3 certificates")),
				),
				outputHeld = true,
			),
		) {
			onNodeWithText("se nepodařilo získat pro 3 certifikáty.", substring = true).assertIsDisplayed()
		}
	}

	test("the warning about revocation data that was not refreshed gives the count in Czech and keeps the due time") {
		showInCzech(
			TimestampDialogState.RevocationNotRefreshed(
				warnings = listOf(
					AnnotatedWarning(
						LocalizableText.of(
							MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME,
							"1 certificate",
							"2026-12-31 10:00 UTC",
						),
					),
				),
			),
		) {
			onNodeWithText("Data o zneplatnění pro 1 certifikát v podpisovém řetězci", substring = true)
				.assertIsDisplayed()
			onNodeWithText("do 2026-12-31 10:00 UTC;", substring = true).assertIsDisplayed()
		}
	}

	test("the count of certificates whose revocation data is missing lists them when clicked") {
		val missing = AnnotatedWarning(
			summary = LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, "2 certificates"),
			affectedIds = listOf("C-AAAA", "C-BBBB"),
			idNames = mapOf("C-AAAA" to "Alice"),
		)

		show(TimestampDialogState.RevocationWarning(warnings = listOf(missing), outputHeld = true), "en") {
			clickCount("2 certificates")

			onNodeWithText("Alice").assertExists()
			onNodeWithText("C-AAAA").assertExists()
			onNodeWithText("C-BBBB").assertExists()
		}
	}

	test("the count of certificates whose revocation data was not refreshed lists them when clicked") {
		val stale = AnnotatedWarning(
			summary = LocalizableText.of(
				MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME,
				"1 certificate",
				"2026-12-31 10:00 UTC",
			),
			affectedIds = listOf("C-AAAA"),
			idNames = mapOf("C-AAAA" to "Alice"),
		)

		show(TimestampDialogState.RevocationNotRefreshed(warnings = listOf(stale)), "en") {
			clickCount("1 certificate")

			onNodeWithText("Alice").assertExists()
			onNodeWithText("C-AAAA").assertExists()
		}
	}

	/** What the dialog calls a document below its level, the level it reached and the one asked for, by language. */
	val shortfallTexts = mapOf(
		"en" to listOf("Document below the level asked for", "Level reached:", "Level asked for:"),
		"cs" to listOf("Dokument nedosáhl požadované úrovně", "Dosažená úroveň:", "Požadovaná úroveň:"),
		"sk" to listOf("Dokument nedosiahol požadovanú úroveň", "Dosiahnutá úroveň:", "Požadovaná úroveň:"),
	)

	test("a document below its level is shown with the level reached, the one asked for and the reason, by language") {
		val reasons = mapOf(
			"en" to "or settle for PADES_BASELINE_T.",
			"cs" to "nebo se spokojte s úrovní PADES_BASELINE_T.",
			"sk" to "alebo sa uspokojte s úrovňou PADES_BASELINE_T.",
		)
		val state = TimestampDialogState.RevocationWarning(
			warnings = listOf(
				AnnotatedWarning(
					LocalizableText.of(
						MessageKey.WARNING_LEVEL_REVOCATION_DATA_MISSING, "PADES_BASELINE_T", "PADES_BASELINE_LT",
					),
				),
			),
			outputHeld = true,
			missedLevel = SignatureLevel.PADES_BASELINE_LT,
			reachedLevel = "PADES_BASELINE_T",
		)

		for ((language, texts) in shortfallTexts) {
			show(state, language) {
				(texts + "PADES_BASELINE_T" + "PADES_BASELINE_LT").forEach { onNodeWithText(it).assertIsDisplayed() }
				onNodeWithText(reasons.getValue(language), substring = true).assertIsDisplayed()
			}
		}
	}

	test("a level that could not be read back is said to be unknown, in the question and on the page after saving") {
		show(
			TimestampDialogState.RevocationWarning(
				warnings = emptyList(), outputHeld = true, missedLevel = SignatureLevel.PADES_BASELINE_LTA,
			),
			"en",
		) {
			onNodeWithText("could not be determined").assertIsDisplayed()
			onNodeWithText("PADES_BASELINE_LTA").assertIsDisplayed()
		}
		show(TimestampDialogState.Success("extended.pdf", SigningResult.UNKNOWN_LEVEL), "en") {
			onNodeWithText("could not be determined").assertIsDisplayed()
			onNodeWithText(SigningResult.UNKNOWN_LEVEL).assertDoesNotExist()
		}
		show(TimestampDialogState.Success("extended.pdf", "PADES_BASELINE_T"), "en") {
			onNodeWithText("PADES_BASELINE_T").assertIsDisplayed()
		}
	}

	test("a document with its level but without some revocation data is not said to be below that level") {
		show(TimestampDialogState.RevocationWarning(warnings = emptyList(), outputHeld = true), "en") {
			onNodeWithText("Revocation data unavailable").assertIsDisplayed()
			onNodeWithText("some of the revocation data", substring = true).assertIsDisplayed()
			shortfallTexts.getValue("en").forEach { onNodeWithText(it).assertDoesNotExist() }
		}
	}

	test("a revocation warning gives the details of a failure without DSS's identifier of the certificate") {
		val certificateId = "C-6D0E" + "A".repeat(56) + "F4"
		val failed = TimestampDialogState.RevocationWarning(
			warnings = listOf(AnnotatedWarning(LocalizableText.of(MessageKey.ARCHIVING_REVOCATION_INFO_FAILED))),
			details = "[$certificateId: No revocation data found for certificate!]",
		)

		show(failed, "en") {
			onNodeWithText("Failed to obtain revocation information").assertExists()
			onNodeWithText("No revocation data found for certificate!").assertExists()
			onAllNodesWithText("C-6D0E", substring = true).fetchSemanticsNodes().shouldBeEmpty()
		}
	}
})
