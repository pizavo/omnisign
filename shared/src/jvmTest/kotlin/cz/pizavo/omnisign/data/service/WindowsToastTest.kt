package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.util.Locale

/**
 * Verifies the scenario and the button of the toasts [WindowsNotificationService] builds: a critical one is a
 * reminder with a button that dismisses it, without which Windows treats a reminder as any other toast and takes it
 * off the screen after a few seconds, and the button's label is in the user's language.
 *
 * No test starts a process: each reads the toast from the process the service would start, and the one that calls
 * [WindowsNotificationService.notify] gives it a runner that only keeps that process. The rest of the toast, and what
 * PowerShell makes of it, is in [WindowsNotificationServiceTest].
 */
class WindowsToastTest : FunSpec({

	/** The toast's XML that [process] carries. */
	fun xmlOf(process: ProcessBuilder): String =
		process.environment()[WindowsNotificationService.TOAST_XML_VARIABLE].orEmpty()

	/** The XML of a toast of [urgency] from [service]. */
	fun toast(urgency: NotificationUrgency, service: WindowsNotificationService): String =
		xmlOf(service.toastProcess("Title", "Body", urgency, null))

	/** Run [block] on a computer set to [languageTag], and put the former locales back. */
	fun withLocale(languageTag: String, block: () -> Unit) {
		val former = Locale.getDefault()
		val display = Locale.getDefault(Locale.Category.DISPLAY)
		val format = Locale.getDefault(Locale.Category.FORMAT)
		Locale.setDefault(Locale.forLanguageTag(languageTag))
		try {
			block()
		} finally {
			Locale.setDefault(former)
			Locale.setDefault(Locale.Category.DISPLAY, display)
			Locale.setDefault(Locale.Category.FORMAT, format)
		}
	}

	/** The end of a toast with a button labelled [label] that dismisses it. */
	fun dismissButton(label: String): String =
		"</visual><actions><action activationType='system' arguments='dismiss' content='$label'/></actions></toast>"

	test("a critical toast is a reminder with a button that dismisses it, so that it stays on screen until then") {
		val xml = toast(NotificationUrgency.CRITICAL, WindowsNotificationService(dismissLabel = { "Dismiss" }))

		xml shouldStartWith "<toast scenario='reminder'><visual>"
		xml shouldEndWith dismissButton("Dismiss")
	}

	test("a low or normal toast takes the default scenario and has no button") {
		listOf(NotificationUrgency.LOW, NotificationUrgency.NORMAL).forEach { urgency ->
			val xml = toast(urgency, WindowsNotificationService(dismissLabel = { "Dismiss" }))

			xml shouldStartWith "<toast scenario='default'><visual>"
			xml shouldEndWith "</visual></toast>"
			xml shouldNotContain "action"
		}
	}

	test("the button's label cannot end the attribute it stands in") {
		toast(NotificationUrgency.CRITICAL, WindowsNotificationService(dismissLabel = { "OK' <&>" })) shouldEndWith
			dismissButton("OK&apos; &lt;&amp;&gt;")
	}

	test("the button's label is in the user's language, English standing in for one without a translation") {
		val service = WindowsNotificationService()

		mapOf("en" to "Dismiss", "cs-CZ" to "Zavřít", "sk-SK" to "Zavrieť", "de-DE" to "Dismiss")
			.forEach { (languageTag, label) ->
				withLocale(languageTag) {
					toast(NotificationUrgency.CRITICAL, service) shouldEndWith dismissButton(label)
				}
			}
	}

	test("notify hands over a critical toast with its button") {
		val folder = tempdir().toPath()
		val started = mutableListOf<ProcessBuilder>()
		val service = WindowsNotificationService(
			iconDirectory = { folder },
			run = { process -> started += process },
			dismissLabel = { "Dismiss" },
		)

		service.notify("Title", "Body", NotificationUrgency.CRITICAL)

		xmlOf(started.single()) shouldBe
			"<toast scenario='reminder'><visual><binding template='ToastGeneric'><text>Title</text><text>Body</text>" +
			"</binding>" + dismissButton("Dismiss")
	}
})
