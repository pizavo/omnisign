package cz.pizavo.omnisign.commands.algorithms

import arrow.core.flatMap
import arrow.core.getOrElse
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.option
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.profileForRun
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import kotlinx.coroutines.runBlocking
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
 * marked expired and is not recommended.
 *
 * The algorithm name printed here is the value accepted by `--hash-algorithm` on
 * `sign`, `timestamp`, `config set`, and `config profile create/edit`.
 */
class AlgorithmsHashList : CliktCommand(name = "list"), KoinComponent {
	private val configRepository: ConfigRepository by inject()
	private val expirationChecker: AlgorithmExpirationChecker by inject()

	private val profile by option(
		"--profile", "-p",
		help = "Show the expiration dates that apply under this profile instead of the active one"
	)

	override fun help(context: Context): String =
		"List all supported hash algorithms with descriptions and notes"

	override fun run(): Unit = runBlocking {
		val constraints = configRepository.profileForRun(profile)
			.flatMap { (global, profileConfig) -> ResolvedConfig.resolve(global, profileConfig, null) }
			.getOrElse { failWith(it) }
			.validation.algorithmConstraints
		val today = Clock.System.todayIn(TimeZone.currentSystemDefault())
		val entries = HashAlgorithm.entries
		val expiredAlgorithms = mutableSetOf<HashAlgorithm>()
		echo("═══════════════════════════════════════════════════════════════")
		echo("  SUPPORTED HASH ALGORITHMS (${entries.size})")
		echo("═══════════════════════════════════════════════════════════════")
		entries.forEach { alg ->
			val expirationDate = expirationChecker.effectiveExpirationDate(alg, constraints)
			val expired = expirationDate?.let { today > it } ?: false
			if (expired) expiredAlgorithms += alg
			val expiredTag = if (expired) " ❌ EXPIRED" else ""
			echo("")
			echo("  ${alg.name}$expiredTag")
			echo("    ${alg.description}")
			expirationDate?.let { date ->
				val label = if (expired) "Expired" else "Expires"
				val source = if (date == alg.expirationDate) "ETSI TS 119 312" else "expiration date override"
				echo("    $label: $date ($source)")
			}
			alg.notes?.let { echo("    ⚠️  $it") }
		}
		echo("")
		echo("═══════════════════════════════════════════════════════════════")
		echo("  Use --hash-algorithm <NAME> to select an algorithm.")
		echo("  Recommended: ${RECOMMENDED.filterNot { it in expiredAlgorithms }.joinToString { it.name }}")
		echo("═══════════════════════════════════════════════════════════════")
	}
}
