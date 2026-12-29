package cz.pizavo.omnisign.ui.model

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.settingscat_network
import omnisign.composeapp.generated.resources.settingscat_network_desc
import omnisign.composeapp.generated.resources.settingscat_proxy
import omnisign.composeapp.generated.resources.settingscat_proxy_desc
import org.jetbrains.compose.resources.getString

/**
 * Unit tests for [SettingsCategory] enum, focusing on the Appearance group
 * added for the Linux native-title-bar toggle, the Network group that holds the proxy, and the
 * Validation group, whose entry for expiring algorithms stands below the policy it is about.
 */
@OptIn(ExperimentalTestApi::class)
class SettingsCategoryTest : FunSpec({

	test("Appearance is a top-level group") {
		SettingsCategory.Appearance.parent shouldBe null
		SettingsCategory.Appearance.isGroup shouldBe true
	}

	test("WindowTitleBar is a child of Appearance") {
		SettingsCategory.WindowTitleBar.parent shouldBe SettingsCategory.Appearance
	}

	test("Appearance children contains WindowTitleBar") {
		SettingsCategory.Appearance.children shouldContain SettingsCategory.WindowTitleBar
		SettingsCategory.Appearance.children shouldHaveSize 1
	}

	test("groups list includes Appearance") {
		SettingsCategory.groups shouldContain SettingsCategory.Appearance
	}

	test("WindowTitleBar is not a group") {
		SettingsCategory.WindowTitleBar.isGroup shouldBe false
		SettingsCategory.WindowTitleBar.children shouldHaveSize 0
	}

	test("Network and Proxy are named and described in the navigation") {
		val texts = listOf(
			getString(Res.string.settingscat_network),
			getString(Res.string.settingscat_network_desc),
			getString(Res.string.settingscat_proxy),
			getString(Res.string.settingscat_proxy_desc),
		)
		runComposeUiTest {
			setContent {
				Column {
					listOf(SettingsCategory.Network, SettingsCategory.Proxy).forEach { category ->
						BasicText(category.label(readOnly = false))
						BasicText(category.description(readOnly = false))
					}
				}
			}

			texts.forEach { onNodeWithText(it).assertExists() }
		}
	}

	test("Validation holds the policy, what the user changes about its dates, and what is trusted beside it") {
		SettingsCategory.Validation.children shouldBe listOf(
			SettingsCategory.ValidationPolicy,
			SettingsCategory.AlgorithmExpiry,
			SettingsCategory.TrustedCertificates,
			SettingsCategory.CustomTrustedLists,
		)
	}

	test("Network is a top-level group that holds the proxy alone") {
		SettingsCategory.Network.parent shouldBe null
		SettingsCategory.groups shouldContain SettingsCategory.Network
		SettingsCategory.Network.children shouldBe listOf(SettingsCategory.Proxy)
		SettingsCategory.Proxy.isGroup shouldBe false
	}
})

