package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.lumo.LumoTheme
import cz.pizavo.omnisign.ui.model.PendingTrustedCert
import cz.pizavo.omnisign.ui.model.ProfileEditState
import cz.pizavo.omnisign.ui.platform.readCertificateFileBytesFromPath
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.action_save
import omnisign.composeapp.generated.resources.customtl_build_button
import omnisign.composeapp.generated.resources.err_truststore_operation_failed
import omnisign.composeapp.generated.resources.label_password
import omnisign.composeapp.generated.resources.profileedit_trusted_certs_title
import omnisign.composeapp.generated.resources.profileedit_trusted_lists_title
import omnisign.composeapp.generated.resources.trustedcerts_cd_add
import omnisign.composeapp.generated.resources.trustedcerts_cd_undo_removal
import omnisign.composeapp.generated.resources.trustedcerts_empty
import omnisign.composeapp.generated.resources.trustedcerts_label_certificate_file
import omnisign.composeapp.generated.resources.warning_timestamp_password_in_clear
import org.jetbrains.compose.resources.getString
import kotlin.time.Instant

/**
 * UI tests for [ProfileEditPanel]: a trusted list the Trusted List builder compiles from a profile's editor
 * is staged into that profile's trusted lists, as one added with the add form is. A timestamp server reached
 * over plain http with a username is warned of, since it receives the password in clear text. Undoing the staged
 * removal of a certificate keeps the certificate as it was, so its staged addition in another role is dropped too.
 * While a certificate file is read, the profile cannot be saved, since the certificate would be left out.
 */
