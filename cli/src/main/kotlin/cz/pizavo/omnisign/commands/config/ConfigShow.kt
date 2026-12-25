package cz.pizavo.omnisign.commands.config

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import arrow.core.getOrElse
import cz.pizavo.omnisign.cli.EnvironmentProxySettings
import cz.pizavo.omnisign.cli.ProxyFallback
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.fileExistsAt
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.usecase.GetConfigUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand that prints the current configuration in a human-readable format, the policy file of
 * the custom validation policy included wherever the global configuration or a profile sets one.
 *
 * It says where the online requests find their proxy: in the configuration or, where that sets none, in the
 * [ProxyFallback], and it lists the proxies the environment variables name, without their passwords.
 */
class ConfigShow : CliktCommand(name = "show"), KoinComponent {
	private val getConfig: GetConfigUseCase by inject()
	private val trustStore: TrustStore by inject()
	private val proxyFallback: ProxyFallback by inject()

	override fun help(context: Context): String =
		"Show the current application configuration"
	
	override fun run(): Unit = runBlocking {
		getConfig().fold(
			ifLeft = { failWith(it, "Failed to load configuration") },
			ifRight = { config ->
				echo("═══════════════════════════════════════════════════════════════")
				echo("                    APPLICATION CONFIGURATION")
				echo("═══════════════════════════════════════════════════════════════")
				echo("\n[Global]")
				echo("  Default hash algorithm      : ${config.global.defaultHashAlgorithm}")
				echo("  Default encryption algorithm: ${config.global.defaultEncryptionAlgorithm ?: "infer from key"}")
				echo("  Default signature level     : ${config.global.defaultSignatureLevel}")
				val tsp = config.global.timestampServer
				echo("  Timestamp server       : ${tsp?.url ?: "not set"}")
				tsp?.let { echo("  Timestamp hash alg.    : ${it.hashAlgorithm}") }
				echo("  Check revocation       : ${config.global.validation.checkRevocation ?: "default (true)"}")
				echo("  Validation policy      : ${config.global.validation.policyType ?: "default (${ValidationPolicyType.DEFAULT_ETSI})"}")
				config.global.validation.customPolicyPath?.let { echo("  Validation policy file : $it") }
				echo("  Use EU LOTL            : ${config.global.validation.useEuLotl ?: "default (true)"}")
				echo("  Alert not EU LOTL      : ${config.global.validation.alertIfNotEuLotl ?: "default (false)"}")
				echo(
					"  Sign expired cert      : ${config.global.validation.allowExpiredCertificate ?: "default (false)"}"
				)
				echo("  TL refresh interval    : ${config.global.trustedListRefreshIntervalHours}h")
				val proxy = config.global.proxy
				val configuredProxy = proxy?.let { "${it.hostAndPort()} (set with config set)" }
				echo("  Proxy                  : ${configuredProxy ?: proxyFallbackText()}")
				proxy?.username?.let { echo("  Proxy username         : $it") }
				proxy?.bypassHosts?.takeIf { it.isNotEmpty() }?.let {
					echo("  Proxy bypassed for     : ${it.joinToString()}")
				}
				if (proxy == null) echoEnvironmentProxies()
				val ac = config.global.validation.algorithmConstraints
				echo("  Algo expiry level      : ${ac.expirationLevel?.toString()
					?: "default (${AlgorithmConstraintsConfig.DEFAULT.expirationLevel})"}")
				echo("  Algo expiry after upd. : ${ac.expirationLevelAfterUpdate?.toString()
					?: "default (${AlgorithmConstraintsConfig.DEFAULT.expirationLevelAfterUpdate})"}")
				echo("  Algo policy updated    : ${ac.policyUpdateDate
					?: "DSS default (${AlgorithmExpirationChecker.DEFAULT_UPDATE_DATE})"}")
				if (ac.expirationDateOverrides.isNotEmpty()) {
					echo("  Algo expiry overrides  :")
					ac.expirationDateOverrides.forEach { (alg, date) -> echo("    $alg → $date") }
				}
				if (config.global.disabledHashAlgorithms.isNotEmpty()) {
					echo("  Disabled hash algs     : ${config.global.disabledHashAlgorithms.joinToString { it.name }}")
				}
				if (config.global.disabledEncryptionAlgorithms.isNotEmpty()) {
					echo("  Disabled enc algs      : ${config.global.disabledEncryptionAlgorithms.joinToString { it.name }}")
				}
				
				echo("\n[Active profile]")
				val activeProfile = config.activeProfile
				echo("  ${activeProfile ?: "none"}")
				
				if (config.profiles.isEmpty()) {
					echo("\n[Profiles]\n  (none)")
				} else {
					echo("\n[Profiles]")
					config.profiles.forEach { (name, profile) ->
						val active = if (name == activeProfile) " ◀ active" else ""
						echo("  ● $name$active")
						profile.description?.let { echo("    Description  : $it") }
						profile.hashAlgorithm?.let { echo("    Hash alg       : $it") }
						profile.encryptionAlgorithm?.let { echo("    Encryption alg : $it") }
						profile.signatureLevel?.let { echo("    Sig level      : $it") }
						profile.timestampServer?.let { echo("    Timestamp    : ${it.url}") }
						profile.validation?.let {
							echo("    Val policy     : ${it.policyType ?: "inherit"}")
							it.customPolicyPath?.let { path -> echo("    Policy file    : $path") }
							val ac = it.algorithmConstraints
							echo("    Algo expiry    : ${ac.expirationLevel?.toString() ?: "inherit"}")
							echo("    After update   : ${ac.expirationLevelAfterUpdate?.toString() ?: "inherit"}")
							ac.policyUpdateDate?.let { d -> echo("    Algo updated   : $d") }
							if (ac.expirationDateOverrides.isNotEmpty()) {
								echo("    Expiry overrides:")
								ac.expirationDateOverrides.forEach { (alg, date) ->
									echo("      $alg → $date")
								}
							}
						}
						if (profile.disabledHashAlgorithms.isNotEmpty()) {
							echo("    Disabled hash  : ${profile.disabledHashAlgorithms.joinToString { it.name }}")
						}
						if (profile.disabledEncryptionAlgorithms.isNotEmpty()) {
							echo("    Disabled enc   : ${profile.disabledEncryptionAlgorithms.joinToString { it.name }}")
						}
						val profileCerts = trustStore.list(TrustScope.Profile(name)).getOrElse { emptyList() }
						if (profileCerts.isNotEmpty()) {
							echo("    Trusted certs  :")
							profileCerts.forEach { c ->
								echo("      ${shownInReport(c.subjectDN)}  [${c.type}]  ${c.fingerprint}")
							}
						}
					}
				}
				if (config.global.customPkcs11Libraries.isEmpty()) {
					echo("\n[Custom PKCS#11 Libraries]\n  (none — add with: config pkcs11 add --name <label> --path <path>)")
				} else {
					echo("\n[Custom PKCS#11 Libraries]")
					config.global.customPkcs11Libraries.forEach { lib ->
						val status = if (fileExistsAt(lib.path)) "✅" else "⚠️  (file not found)"
						echo("  ● ${lib.name}  $status")
						echo("    Path: ${lib.path}")
					}
				}
				val trustedCerts = trustStore.list(TrustScope.Global).getOrElse { emptyList() }
				if (trustedCerts.isEmpty()) {
					echo("\n[Trusted Certificates]\n  (none — add with: config trust add --cert <file>)")
				} else {
					echo("\n[Trusted Certificates]")
					trustedCerts.forEach { c ->
						echo("  ● ${shownInReport(c.subjectDN)}  [${c.type}]")
						echo("    Fingerprint: ${c.fingerprint}")
					}
				}
				echo("\n═══════════════════════════════════════════════════════════════")
			}
		)
	}

	/** Where the online requests find their proxy when the configuration sets none, or that nothing names one. */
	private fun proxyFallbackText(): String = when (proxyFallback) {
		ProxyFallback.JvmProperties -> "from the Java system properties"
		is ProxyFallback.Environment -> environmentProxies()?.let { "from the environment variables" } ?: "not set"
		ProxyFallback.None -> "not set"
	}

	/** The proxies the environment variables name when they apply, or `null` when they name none the CLI can use. */
	private fun environmentProxies(): EnvironmentProxySettings? =
		(proxyFallback as? ProxyFallback.Environment)?.selector?.settings
			?.takeIf { it.http != null || it.https != null }

	/** Print the proxies the environment variables name, when they apply, without their passwords. */
	private fun echoEnvironmentProxies() {
		val settings = environmentProxies() ?: return
		echo("  Proxy for http URLs    : ${settings.http?.describe() ?: "none"}")
		echo("  Proxy for https URLs   : ${settings.https?.describe() ?: "none"}")
		if (settings.bypass.isNotEmpty()) {
			val entries = settings.bypass.joinToString { (entry, _) -> entry }
			echo("  Proxy bypassed for     : $entries (from ${settings.bypassVariable})")
		}
	}
}
