package cz.pizavo.omnisign.commands.certificates

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.json.JsonCertificateList
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.cli.json.toJsonCertificateList
import cz.pizavo.omnisign.cli.json.toJsonError
import cz.pizavo.omnisign.data.preferences.loadFormatPreferences
import cz.pizavo.omnisign.domain.model.value.CertificateTrustTier
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand that lists the certificates available for signing from the discovered token sources: PKCS#11
 * hardware tokens, the Windows certificate store and the macOS Keychain. A PKCS#12 file is not discovered; it is used
 * through `sign --keystore`.
 *
 * The alias printed here is what should be supplied to `sign --certificate <alias>`.
 * Per-token warnings are printed to stderr when a token could not be accessed, so the
 * user understands why expected certificates may be absent.
 */
class CertificatesList : CliktCommand(name = "list"), KoinComponent {
	private val listCertificates: ListCertificatesUseCase by inject()
	private val output by requireObject<OutputConfig>()

	private val noPrompt by option(
		"--no-prompt",
		help = "Skip the interactive PIN prompt for locked PKCS#11 tokens; report them as locked instead. " +
				"Use in scripted / CI contexts where stdin is not attached to a TTY.",
	).flag(default = false)

	override fun help(context: Context): String =
		"List all certificates available for signing"

	override fun run(): Unit = runBlocking {
		listCertificates(promptForLocked = !noPrompt).fold(
			ifLeft = { error ->
				if (output.json) {
					echo(cliJson.encodeToString(JsonCertificateList(
						success = false,
						error = error.toJsonError()
					)))
					throw ProgramResult(1)
				}
				failWith(error, "Failed to list certificates")
			},
			ifRight = { result ->
				if (output.json) {
					echo(cliJson.encodeToString(result.toJsonCertificateList()))
				} else {
					printTokenWarnings(result)
					printLockedTokens(result)
					if (result.certificates.isEmpty()) {
						printEmptyMessage(result)
					} else {
						printCertificatesTable(result.certificates)
					}
				}
			}
		)
	}

	/**
	 * Print per-token access warnings to stderr so they do not pollute stdout pipelines.
	 */
	private fun printTokenWarnings(result: CertificateDiscoveryResult) {
		result.tokenWarnings.forEach { warning ->
			echo("⚠️  Could not read token '${warning.tokenName}': ${warning.message.english()}", err = true)
			warning.details?.let { echo("   └─ $it", err = true) }
		}
	}

	/**
	 * Print PIN-protected tokens that the silent + (optional) prompted pass could not unlock,
	 * so the user knows certificates from those tokens were not enumerated.
	 *
	 * In default `--no-prompt`-disabled mode, a token surfaces here only when the user cancelled
	 * the PIN prompt or when the platform [cz.pizavo.omnisign.platform.PasswordCallback] returned
	 * `null` (e.g., the server back-end).  In `--no-prompt` mode, every PIN-required token without
	 * a stored credential surfaces here — that is the deliberate scripting trade-off.
	 */
	private fun printLockedTokens(result: CertificateDiscoveryResult) {
		if (result.lockedTokens.isEmpty()) return
		val noun = if (result.lockedTokens.size == 1) "token" else "tokens"
		echo("🔒 ${result.lockedTokens.size} $noun locked — PIN entry was cancelled or unavailable:", err = true)
		result.lockedTokens.forEach { locked ->
			echo("   • ${locked.tokenName} (${locked.tokenTypeName})", err = true)
		}
	}

	/**
	 * Print a contextual message when no signing-capable certificates were found, naming the ways to a signing key
	 * that the listing does not cover: a PKCS#12 file passed to `sign --keystore`, and the PKCS#11 library of a token
	 * that was not detected, registered with `config pkcs11 add`.
	 */
	private fun printEmptyMessage(result: CertificateDiscoveryResult) {
		if (result.tokenWarnings.isNotEmpty()) {
			echo(
				"No signing-capable certificates found. " +
				"${result.tokenWarnings.size} token(s) could not be accessed " +
				"(see warnings above). " +
				"Ensure the token is connected and try again, or sign with a PKCS#12 file through " +
				"'sign --keystore <file>'."
			)
		} else {
			echo(
				"No certificates found. To sign with a PKCS#12 file, pass it to 'sign --keystore <file>'. " +
				"If a token is connected but not detected, register its PKCS#11 library with 'config pkcs11 add'."
			)
		}
	}

	/**
	 * Print a formatted table of available certificates to stdout.
	 */
	private fun printCertificatesTable(certificates: List<AvailableCertificateInfo>) {
		val aliasWidth = maxOf(certificates.maxOf { it.alias.length }, 5)
		val subjectWidth = maxOf(certificates.maxOf { it.subjectDN.length }, 7)
		val tokenWidth = maxOf(certificates.maxOf { it.tokenType.length }, 5)

		echo("═".repeat(aliasWidth + subjectWidth + tokenWidth + 16))
		echo("  AVAILABLE CERTIFICATES (${certificates.size})")
		echo("═".repeat(aliasWidth + subjectWidth + tokenWidth + 16))

		val dateFormat = loadFormatPreferences().dateFormat
		certificates.forEachIndexed { index, cert ->
			echo("")
			echo("  [${index + 1}] Alias      : ${cert.alias}")
			echo("      Subject    : ${cert.subjectDN}")
			echo("      Issuer     : ${cert.issuerDN}")
			echo("      Valid from : ${cert.validFrom.formatDate(dateFormat = dateFormat)}")
			echo("      Valid to   : ${cert.validTo.formatDate(dateFormat = dateFormat)}")
			echo("      Token type : ${cert.tokenType}")
			val usages = cert.keyUsages.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "not specified"
			echo("      Key usages : $usages")
			val qcStatus = when (CertificateTrustTier.of(cert.isQualified, cert.isQscd)) {
				CertificateTrustTier.QUALIFIED_QSCD -> "✅ Qualified (QSCD)"
				CertificateTrustTier.QUALIFIED -> "⚠️ Qualified (no QSCD confirmed)"
				CertificateTrustTier.NOT_QUALIFIED -> "ℹ️ Not qualified"
				CertificateTrustTier.UNKNOWN -> null
			}
			if (qcStatus != null) echo("      QC status  : $qcStatus")
		}

		echo("")
		echo("═".repeat(aliasWidth + subjectWidth + tokenWidth + 16))
		echo("  Use 'sign --certificate <alias>' to sign with a specific certificate.")
		echo("═".repeat(aliasWidth + subjectWidth + tokenWidth + 16))
	}
}