@OptIn(ExperimentalTestApi::class)
class ProfileEditPanelTest : FunSpec({

	test("a list the builder compiles from the profile editor is staged into the profile, replacing one of its name") {
		val title = getString(Res.string.profileedit_trusted_lists_title)
		val build = getString(Res.string.customtl_build_button)
		val replaced = CustomTrustedListConfig(name = "corporate", source = "file:///C:/lists/old.xml")
		val kept = CustomTrustedListConfig(name = "partners", source = "https://tl.omnisign.test/partners.xml")
		val built = CustomTrustedListConfig(name = "corporate", source = "file:///C:/lists/corporate.xml")
		var staged = ProfileEditState(profileName = "work", customTrustedLists = listOf(replaced, kept))

		runComposeUiTest {
			setContent {
				LumoTheme {
					var state by remember { mutableStateOf(staged) }
					Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
						ProfileEditPanel(
							state = state,
							onFieldChange = { transform ->
								state = transform(state)
								staged = state
							},
							onSave = {},
							onBuildTl = { register -> register(built) },
						)
					}
				}
			}
			onNodeWithText(title).performScrollTo().performClick()
			onNodeWithText(build).performScrollTo().performClick()
		}

		staged.customTrustedLists shouldBe listOf(kept, built)
	}

	test("undoing a certificate's removal from the profile drops its staged addition in another role") {
		val title = getString(Res.string.profileedit_trusted_certs_title)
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
		var staged = ProfileEditState(
			profileName = "work",
			trustedCertificates = listOf(kept),
			pendingTrustedCertAdds = listOf(readded, other),
			pendingTrustedCertRemovals = setOf("sha256-kept"),
		)

		runComposeUiTest {
			setContent {
				LumoTheme {
					var state by remember { mutableStateOf(staged) }
					Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
						ProfileEditPanel(
							state = state,
							onFieldChange = { transform ->
								state = transform(state)
								staged = state
							},
							onSave = {},
						)
					}
				}
			}
			onNodeWithText(title).performScrollTo().performClick()
			onNodeWithContentDescription(undo).performScrollTo().performClick()
			waitForIdle()
		}

		staged.pendingTrustedCertRemovals.shouldBeEmpty()
		staged.pendingTrustedCertAdds shouldBe listOf(other)
	}

	test("trusted certificates that cannot be read are reported in place of the list, not counted as none") {
		val title = getString(Res.string.profileedit_trusted_certs_title)
		val none = getString(Res.string.trustedcerts_empty)
		val failure = getString(Res.string.err_truststore_operation_failed)
		val pending = PendingTrustedCert(
			"other.pem", TrustedCertificateType.CA, byteArrayOf(2), "sha256-other", "CN=Other CA",
			Instant.parse("2030-01-01T00:00:00Z"),
		)
		val unread = ProfileEditState(
			profileName = "work",
			trustedCertsReadError = LocalizableText.of(MessageKey.TRUSTSTORE_OPERATION_FAILED),
			pendingTrustedCertAdds = listOf(pending),
		)

		for (readOnly in listOf(false, true)) for (state in listOf(unread, ProfileEditState(profileName = "work"))) {
			val unreadable = state === unread
			runComposeUiTest {
				setContent {
					LumoTheme {
						Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
							ProfileEditPanel(state = state, onFieldChange = {}, onSave = {}, readOnly = readOnly)
						}
					}
				}
				onAllNodes(hasText("(0)") and hasText(title)).assertCountEquals(if (unreadable) 0 else 1)
				onAllNodes(hasText("(1)") and hasText(title)).assertCountEquals(0)
				onNodeWithText(title).performScrollTo().performClick()
				waitForIdle()

				onAllNodesWithText(failure).assertCountEquals(if (unreadable) 1 else 0)
				onAllNodesWithText(none).assertCountEquals(if (unreadable) 0 else 1)
				onAllNodesWithText("CN=Other CA").assertCountEquals(if (unreadable && !readOnly) 1 else 0)
			}
		}
	}

	test("what is typed into the profile's password field becomes the password edited, exactly as typed") {
		val password = getString(Res.string.label_password)
		var edited = ProfileEditState(profileName = "work", timestampEnabled = true)

		runComposeUiTest {
			setContent {
				LumoTheme {
					var state by remember { mutableStateOf(edited) }
					Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
						ProfileEditPanel(
							state = state,
							onFieldChange = { transform ->
								state = transform(state)
								edited = state
							},
							onSave = {},
						)
					}
				}
			}
			onNode(hasSetTextAction() and hasText(password)).performScrollTo().performTextInput(" Řeřicha € ")
			waitForIdle()
		}

		edited.timestampPassword shouldBe Sensitive(" Řeřicha € ")
	}

	test("the profile's timestamp server warns that a plain http server with a username gets the password in clear") {
		val warning = getString(Res.string.warning_timestamp_password_in_clear)
		var state by mutableStateOf(
			ProfileEditState(
				profileName = "work",
				timestampEnabled = true,
				timestampUrl = "http://tsa.example.com/tsr",
				timestampUsername = "alice",
			)
		)

		runComposeUiTest {
			setContent {
				LumoTheme {
					Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
						ProfileEditPanel(state = state, onFieldChange = {}, onSave = {})
					}
				}
			}
			onNodeWithText(warning).assertExists()

			state = state.copy(timestampUrl = "https://tsa.example.com/tsr")
			waitForIdle()
			onNodeWithText(warning).assertDoesNotExist()
		}
	}

	test("while a certificate file is read, the profile cannot be saved, unless the section is closed meanwhile") {
		val title = getString(Res.string.profileedit_trusted_certs_title)
		val save = getString(Res.string.action_save)
		val add = getString(Res.string.trustedcerts_cd_add)
		val label = getString(Res.string.trustedcerts_label_certificate_file)
		val reads = List(2) { CompletableDeferred<ByteArray?>() }
		val waiting = reads.iterator()
		val events = mutableListOf<String>()
		mockkStatic(::readCertificateFileBytesFromPath)
		try {
			coEvery { readCertificateFileBytesFromPath("ca.pem") } coAnswers { waiting.next().await() }
			runComposeUiTest {
				setContent {
					LumoTheme {
						Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
							ProfileEditPanel(
								state = ProfileEditState(profileName = "work", trustedCertsAvailable = true),
								onFieldChange = {},
								onSave = { events += "saved" },
								onStageTrustedCert = { _, _, _ -> events += "staged" },
							)
						}
					}
				}
				onNodeWithText(title).performScrollTo().performClick()
				onNode(hasSetTextAction() and hasText(label)).performScrollTo().performTextInput("ca.pem")
				onNodeWithContentDescription(add).performScrollTo().performClick()
				onNodeWithText(save).performScrollTo().assertIsNotEnabled().performClick()
				waitForIdle()
				events.shouldBeEmpty()

				reads.first().complete(byteArrayOf(1))
				waitUntil(timeoutMillis = 5_000) { events.isNotEmpty() }
				onNodeWithText(save).performScrollTo().assertIsEnabled().performClick()
				waitForIdle()
				events shouldBe listOf("staged", "saved")

				onNode(hasSetTextAction() and hasText(label)).performScrollTo().performTextInput("ca.pem")
				onNodeWithContentDescription(add).performScrollTo().performClick()
				onNodeWithText(save).performScrollTo().assertIsNotEnabled()
				onNodeWithText(title).performScrollTo().performClick()
				waitForIdle()
				onNodeWithText(save).performScrollTo().assertIsEnabled()
			}
		} finally {
			unmockkStatic(::readCertificateFileBytesFromPath)
		}
	}
})
