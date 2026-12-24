package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult

/**
 * The help epilog of the commands with clear flags: which of them may be given with an option that sets what they
 * remove ([refuseClearFlagClashes]).
 */
internal const val CLEAR_FLAGS_EPILOG: String =
	"A --clear-* flag is refused together with an option that sets what it removes, because only one of them " +
			"can be meant. --clear-algo-expiry-overrides is the exception: together with " +
			"--algo-expiry-override, the new overrides replace every stored one."

/**
 * Stop the command with status 1 when a clear flag is given with an option that sets what the flag removes, since
 * which of the two was meant cannot be told. The message names the first such flag with every such option of it.
 * A command calls this before it asks for a password, stores one or saves anything.
 *
 * @param clashes Each clear flag, `null` when it is not given, with those of the options setting what it removes
 *   that are given.
 * @throws ProgramResult with status 1, after printing the message on stderr, when a flag clashes with an option.
 */
internal fun CliktCommand.refuseClearFlagClashes(clashes: List<Pair<String?, List<String>>>) {
	clashes.forEach { (flag, settings) ->
		if (flag != null && settings.isNotEmpty()) {
			refuseContradiction("$flag removes what ${settings.joinToString(" and ")} would set")
		}
	}
}

/**
 * End the command with status 1 after printing on stderr that options contradict each other, so that nothing was
 * saved.
 *
 * @param clash What the options do to each other, as a clause without a full stop.
 * @throws ProgramResult with status 1, always.
 */
internal fun CliktCommand.refuseContradiction(clash: String): Nothing {
	echo("❌ $clash, so nothing was saved. Give only one of them.", err = true)
	throw ProgramResult(1)
}
