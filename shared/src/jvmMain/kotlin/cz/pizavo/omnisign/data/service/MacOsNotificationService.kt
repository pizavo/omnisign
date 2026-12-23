package cz.pizavo.omnisign.data.service

import java.util.Locale

/**
 * [OsNotificationService] for macOS using `osascript`.
 *
 * `display notification` knows no urgency level, so a notification of [NotificationUrgency.CRITICAL] says in a
 * subtitle that the user has to act. Any other has no subtitle, as its title names the app already.
 *
 * @param criticalSubtitle The subtitle of a critical notification, asked for with each one. Unless a spec gives
 * another, it is in the language of the default locale at that moment, as the text that [RenewalNotifier] gives
 * the notification is.
 */
class MacOsNotificationService(
	private val criticalSubtitle: () -> String = {
		renewalNotificationTexts(Locale.getDefault()).getString("actionRequired")
	},
) : OsNotificationService {
	
	override fun notify(title: String, body: String, urgency: NotificationUrgency) {
		try {
			notificationProcess(title, body, urgency)
				.inheritIO()
				.start()
				.waitFor()
		} catch (e: Exception) {
			System.err.println("omnisign: osascript notification failed: ${e.message}")
		}
	}

	/**
	 * The `osascript` process that shows a notification of [title] and [body], not yet started.
	 *
	 * @param title The notification's title.
	 * @param body The notification's text.
	 * @param urgency Urgency of the notification; [NotificationUrgency.CRITICAL] adds the [criticalSubtitle].
	 * @return The process, for [notify] to start.
	 */
	internal fun notificationProcess(title: String, body: String, urgency: NotificationUrgency): ProcessBuilder {
		val subtitle = if (urgency == NotificationUrgency.CRITICAL) " subtitle ${quoted(criticalSubtitle())}" else ""
		val script = "display notification ${quoted(body)} with title ${quoted(title)}$subtitle"
		return ProcessBuilder("osascript", "-e", script)
	}

	/** [text] as an AppleScript string, its backslashes and double quotes escaped so that none of them ends it. */
	private fun quoted(text: String): String =
		"\"${text.replace("\\", "\\\\").replace("\"", "\\\"")}\""
}
