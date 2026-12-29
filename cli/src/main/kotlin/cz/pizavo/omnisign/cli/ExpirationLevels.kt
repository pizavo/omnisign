package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.text.shownInReport

/** The values of the two options that set an expiration level, as their help lists them. */
private val LEVELS: String = AlgorithmConstraintLevel.entries.joinToString { it.name }

/** The sentence with which the help of both options ends, as neither tells one algorithm from another. */
private const val HOLDS_FOR_EVERY_ALGORITHM: String =
	"It holds for every algorithm; --algo-expiry-override extends a single one."

/**
 * The help of `--algo-expiration-level`, the severity of an algorithm whose date is not after the day the validation
 * policy was last updated.
 */
internal val EXPIRATION_LEVEL_HELP: String =
	"Severity of algorithms that had already expired when the validation policy was issued, such as MD5 and SHA-1 " +
			"($LEVELS). $HOLDS_FOR_EVERY_ALGORITHM"

/**
 * The help of `--algo-expiration-level-after-update`, the severity of an algorithm whose date lies after the day the
 * validation policy was last updated.
 */
internal val EXPIRATION_LEVEL_AFTER_UPDATE_HELP: String =
	"Severity of algorithms that have expired since the validation policy was issued ($LEVELS). " +
			HOLDS_FOR_EVERY_ALGORITHM

/**
 * What the help of `--algo-expiry-override` says about the time after the date: an own date takes the place of the
 * policy's, and the two levels then hold for it as for any other date.
 */
internal const val AFTER_EXPIRY_OVERRIDE_HELP: String =
	"Once the date has passed, the algorithm gives a warning, as any that has expired since the validation policy " +
			"was issued. It is rejected instead with --algo-expiration-level-after-update FAIL, or when the date is " +
			"not after the policy's update date."

/**
 * Print a warning to stderr when [level], the value given to `--algo-expiration-level`, is anything but
 * [AlgorithmConstraintLevel.FAIL]: whoever lowers the level to go on with one algorithm accepts every other one too,
 * the long broken ones among them. Nothing is refused: the warning only says what the level does, and how to extend
 * one algorithm alone.
 *
 * @param level The level the command line gives, or `null` when it gives none.
 * @param profile The name of the profile the level is saved in, or `null` for the global configuration.
 */
fun CliktCommand.warnIfExpiredAlgorithmsAccepted(level: AlgorithmConstraintLevel?, profile: String? = null) {
	if (level == null || level == AlgorithmConstraintLevel.FAIL) return
	val scope = profile?.let { " with profile '${shownInReport(it)}'" }.orEmpty()
	echo(
		"⚠️ Signatures with algorithms that had already expired when the validation policy was issued, such as MD5 " +
				"and SHA-1, are accepted from now on$scope. To extend a single algorithm instead, set " +
				"--algo-expiration-level back to FAIL and give that algorithm a later date, such as " +
				"--algo-expiry-override RSA:1900=2030-12-31.",
		err = true,
	)
}
