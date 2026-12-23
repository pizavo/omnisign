package cz.pizavo.omnisign.packaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe

/**
 * Verifies the options jpackage builds the desktop app's Windows installers with, as far as an installed app relies on
 * them.
 *
 * The build script passes the options itself, so nothing else keeps them. Without its upgrade code, a new version is
 * installed beside the one that is there. With a folder chooser, jpackage installs the app straight into the folder the
 * user picks, without a folder of the app's own inside it, and the installer deletes its install folder with everything
 * in it when the app is uninstalled, as an upgrade does to the previous version first, so a user who picked Documents
 * lost it at the next upgrade. Without `--install-dir`, the app goes into the folder of its own logs, with the same
 * result. The `jvmTest` task passes the options as a system property.
 */
class WindowsInstallerOptionsTest : FunSpec({

	/** Return the options the build script gives jpackage for the MSI and the EXE. */
	fun options(): List<String> = checkNotNull(System.getProperty("omnisign.test.windowsJpackageArgs")) {
		"omnisign.test.windowsJpackageArgs is not set; run the test through the Gradle jvmTest task"
	}.split('|')

	/** Return the value that follows [option], which has to be given exactly once. */
	fun value(option: String): String {
		val options = options()
		options.count { it == option } shouldBe 1
		return options[options.indexOf(option) + 1]
	}

	test("the installers offer no folder chooser") {
		options() shouldNotContain "--win-dir-chooser"
	}

	test("the installers place the app in a folder of its own among the user's programs") {
		options() shouldContain "--win-per-user-install"
		value("--install-dir") shouldBe "Programs/OmniSign"
	}

	test("the installers carry the upgrade code of the published versions") {
		value("--win-upgrade-uuid") shouldBe "e479b089-886d-4bb1-94dd-b73837d17c2c"
	}

	test("the installers create the shortcuts of the published versions") {
		options() shouldContain "--win-shortcut"
		options() shouldContain "--win-menu"
		value("--win-menu-group") shouldBe "OmniSign"
	}
})
