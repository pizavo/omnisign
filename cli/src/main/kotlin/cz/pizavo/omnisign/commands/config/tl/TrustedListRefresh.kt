package cz.pizavo.omnisign.commands.config.tl

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import cz.pizavo.omnisign.data.preferences.loadFormatPreferences
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.trust.TrustedListRefreshFailure
import cz.pizavo.omnisign.domain.model.trust.UnrefreshedTrustedList
import cz.pizavo.omnisign.domain.model.value.formatDateTime
import cz.pizavo.omnisign.domain.port.TrustedListRefreshPort
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand that forces an immediate online refresh of every trusted list
 * (EU LOTL plus every custom list) into the shared on-disk cache.
 *
 * Useful as a maintenance step so subsequent CLI validations — and a running
 * desktop app, on its next cycle — start from a freshly refreshed cache instead
 * of paying the download on a validation's critical path.
 *
 * When a list could not be refreshed, or the refresh could not run at all, the command
 * says so and why on stderr and exits with status 1. A list that a refreshed list points to, such as a
 * member-state list of the EU LOTL, and that could not be downloaded is named in a warning on
 * stderr instead, without changing the exit status, since its last downloaded copy is still used.
 * So is one that was downloaded but cannot be used, because its signature could not be verified or its
 * content is no trusted list, with that reason, since the list pointing to it was refreshed.
 */
class TrustedListRefresh : CliktCommand(name = "refresh"), KoinComponent {
	private val refreshPort: TrustedListRefreshPort by inject()

	override fun help(context: Context): String =
		"Refresh the EU LOTL and custom trusted lists now (updates the shared cache)"

	override fun run(): Unit = runBlocking {
		echo("Refreshing trusted lists…")
		val failure = try {
			refreshPort.refreshNow()
		} catch (e: Exception) {
			echo("❌ Could not refresh the trusted lists: ${e.message ?: e::class.simpleName}", err = true)
			throw ProgramResult(1)
		}
		warnAboutUndownloaded(refreshPort.undownloadedLists.value)
		warnAboutUnusable(refreshPort.unusableLists.value)
		failure?.let { reportFailure(it) }
		val at = refreshPort.lastRefreshAt.value
		val dateFormat = loadFormatPreferences().dateFormat
		echo("✅ Trusted lists refreshed${at?.let { " at ${it.formatDateTime(dateFormat = dateFormat)}" } ?: ""}.")
	}

	/**
	 * Name on stderr the lists at [hosts], which the refresh could not download though it refreshed
	 * the list pointing to them, one on a line of its own when there are several. Prints nothing when
	 * [hosts] is empty.
	 */
	private fun warnAboutUndownloaded(hosts: List<String>) {
		when (hosts.size) {
			0 -> return
			1 -> echo(
				"⚠️ The trusted list at ${hosts.single()} could not be downloaded. " +
					"Validations use its last downloaded copy, if any.",
				err = true,
			)
			else -> {
				echo(
					"⚠️ ${hosts.size} trusted lists could not be downloaded. " +
						"Validations use their last downloaded copies, if any:",
					err = true,
				)
				hosts.forEach { echo("  • $it", err = true) }
			}
		}
	}

	/**
	 * Print each of [warnings] on a line of its own on stderr. Each names the lists that the refresh
	 * downloaded but could not use for one reason, which it gives.
	 */
	private fun warnAboutUnusable(warnings: List<LocalizableText>) {
		warnings.forEach { echo("⚠️ ${it.english()}", err = true) }
	}

	/**
	 * Name the lists in [failure] on stderr, each with the reason it could not be refreshed, and end
	 * the command with status 1.
	 */
	private fun reportFailure(failure: TrustedListRefreshFailure): Nothing {
		when (failure) {
			is TrustedListRefreshFailure.EuLotl ->
				echo("❌ The $EU_LOTL_NAME could not be refreshed: ${failure.reason}", err = true)
			is TrustedListRefreshFailure.CustomList ->
				echo("❌ The trusted list '${failure.name}' could not be refreshed: ${failure.reason}", err = true)
			is TrustedListRefreshFailure.EuLotlAndOthers ->
				reportSeveral(listOf(UnrefreshedTrustedList(EU_LOTL_NAME, failure.reason)) + failure.lists)
			is TrustedListRefreshFailure.Multiple -> reportSeveral(failure.lists)
		}
		throw ProgramResult(1)
	}

	/**
	 * Say on stderr how many lists could not be refreshed, then name each of [lists] with its reason
	 * on a line of its own.
	 */
	private fun reportSeveral(lists: List<UnrefreshedTrustedList>) {
		echo("❌ ${lists.size} trusted lists could not be refreshed:", err = true)
		lists.forEach { echo("  • ${it.name}: ${it.reason}", err = true) }
	}

	private companion object {
		/** The name of the EU list of trusted lists in what the command prints. */
		const val EU_LOTL_NAME = "EU list of trusted lists (LOTL)"
	}
}
