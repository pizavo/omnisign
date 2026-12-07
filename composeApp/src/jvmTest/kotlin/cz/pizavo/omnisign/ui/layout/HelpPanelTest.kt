package cz.pizavo.omnisign.ui.layout

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import cz.pizavo.omnisign.ui.platform.FailureReportingUriHandler
import cz.pizavo.omnisign.ui.toast.ToastService
import cz.pizavo.omnisign.ui.toast.ToastText
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.externallink_toast_open_failed
import omnisign.composeapp.generated.resources.help_cd_open_documentation
import omnisign.composeapp.generated.resources.help_cd_open_github_repository
import org.jetbrains.compose.resources.getString
import java.io.IOException

/**
 * UI tests for [HelpPanel]'s link buttons under the [FailureReportingUriHandler] the shell provides: a link the
 * platform cannot open is named in a toast, and the click goes no further.
 */
@OptIn(ExperimentalTestApi::class)
class HelpPanelTest : FunSpec({

	test("the repository and documentation buttons name a link the platform cannot open in a toast") {
		val toasts = ToastService()
		val failing = object : UriHandler {
			override fun openUri(uri: String) {
				throw IOException("Failed to show URI:$uri")
			}
		}
		val repository = getString(Res.string.help_cd_open_github_repository)
		val documentation = getString(Res.string.help_cd_open_documentation)
		val shown = mutableListOf<ToastText?>()
		runComposeUiTest {
			setContent {
				CompositionLocalProvider(LocalUriHandler provides FailureReportingUriHandler(failing, toasts)) {
					Column { HelpPanel(debugLoggingEnabled = false, onDebugLoggingChange = {}) }
				}
			}

			onNodeWithContentDescription(repository).performClick()
			shown += toasts.active.value?.message?.text
			onNodeWithContentDescription(documentation).performClick()
			shown += toasts.active.value?.message?.text
		}

		shown shouldBe listOf(
			ToastText.Resource(Res.string.externallink_toast_open_failed, listOf("https://github.com/pizavo/omnisign")),
			ToastText.Resource(Res.string.externallink_toast_open_failed, listOf("https://pizavo.github.io/omnisign/")),
		)
	}
})
