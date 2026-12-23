package cz.pizavo.omnisign.commands.config.profile

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import cz.pizavo.omnisign.domain.usecase.ManageProfileUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand that prints all settings of a single named profile, or of the active profile when no
 * name is given. When the configuration file cannot be read, it stops with the error that names the
 * file, with or without a name, rather than reporting that no active profile is set.
 */
class ProfileShow : CliktCommand(name = "show"), KoinComponent {
	private val manageProfile: ManageProfileUseCase by inject()
	private val getConfig: GetConfigUseCase by inject()
	
	private val name by argument(help = "Name of the profile to display (defaults to the active profile)").optional()
	
	override fun help(context: Context): String = "Show all settings of a named profile"
	
	override fun run(): Unit = runBlocking {
		val activeProfile = getConfig().fold(ifLeft = { failWith(it) }, ifRight = { it.activeProfile })
		val resolvedName = name ?: activeProfile ?: run {
			echo("❌ No profile name given and no active profile is set. Use: config profile use <name>", err = true)
			throw ProgramResult(1)
		}
		
		manageProfile.get(resolvedName).fold(
			ifLeft = { failWith(it) },
			ifRight = { profile ->
				val isActive = activeProfile == profile.name
				val activeLabel = if (isActive) " ◀ active" else ""
				
				echo("═══════════════════════════════════════════════════════════════")
				echo("  PROFILE: ${profile.name}$activeLabel")
				echo("═══════════════════════════════════════════════════════════════")
				
				echo("  Description      : ${profile.description ?: "(none)"}")
				echo("  Hash algorithm   : ${profile.hashAlgorithm ?: "inherit from global"}")
				echo("  Encryption alg.  : ${profile.encryptionAlgorithm ?: "inherit from global"}")
				echo("  Signature level  : ${profile.signatureLevel ?: "inherit from global"}")
				
				echo("\n[Timestamp Server]")
				val tsp = profile.timestampServer
				if (tsp == null) {
					echo("  (inherit from global)")
				} else {
					echo("  URL              : ${tsp.url}")
					echo("  Username         : ${tsp.username ?: "(none)"}")
					echo("  Auth             : ${timestampAuth(tsp)}")
					echo("  Timeout          : ${tsp.timeout} ms")
					echo("  Hash algorithm   : ${tsp.hashAlgorithm}")
				}
				
				echo("\n[Validation]")
				val validation = profile.validation
				if (validation == null) {
					echo("  (inherit from global)")
				} else {
					echo("  Policy type      : ${validation.policyType ?: "inherit from global"}")
					echo("  Custom policy    : ${validation.customPolicyPath ?: "(none)"}")
					echo("  Check revocation : ${validation.checkRevocation ?: "inherit from global"}")
					echo("  Use EU LOTL      : ${validation.useEuLotl ?: "inherit from global"}")
					echo("  Alert not EU LOTL: ${validation.alertIfNotEuLotl ?: "inherit from global"}")
					echo("  Sign expired cert: ${validation.allowExpiredCertificate ?: "inherit from global"}")
					if (validation.customTrustedLists.isNotEmpty()) {
						echo("  Custom TLs       :")
						validation.customTrustedLists.forEach { tl ->
							echo("    ● ${tl.name} — ${tl.source}")
						}
					}
					val ac = validation.algorithmConstraints
					echo(
						"  Algo expiry level: ${
							ac.expirationLevel?.toString()
								?: "inherit (default: ${AlgorithmConstraintsConfig.DEFAULT.expirationLevel})"
						}"
					)
					echo(
						"  After update     : ${
							ac.expirationLevelAfterUpdate?.toString()
								?: "inherit (default: ${AlgorithmConstraintsConfig.DEFAULT.expirationLevelAfterUpdate})"
						}"
					)
					echo(
						"  Policy updated   : ${
							ac.policyUpdateDate
								?: "inherit (DSS default: ${AlgorithmExpirationChecker.DEFAULT_UPDATE_DATE})"
						}"
					)
					if (ac.expirationDateOverrides.isNotEmpty()) {
						echo("  Expiry overrides :")
						ac.expirationDateOverrides.forEach { (alg, date) -> echo("    $alg → $date") }
					}
				}
				
				echo("\n[Algorithm Restrictions]")
				if (profile.disabledHashAlgorithms.isEmpty()) {
					echo("  Disabled hash    : (none beyond global)")
				} else {
					echo("  Disabled hash    : ${profile.disabledHashAlgorithms.joinToString { it.name }}")
				}
				if (profile.disabledEncryptionAlgorithms.isEmpty()) {
					echo("  Disabled enc.    : (none beyond global)")
				} else {
					echo("  Disabled enc.    : ${profile.disabledEncryptionAlgorithms.joinToString { it.name }}")
				}
			}
		)
	}

	/**
	 * What the output says of the password of [server]: that one is stored, or that none is sent, because the
	 * profile names none or names the one of another server ([TimestampServerConfig.ownCredentialKey]).
	 */
	private fun timestampAuth(server: TimestampServerConfig): String = when {
		server.credentialKey == null -> "none"
		server.ownCredentialKey() == null -> "none (the stored password the profile names belongs to another server)"
		else -> "password stored in keychain"
	}
}


