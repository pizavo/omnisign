package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import java.util.Locale

/**
 * Verifies the script with which [MacOsNotificationService] shows a notification: a critical one says in a subtitle,
 * in the user's language, that the user has to act, any other has no subtitle, and no text can end the string it
 * stands in.
 *
 * No test starts a process: each reads the script from the process the service would start, and none calls
 * [MacOsNotificationService.notify], which would start it.
 */
class MacOsNotificationServiceTest : FunSpec({

	/** The command that shows a notification of [title] and [body] from [service]. */
	fun command(
		service: MacOsNotificationService,
		urgency: NotificationUrgency,
		title: String = "Title",
		body: String = "Body",
	): List<String> = service.notificationProcess(title, body, urgency).command()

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

	test("a critical notification says in its subtitle that the user has to act") {
		command(MacOsNotificationService { "Act now" }, NotificationUrgency.CRITICAL) shouldContainExactly listOf(
			"osascript", "-e", """display notification "Body" with title "Title" subtitle "Act now"""",
		)
	}

	test("a low or normal notification has no subtitle, as its title names the app") {
		listOf(NotificationUrgency.LOW, NotificationUrgency.NORMAL).forEach { urgency ->
			command(MacOsNotificationService { "Act now" }, urgency) shouldContainExactly listOf(
				"osascript", "-e", """display notification "Body" with title "Title"""",
			)
		}
	}

	test("a quote or a backslash in a text does not end the string it stands in") {
		command(
			MacOsNotificationService { """sub\"title""" },
			NotificationUrgency.CRITICAL,
			title = """Job "a\b"""",
			body = """C:\docs "x"""",
		) shouldContainExactly listOf(
			"osascript",
			"-e",
			"""display notification "C:\\docs \"x\"" with title "Job \"a\\b\"" subtitle "sub\\\"title"""",
		)
	}

	test("the subtitle is in the user's language, English standing in for one without a translation") {
		val service = MacOsNotificationService()

		mapOf(
			"en" to "⚠ Action required",
			"cs-CZ" to "⚠ Je třeba zasáhnout",
			"sk-SK" to "⚠ Je potrebné zasiahnuť",
			"de-DE" to "⚠ Action required",
		).forEach { (languageTag, subtitle) ->
			withLocale(languageTag) {
				command(service, NotificationUrgency.CRITICAL) shouldContainExactly listOf(
					"osascript", "-e", """display notification "Body" with title "Title" subtitle "$subtitle"""",
				)
			}
		}
	}
})
