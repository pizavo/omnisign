package cz.pizavo.omnisign.packaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import org.w3c.dom.Element
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.Path
import kotlin.io.path.inputStream

/**
 * Verifies that the install scope dialog of the CLI's Windows installer, `src/main/jpackage/win/ui.wxf`,
 * puts the CLI in the folder that `windowsInstallSubdir` in the build script names.
 *
 * The dialog sets `INSTALLDIR` when the user picks a scope, which replaces the folder jpackage's
 * `--install-dir` chose. While it named `omnisign` instead of `omnisign-cli`, every interactive install
 * went into the desktop app's folder, and uninstalling either app removed the other. Since the installer
 * no longer shows WiX's folder page, whose Next button applied `INSTALLDIR` with a SetTargetPath event,
 * the scope dialog's Next button applies it itself. The `test` task passes the folder name and the
 * dialog's path, relative to the project directory the tests run in, as system properties.
 */
class WindowsInstallScopeDialogTest : FunSpec({

	val wixNamespace = "http://wixtoolset.org/schemas/v4/wxs"

	/** Return the system property [name], which the `test` task in the build script sets. */
	fun testProperty(name: String): String =
		checkNotNull(System.getProperty(name)) { "$name is not set; run the test through the Gradle test task" }

	/** Return the `Publish` elements of the WiX fragment [ui]. */
	fun publishes(ui: Path): List<Element> {
		val document = ui.inputStream().use {
			DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(it)
		}
		val publishes = document.getElementsByTagNameNS(wixNamespace, "Publish")
		return (0 until publishes.length).map { publishes.item(it) as Element }
	}

	/**
	 * Return the condition and the value of each `Publish` element in the WiX fragment [ui] that sets
	 * `INSTALLDIR`.
	 */
	fun installDirPublishes(ui: Path): List<Pair<String, String>> =
		publishes(ui)
			.filter { it.getAttribute("Property") == "INSTALLDIR" }
			.map { it.getAttribute("Condition") to it.getAttribute("Value") }

	/**
	 * Return the steps the scope dialog's Next button in the WiX fragment [ui] takes, in the order of their
	 * `Order` attributes: the name of each property it sets, and each event it publishes with its value. A
	 * step that several `Publish` elements take under different conditions is listed once.
	 */
	fun scopeNextSteps(ui: Path): List<String> =
		publishes(ui)
			.filter { publish ->
				val control = publish.parentNode as Element
				val dialog = control.parentNode as Element
				control.getAttribute("Id") == "Next" && dialog.getAttribute("Id") == "OmniSignScopeDlg"
			}
			.sortedBy { it.getAttribute("Order").toInt() }
			.map { publish ->
				publish.getAttribute("Property").ifEmpty {
					"${publish.getAttribute("Event")} ${publish.getAttribute("Value")}"
				}
			}
			.distinct()

	test("both install scopes put the CLI in the folder the build script gives jpackage") {
		val subdir = testProperty("omnisign.test.windowsInstallSubdir")
		val ui = Path(testProperty("omnisign.test.windowsInstallerUi"))

		installDirPublishes(ui) shouldContainExactlyInAnyOrder listOf(
			"INSTALL_SCOPE = \"perMachine\"" to "[ProgramFiles64Folder]$subdir",
			"INSTALL_SCOPE = \"perUser\"" to "[LocalAppDataFolder]$subdir",
		)
	}

	test("the scope dialog applies the folder it sets before it opens the ready dialog") {
		val ui = Path(testProperty("omnisign.test.windowsInstallerUi"))

		scopeNextSteps(ui) shouldContainExactly listOf(
			"MSIINSTALLPERUSER",
			"INSTALLDIR",
			"SetTargetPath INSTALLDIR",
			"NewDialog VerifyReadyDlg",
		)
	}
})
