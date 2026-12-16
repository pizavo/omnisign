package cz.pizavo.omnisign.commands.config.trust

import arrow.core.getOrElse
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.convert
import com.github.ajalt.clikt.parameters.options.option
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand for removing a directly trusted certificate by its fingerprint.
 *
 * A unique fingerprint prefix is accepted; the certificate is removed from the target scope and,
 * when no scope references it any more, from the store. A `--profile` that names no profile is
 * refused. So is a prefix with no hex digit ([fingerprintPrefix]), such as an empty one from an
 * unset shell variable, which would otherwise match every certificate and remove the only one a
 * scope holds.
 */
class TrustCertRemover : CliktCommand(name = "remove"), KoinComponent {
	private val trustStore: TrustStore by inject()
	private val manageProfile: ManageProfileUseCase by inject()

	private val fingerprint by argument(
		help = "Fingerprint of the trusted certificate to remove, as 'config trust list' shows it. A unique " +
				"prefix is accepted, in either case and with or without '$FINGERPRINT_ALGORITHM'."
	).convert { argument ->
		fingerprintPrefix(argument) ?: fail(
			"'$argument' is not the start of a certificate fingerprint: give at least its first hex digit, " +
					"such as ${FINGERPRINT_ALGORITHM}1a2b, as 'config trust list' shows it"
		)
	}

	private val profile by option(
		"--profile", "-p",
		help = "Remove from the given profile, which must exist, instead of the global scope"
	)

	override fun help(context: Context): String =
		"Remove a directly trusted certificate"

	override fun run(): Unit = runBlocking {
		profile?.let { name -> manageProfile.get(name).getOrElse { failWith(it) } }
		val scope = TrustScope.of(profile)
		val scopeLabel = profile?.let { "profile '$it'" } ?: "global scope"
		val matches = trustStore.list(scope).fold(
			ifLeft = { failWith(it) },
			ifRight = { certs -> certs.filter { it.fingerprint.startsWith(fingerprint) } },
		)
		when (matches.size) {
			0 -> {
				echo("❌ No trusted certificate matching '$fingerprint' in $scopeLabel.", err = true)
				throw ProgramResult(1)
			}
			1 -> trustStore.remove(scope, matches.first().fingerprint).fold(
				ifLeft = { failWith(it) },
				ifRight = { echo("✅ Trusted certificate ${matches.first().fingerprint} removed from $scopeLabel.") },
			)

			else -> {
				echo("❌ '$fingerprint' is ambiguous (${matches.size} matches); use a longer prefix.", err = true)
				throw ProgramResult(1)
			}
		}
	}

	/**
	 * The fingerprint prefix [argument] gives, in the form the trust store keeps fingerprints in:
	 * [FINGERPRINT_ALGORITHM] followed by lowercase hex digits. The argument may leave out
	 * [FINGERPRINT_ALGORITHM] and be in either case, as a fingerprint pasted from elsewhere may be.
	 *
	 * @return The prefix, or `null` when [argument] holds no hex digit after the optional
	 *   [FINGERPRINT_ALGORITHM], as an empty argument does, or anything but hex digits: the first would
	 *   match every certificate, the second none.
	 */
	private fun fingerprintPrefix(argument: String): String? {
		val digits = argument.lowercase().removePrefix(FINGERPRINT_ALGORITHM)
		if (digits.isEmpty() || digits.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
		return FINGERPRINT_ALGORITHM + digits
	}

	companion object {
		/** What every fingerprint in the trust store starts with, before its hex digits. */
		private const val FINGERPRINT_ALGORITHM = "sha256-"
	}
}
