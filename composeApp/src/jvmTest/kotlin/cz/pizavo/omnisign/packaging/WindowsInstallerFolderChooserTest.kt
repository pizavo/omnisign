package cz.pizavo.omnisign.packaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that the desktop app's Windows installers offer no folder chooser, so that they always install the app
 * into `%LOCALAPPDATA%\Programs\OmniSign`.
 *
 * jpackage's chooser installs the app straight into the folder the user picks, without a folder of the app's own
 * inside it, and the installer deletes its install folder with everything in it when the app is uninstalled, as an
 * upgrade does to the previous version first. A user who picked Documents lost it at the next upgrade. Compose's
 * `dirChooser` setting, which hands jpackage `--win-dir-chooser` when it is `true`, is `true` unless the build script
 * sets it to `false`, so leaving the setting out brings the chooser back. The `jvmTest` task passes the setting as a
 * system property.
 */
class WindowsInstallerFolderChooserTest : FunSpec({

	test("the Windows installers offer no folder chooser") {
		val dirChooser = checkNotNull(System.getProperty("omnisign.test.windowsDirChooser")) {
			"omnisign.test.windowsDirChooser is not set; run the test through the Gradle jvmTest task"
		}

		dirChooser shouldBe "false"
	}
})
