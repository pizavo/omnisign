package cz.pizavo.omnisign.commands.algorithms

import arrow.core.flatMap
import arrow.core.getOrElse
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.option
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.json.JsonExpirationDateSource
import cz.pizavo.omnisign.cli.json.JsonHashAlgorithm
import cz.pizavo.omnisign.cli.json.JsonHashAlgorithmList
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.cli.json.toJsonError
import cz.pizavo.omnisign.cli.profileForRun
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.time.Clock

/** The hash algorithms the listing recommends, each while its expiration date has not passed. */
private val RECOMMENDED = listOf(
	HashAlgorithm.SHA256,
	HashAlgorithm.SHA384,
	HashAlgorithm.SHA512,
	HashAlgorithm.SHA3_256,
	HashAlgorithm.SHA3_512,
)

/**
 * Lists all hash algorithms supported by OmniSign, together with a short description,
 * expiration date (where applicable), and any relevant usage caveats.
 *
 * The expiration date shown is the one signing and validation hold an algorithm to: the date an
 * `--algo-expiry-override` of the global configuration or of the profile gives it, marked as an
 * override, or else the ETSI TS 119 312 date of the DSS default validation policy. The profile is
 * the one [profile] names, or the active one, as on `sign`. An algorithm whose date has passed is
 * marked expired and is not recommended. With `--json` the same listing is a [JsonHashAlgorithmList].
 *
 * The algorithm name printed here is the value accepted by `--hash-algorithm` on
 * `sign`, `timestamp`, `config set`, and `config profile create/edit`.
 */
class AlgorithmsHashList : CliktCommand(name = "list"), KoinComponent {
	private val configRepository: ConfigRepository by inject()
	private val expirationChecker: AlgorithmExpirationChecker by inject()
	private val output by requireObject<OutputConfig>()

	private val profile by option(
		"--profile", "-p",
		help = "Show the expiration dates that apply under this profile instead of the active one"
	)

	override fun help(context: Context): String =
		"List all supported hash algorithms with descriptions and notes"

	override fun run(): Unit = runBlocking {
		val constraints = configRepository.profileForRun(profile)
			.flatMap { (global, profileConfig) -> ResolvedConfig.resolve(global, profileConfig, null) }
			.getOrElse { error ->
				if (output.json) {
					echo(cliJson.encodeToString(JsonHashAlgorithmList(success = false, error = error.toJsonError())))
					throw ProgramResult(1)
				}
				failWith(error)
			}
			.validation.algorithmConstraints
		val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
		val algorithms = HashAlgorithm.entries.map { it.listed(constraints, today) }
		val expired = algorithms.filter { it.expired }.map { it.name }
		val recommended = RECOMMENDED.map { it.name }.filterNot { it in expired }
		if (output.json) {
			echo(cliJson.encodeToString(JsonHashAlgorithmList(true, algorithms, recommended)))
		} else {
			printAlgorithms(algorithms, recommended)
		}
	}

	/**
	 * This algorithm as the listing shows it under [constraints] on [today]: with the expiration date
	 * [expirationChecker] gives it, and whether that date is the bundled one or an override.
	 */
	private fun HashAlgorithm.listed(constraints: AlgorithmConstraintsConfig, today: LocalDate): JsonHashAlgorithm {
		val date = expirationChecker.effectiveExpirationDate(this, constraints)
		return JsonHashAlgorithm(
			name = name,
			description = description,
			notes = notes,
			expirationDate = date?.toString(),
			expirationDateSource = date?.let {
				if (it == expirationDate) JsonExpirationDateSource.BUNDLED else JsonExpirationDateSource.OVERRIDE
			},
			expired = date?.let { today > it } ?: false,
		)
	}

	/** Print [algorithms] as text, ending with the [recommended] ones. */
	private fun printAlgorithms(algorithms: List<JsonHashAlgorithm>, recommended: List<String>) {
		echo("═══════════════════════════════════════════════════════════════")
		echo("  SUPPORTED HASH ALGORITHMS (${algorithms.size})")
		echo("═══════════════════════════════════════════════════════════════")
		algorithms.forEach { alg ->
			echo("")
			echo("  ${alg.name}${if (alg.expired) " ❌ EXPIRED" else ""}")
			echo("    ${alg.description}")
			alg.expirationDate?.let { date ->
				val label = if (alg.expired) "Expired" else "Expires"
				val source = when (alg.expirationDateSource) {
					JsonExpirationDateSource.OVERRIDE -> "expiration date override"
					else -> "ETSI TS 119 312"
				}
				echo("    $label: $date ($source)")
			}
			alg.notes?.let { echo("    ⚠️  $it") }
		}
		echo("")
		echo("═══════════════════════════════════════════════════════════════")
		echo("  Use --hash-algorithm <NAME> to select an algorithm.")
		echo("  Recommended: ${recommended.joinToString()}")
		echo("═══════════════════════════════════════════════════════════════")
	}
}
