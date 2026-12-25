package cz.pizavo.omnisign.ui.model

import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import io.kotest.core.spec.style.FunSpec
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.settings_error_proxy_bypass_invalid
import omnisign.composeapp.generated.resources.settings_error_proxy_host_invalid
import omnisign.composeapp.generated.resources.settings_error_proxy_password_needs_username
import omnisign.composeapp.generated.resources.settings_error_proxy_password_not_kept
import omnisign.composeapp.generated.resources.settings_error_proxy_port_invalid
import omnisign.composeapp.generated.resources.settings_error_reason_unknown
import omnisign.composeapp.generated.resources.settings_error_scheduler_log_file_not_absolute
import omnisign.composeapp.generated.resources.settings_error_scheduler_removal_failed
import omnisign.composeapp.generated.resources.settings_error_title_bar_not_saved
import org.jetbrains.compose.resources.getString

/**
 * UI tests for [resolve], which turns a [SettingsError] into the text the settings dialog shows.
 */
@OptIn(ExperimentalTestApi::class)
class SettingsErrorTest : FunSpec({

	test("a scheduler log file that is not an absolute path reads as the message that says why") {
		val message = getString(Res.string.settings_error_scheduler_log_file_not_absolute)
		runComposeUiTest {
			setContent { BasicText(SettingsError.SchedulerLogFileNotAbsolute.resolve()) }

			onNodeWithText(message).assertExists()
		}
	}

	test("a title bar choice that was not saved reads as the message that says so") {
		val message = getString(Res.string.settings_error_title_bar_not_saved)
		runComposeUiTest {
			setContent { BasicText(SettingsError.TitleBarNotSaved.resolve()) }

			onNodeWithText(message).assertExists()
		}
	}

	test("a scheduler job that was not removed reads as the message with the reason, or with that none is known") {
		val unknown = getString(Res.string.settings_error_reason_unknown)
		for ((reason, shown) in listOf("Access is denied." to "Access is denied.", null to unknown)) {
			val message = getString(Res.string.settings_error_scheduler_removal_failed, shown)
			runComposeUiTest {
				setContent { BasicText(SettingsError.SchedulerRemovalFailed(reason).resolve()) }

				onNodeWithText(message).assertExists()
			}
		}
	}

	test("each proxy field a save refuses reads as the message that says why, a bypass entry named in it") {
		val messages = mapOf(
			SettingsError.ProxyHostInvalid to getString(Res.string.settings_error_proxy_host_invalid),
			SettingsError.ProxyPortInvalid to getString(Res.string.settings_error_proxy_port_invalid),
			SettingsError.ProxyBypassInvalid("http://bad") to
				getString(Res.string.settings_error_proxy_bypass_invalid, "http://bad"),
			SettingsError.ProxyPasswordNeedsUsername to
				getString(Res.string.settings_error_proxy_password_needs_username),
			SettingsError.ProxyPasswordNotKept to getString(Res.string.settings_error_proxy_password_not_kept),
		)

		messages.forEach { (error, message) ->
			runComposeUiTest {
				setContent { BasicText(error.resolve()) }

				onNodeWithText(message).assertExists()
			}
		}
	}
})
