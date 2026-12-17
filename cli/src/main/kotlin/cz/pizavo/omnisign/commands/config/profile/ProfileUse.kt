package cz.pizavo.omnisign.commands.config.profile

import arrow.core.getOrElse
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.domain.model.config.isProfileClearingWord
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand for activating a named profile as the default.
 *
 * `none`, in any case ([isProfileClearingWord]), clears the active profile instead. While a stored profile
 * has such a name, which no new profile may take but one saved earlier may still have, the word is
 * ambiguous: the command then changes nothing and fails, telling the user to rename that profile.
 */
class ProfileUse : CliktCommand(name = "use"), KoinComponent {
	private val manageProfile: ManageProfileUseCase by inject()

	private val name by argument(help = "Profile name to activate (use 'none' to clear)")

	override fun help(context: Context): String = "Set the active profile"

	override fun run(): Unit = runBlocking {
		val clears = isProfileClearingWord(name)
		if (clears) refuseWhileAProfileHasTheClearingWord()
		val target = if (clears) null else name
		manageProfile.setActive(target).fold(
			ifLeft = { failWith(it) },
			ifRight = {
				if (target == null) {
					echo("✅ Active profile cleared.")
				} else {
					echo("✅ Active profile set to '$target'.")
				}
			}
		)
	}

	/**
	 * End the command with status 1, through [failWith], when a stored profile is named `none` in any case:
	 * `use none` could then mean that profile as well as clearing the active one, so neither is done, and
	 * the message tells the user how to rename the profile.
	 */
	private suspend fun refuseWhileAProfileHasTheClearingWord() {
		val profiles = manageProfile.list().getOrElse { failWith(it) }
		val clashing = profiles.keys.firstOrNull(::isProfileClearingWord) ?: return
		failWith(
			ConfigurationError.InvalidConfiguration(
				LocalizableText.Literal(
					"Profile '$clashing' has the name 'config profile use' reads as clearing the active profile, " +
							"so the active profile was left as it was. Rename the profile to use it: export it with " +
							"'config profile export', import it under a new name with 'config profile import --name', " +
							"and remove it with 'config profile remove'"
				)
			)
		)
	}
}
