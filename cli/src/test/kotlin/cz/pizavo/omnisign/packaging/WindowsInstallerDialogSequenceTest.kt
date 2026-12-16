package cz.pizavo.omnisign.packaging

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import org.w3c.dom.Document
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.Path
import kotlin.io.path.inputStream

/**
 * Verifies the order in which the CLI's Windows installer shows its dialogs on a first install, by walking the
 * NewDialog events that `src/main/jpackage/win/ui.wxf` publishes together with those of WiX's `WixUI_InstallDir`.
 *
 * When a button publishes several NewDialog events whose conditions hold, the installer opens the one with the
 * highest order. `ui.wxf` uses order 6 to put its install scope dialog into WixUI's sequence. While it did that on
 * the welcome dialog's Next button, it outranked WixUI's step to the licence dialog, so the licence passed to
 * jpackage was never shown or accepted. It also uses order 6 to leave out WixUI's folder page, `InstallDirDlg`,
 * which installed the CLI straight into the folder picked, a folder every uninstall and upgrade deletes with
 * everything in it. The `test` task passes the path of `ui.wxf`, relative to the project directory the tests run
 * in, as a system property.
 */
class WindowsInstallerDialogSequenceTest : FunSpec({

	/**
	 * A NewDialog event: pressing [control] on [dialog] opens [target] when [condition] holds, unless an event of the
	 * same button with a higher [order] holds too.
	 */
	data class NewDialogEvent(
		val dialog: String,
		val control: String,
		val target: String,
		val condition: String,
		val order: Int,
	)

	/**
	 * The NewDialog events of `WixUI_InstallDir` on the buttons `ui.wxf` changes and on the folder page it leaves
	 * out, as WiX 6 writes them into the installer's ControlEvent table. An event without an `Order` attribute has
	 * order 1, the default of a `Publish` element under a `UI` element.
	 */
	val wixUiInstallDirEvents = listOf(
		NewDialogEvent("WelcomeDlg", "Next", "LicenseAgreementDlg", "NOT Installed", 1),
		NewDialogEvent("WelcomeDlg", "Next", "VerifyReadyDlg", "Installed AND PATCH", 1),
		NewDialogEvent("LicenseAgreementDlg", "Back", "WelcomeDlg", "1", 1),
		NewDialogEvent("LicenseAgreementDlg", "Next", "InstallDirDlg", "LicenseAccepted = \"1\"", 1),
		NewDialogEvent("InstallDirDlg", "Back", "LicenseAgreementDlg", "1", 1),
		NewDialogEvent("InstallDirDlg", "Next", "VerifyReadyDlg", "1", 4),
		NewDialogEvent("VerifyReadyDlg", "Back", "InstallDirDlg", "NOT Installed", 1),
		NewDialogEvent("VerifyReadyDlg", "Back", "MaintenanceTypeDlg", "Installed AND NOT PATCH", 2),
		NewDialogEvent("VerifyReadyDlg", "Back", "WelcomeDlg", "Installed AND PATCH", 2),
	)

	/**
	 * Return the order of [publish]: its `Order` attribute, or else the default the WiX compiler gives it, which is
	 * one more than the order of the previous `Publish` element of the same `Control` element, and 1 under a `UI`
	 * element.
	 */
	fun orderOf(publish: Element): Int {
		publish.getAttribute("Order").takeIf { it.isNotEmpty() }?.let { return it.toInt() }
		if ((publish.parentNode as Element).localName != "Control") return 1
		val previous = generateSequence(publish.previousSibling) { it.previousSibling }
			.filterIsInstance<Element>()
			.firstOrNull { it.localName == "Publish" }
		return if (previous == null) 1 else orderOf(previous) + 1
	}

	/** Return `ui.wxf`, parsed, from the path the `test` task passes in. */
	fun installerUi(): Document {
		val ui = checkNotNull(System.getProperty("omnisign.test.windowsInstallerUi")) {
			"omnisign.test.windowsInstallerUi is not set; run the test through the Gradle test task"
		}
		return Path(ui).inputStream().use {
			DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(it)
		}
	}

	/** Return the NewDialog events that the WiX fragment [document] publishes. */
	fun publishedEvents(document: Document): List<NewDialogEvent> {
		val wixNamespace = "http://wixtoolset.org/schemas/v4/wxs"
		val publishes = document.getElementsByTagNameNS(wixNamespace, "Publish")
		return (0 until publishes.length)
			.map { publishes.item(it) as Element }
			.filter { it.getAttribute("Event") == "NewDialog" }
			.map { publish ->
				val control = (publish.parentNode as Element).takeIf { it.localName == "Control" }
				val dialog = control?.parentNode as Element?
				NewDialogEvent(
					dialog = dialog?.getAttribute("Id") ?: publish.getAttribute("Dialog"),
					control = control?.getAttribute("Id") ?: publish.getAttribute("Control"),
					target = publish.getAttribute("Value"),
					condition = publish.getAttribute("Condition"),
					order = orderOf(publish),
				)
			}
	}

	/** Return the NewDialog events of the installer's first-install dialogs: WixUI's and those of `ui.wxf`. */
	fun installerEvents(): List<NewDialogEvent> = wixUiInstallDirEvents + publishedEvents(installerUi())

	/**
	 * Return whether [condition] holds on a first install, with the licence accepted when [licenceAccepted] is
	 * true. A condition without a value here fails the spec, so that each new one is given its value on purpose.
	 */
	fun holdsOnFirstInstall(condition: String, licenceAccepted: Boolean): Boolean = when (condition) {
		"", "1", "NOT Installed" -> true
		"Installed AND PATCH", "Installed AND NOT PATCH" -> false
		"LicenseAccepted = \"1\"" -> licenceAccepted
		else -> error("The spec has no value for the condition '$condition' on a first install; add one")
	}

	/**
	 * Return the dialog that pressing [control] on [dialog] opens among [events], or `null` when none of its
	 * events' conditions hold. Fails when the events of the highest order open different dialogs, since the
	 * installer runs events of the same order in no defined order.
	 */
	fun press(
		events: List<NewDialogEvent>,
		dialog: String,
		control: String,
		licenceAccepted: Boolean = true,
	): String? {
		val live = events.filter {
			it.dialog == dialog && it.control == control && holdsOnFirstInstall(it.condition, licenceAccepted)
		}
		val highest = live.maxOfOrNull { it.order } ?: return null
		val targets = live.filter { it.order == highest }.map { it.target }.distinct()
		check(targets.size == 1) { "$control on $dialog opens one of $targets, all of order $highest" }
		return targets.single()
	}

	/**
	 * Return the dialogs shown from [start] on, pressing [control] on each, until [end] opens, a dialog opens a
	 * second time, or none opens.
	 */
	fun walk(start: String, control: String, end: String): List<String> {
		val events = installerEvents()
		val shown = mutableListOf(start)
		while (shown.last() != end) {
			val next = press(events, shown.last(), control) ?: break
			val repeated = next in shown
			shown += next
			if (repeated) break
		}
		return shown
	}

	/**
	 * Return the dialogs a first install can show with the licence accepted: the welcome dialog and every dialog
	 * that pressing a button of [events] on one of them opens.
	 */
	fun reachableDialogs(events: List<NewDialogEvent>): Set<String> {
		val reached = mutableSetOf("WelcomeDlg")
		val pending = ArrayDeque(reached)
		while (pending.isNotEmpty()) {
			val dialog = pending.removeFirst()
			events.filter { it.dialog == dialog }
				.map { it.control }
				.distinct()
				.mapNotNull { press(events, dialog, it) }
				.filter { reached.add(it) }
				.forEach { pending.addLast(it) }
		}
		return reached
	}

	test("Next leads from the welcome dialog through the licence and the install scope to the ready dialog") {
		walk("WelcomeDlg", "Next", "VerifyReadyDlg") shouldContainExactly listOf(
			"WelcomeDlg", "LicenseAgreementDlg", "OmniSignScopeDlg", "VerifyReadyDlg",
		)
	}

	test("Back leads from the ready dialog through the same dialogs to the welcome dialog") {
		walk("VerifyReadyDlg", "Back", "WelcomeDlg") shouldContainExactly listOf(
			"VerifyReadyDlg", "OmniSignScopeDlg", "LicenseAgreementDlg", "WelcomeDlg",
		)
	}

	test("Next on the licence dialog opens no dialog until the licence is accepted") {
		press(installerEvents(), "LicenseAgreementDlg", "Next", licenceAccepted = false).shouldBeNull()
	}

	test("no button of a first install opens the folder page") {
		reachableDialogs(installerEvents()) shouldContainExactlyInAnyOrder listOf(
			"WelcomeDlg", "LicenseAgreementDlg", "OmniSignScopeDlg", "VerifyReadyDlg",
		)
	}

	test("ui.wxf refers to no dialog that only jpackage's folder chooser adds") {
		val elements = installerUi().getElementsByTagName("*")
		val values = (0 until elements.length).flatMap { index ->
			val attributes = elements.item(index).attributes
			(0 until attributes.length).map { attributes.item(it).nodeValue }
		}

		values shouldNotContain "InstallDirNotEmptyDlg"
	}
})
