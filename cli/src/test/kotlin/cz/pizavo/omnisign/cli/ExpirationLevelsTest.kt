package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * Verifies what the CLI says about the two levels for expired algorithms: the warning about a value of
 * `--algo-expiration-level` that lets signatures with long broken algorithms pass, which names the way to extend a
 * single algorithm, and the help of the options in each command that takes them.
 */
class ExpirationLevelsTest : FunSpec({

	/** What a command prints that saved [level] in [profile], or in the global configuration without one. */
	fun saved(level: AlgorithmConstraintLevel?, profile: String? = null): CliktCommandTestResult =
		object : CliktCommand(name = "probe") {
			override fun run() = warnIfExpiredAlgorithmsAccepted(level, profile)
		}.test(emptyList())

	/** The one line of the warning, which is [scope]d to a profile or not at all. */
	fun warning(scope: String = "") =
		"⚠️ Signatures with algorithms that had already expired when the validation policy was issued, such as MD5 " +
			"and SHA-1, are accepted from now on$scope. To extend a single algorithm instead, set " +
			"--algo-expiration-level back to FAIL and give that algorithm a later date, such as " +
			"--algo-expiry-override RSA:1900=2030-12-31.\n"

	test("every level but FAIL is warned of on stderr, and the command still succeeds") {
		for (level in AlgorithmConstraintLevel.entries - AlgorithmConstraintLevel.FAIL) {
			withClue(level) {
				val result = saved(level)

				result.stderr shouldBe warning()
				result.stdout shouldBe ""
				result.statusCode shouldBe 0
			}
		}
	}

	test("the warning names the profile the level is saved in, its control characters escaped") {
		saved(AlgorithmConstraintLevel.WARN, "archive").stderr shouldBe warning(" with profile 'archive'")
		saved(AlgorithmConstraintLevel.WARN, "a\nb").stderr shouldBe warning(" with profile 'a\\u000ab'")
	}

	test("FAIL and a level not given bring no warning") {
		saved(AlgorithmConstraintLevel.FAIL).output shouldBe ""
		saved(null, "archive").output shouldBe ""
	}

	test("the help of each command says what the levels do and what follows the date of an override") {
		val commands = listOf(
			listOf("config", "set"),
			listOf("config", "profile", "create"),
			listOf("config", "profile", "edit"),
		)
		for (command in commands) {
			withClue(command) {
				val help = Omnisign().test(command + "--help").stdout.replace(Regex("\\s+"), " ")

				help shouldContain Regex(
					"--algo-expiration-level[ =]\\S+ Severity of algorithms that had already expired when the " +
						"validation policy was issued, such as MD5 and SHA-1 \\(FAIL, WARN, INFORM, IGNORE\\)\\. It " +
						"holds for every algorithm; --algo-expiry-override extends a single one\\."
				)
				help shouldContain Regex(
					"--algo-expiration-level-after-update[ =]\\S+ Severity of algorithms that have expired since the " +
						"validation policy was issued \\(FAIL, WARN, INFORM, IGNORE\\)\\. It holds for every " +
						"algorithm; --algo-expiry-override extends a single one\\."
				)
				help shouldContain "Once the date has passed, the algorithm gives a warning, as any that has expired " +
					"since the validation policy was issued. It is rejected instead with " +
					"--algo-expiration-level-after-update FAIL, or when the date is not after the policy's update date."
			}
		}
	}
})
