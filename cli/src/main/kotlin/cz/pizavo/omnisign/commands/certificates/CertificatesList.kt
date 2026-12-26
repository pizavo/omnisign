package cz.pizavo.omnisign.commands.certificates

import arrow.core.getOrElse
import arrow.core.left
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.asSensitive
import cz.pizavo.omnisign.cli.commandLineOnly
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.json.JsonCertificateList
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.cli.json.toJsonCertificateList
import cz.pizavo.omnisign.cli.json.toJsonError
import cz.pizavo.omnisign.cli.resolveSecretOption
import cz.pizavo.omnisign.commands.Sign
import cz.pizavo.omnisign.data.preferences.loadFormatPreferences
import cz.pizavo.omnisign.data.secret.EnvironmentSecretReader
import cz.pizavo.omnisign.data.secret.SecretSource
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.value.CertificateTrustTier
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.ListKeystoreCertificatesUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.nio.file.Path

/**
 * CLI subcommand that lists the certificates available for signing from the discovered token sources: PKCS#11
 * hardware tokens, the Windows certificate store and the macOS Keychain. A PKCS#12 file is not discovered; with
 * `--keystore`, the subcommand lists the certificates of that file instead, opened as `sign --keystore` opens it.
 *
 * The alias printed here is what should be supplied to `sign --certificate <alias>`, together with the same
 * `--keystore` for a certificate of a PKCS#12 file.
 * Per-token warnings are printed to stderr when a token could not be accessed, so the
 * user understands why expected certificates may be absent.
 */
class CertificatesList : CliktCommand(name = "list"), KoinComponent {
	private val listCertificates: ListCertificatesUseCase by inject()
	private val listKeystoreCertificates: ListKeystoreCertificatesUseCase by inject()
	private val passwordCallback: PasswordCallback by inject()
	private val secretReader: EnvironmentSecretReader by inject()
	private val output by requireObject<OutputConfig>()

	private val noPrompt by option(
		"--no-prompt",
		help = "Skip the interactive PIN prompt for locked PKCS#11 tokens; report them as locked instead. " +
				"With --keystore, skip the password prompt instead. " +
				"Use in scripted / CI contexts where stdin is not attached to a TTY.",
	).flag(default = false)

	private val keystore by option(
		"-k", "--keystore",
		help = "List the certificates of a PKCS#12 (.p12/.pfx) keystore file instead of those of the " +
				"discovered tokens, with the aliases that 'sign --keystore <file> --certificate <alias>' takes.",
	).path(mustExist = true, canBeDir = false, mustBeReadable = true)

	/**
	 * The keystore password as given on the command line; without it, [listKeystore] takes the password from
	 * the environment, as [resolveSecretOption] describes.
	 */
	private val keystorePassword by option(
		"--keystore-password",
		help = "Password for --keystore (in-memory only, never persisted). Use '-' to prompt with hidden " +
				"input; omit to be prompted only when the keystore is password-protected. Also read from " +
				"${Sign.KEYSTORE_PASSWORD_ENVVAR}, or from the file " +
				"${Sign.KEYSTORE_PASSWORD_ENVVAR}${SecretSource.FILE_SUFFIX} names.",
	).asSensitive().commandLineOnly()

	override fun help(context: Context): String =
		"List the certificates available for signing, or with --keystore those of a PKCS#12 file"

	override fun run(): Unit = runBlocking {
		val file = keystore
		val listing = if (file == null) listCertificates(promptForLocked = !noPrompt) else listKeystore(file)
		listing.fold(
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
				} else if (file != null) {
					printKeystoreCertificates(file, result.certificates)
				} else {
					printTokenWarnings(result)
					printLockedTokens(result)
					if (result.certificates.isEmpty()) {
						printEmptyMessage(result)
					} else {
						printCertificatesTable(result.certificates, "sign --certificate <alias>")
					}
				}
			}
		)
	}

	/**
	 * The certificates of the PKCS#12 keystore at [file], opened as `sign --keystore` opens it: with the password
	 * that [keystorePassword] or the environment gives, or else with an empty one and then, unless [noPrompt] is
	 * set, with one the user is asked for.
	 */
	private suspend fun listKeystore(file: Path): OperationResult<CertificateDiscoveryResult> {
		val path = file.toAbsolutePath().toString()
		val given = resolveSecretOption(
			commandLineValue = keystorePassword,
			variable = Sign.KEYSTORE_PASSWORD_ENVVAR,
			environment = currentContext.readEnvvar,
			secretReader = secretReader,
			passwordCallback = passwordCallback,
			prompt = "Keystore password",
		).getOrElse { return it.left() }
		val listed = listKeystoreCertificates(path, given)
		if (listed.isRight() || given != null || noPrompt) return listed.map { CertificateDiscoveryResult(it) }
		val prompted = passwordCallback.requestPassword(
			LocalizableText.of(MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT, file.fileName.toString()),
			LocalizableText.of(MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT_TITLE),
		) ?: return SigningError.passwordEntryCancelled().left()
		return listKeystoreCertificates(path, prompted).map { CertificateDiscoveryResult(it) }
	}

	/**
	 * Print the [certificates] of the PKCS#12 keystore at [file], or say that it holds no key to sign with.
	 */
	private fun printKeystoreCertificates(file: Path, certificates: List<AvailableCertificateInfo>) {
		if (certificates.isEmpty()) {
			echo("No certificates found: '${file.fileName}' holds no key to sign with.")
		} else {
			printCertificatesTable(certificates, "sign --keystore <file> --certificate <alias>")
		}
	}

	/**
	 * Print per-token access warnings to stderr so they do not pollute stdout pipelines. The name and the details
	 * come from the token and its driver, so they are written with [shownInReport].
	 */
	private fun printTokenWarnings(result: CertificateDiscoveryResult) {
		result.tokenWarnings.forEach { warning ->
			val token = shownInReport(warning.tokenName)
			echo("⚠️  Could not read token '$token': ${warning.message.english()}", err = true)
			warning.details?.let { echo("   └─ ${shownInReport(it)}", err = true) }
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
			echo("   • ${shownInReport(locked.tokenName)} (${locked.tokenTypeName})", err = true)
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
	 * Print a formatted table of available certificates to stdout, ending with [signUsage], the `sign` options
	 * that pick one of them. Alias, subject and issuer are written with [shownInReport], as the names in them are what
	 * a certificate says they are; `sign` takes an alias in that form too.
	 */
	private fun printCertificatesTable(certificates: List<AvailableCertificateInfo>, signUsage: String) {
		val aliasWidth = maxOf(certificates.maxOf { shownInReport(it.alias).length }, 5)
		val subjectWidth = maxOf(certificates.maxOf { shownInReport(it.subjectDN).length }, 7)
		val tokenWidth = maxOf(certificates.maxOf { it.tokenType.length }, 5)

		echo("═".repeat(aliasWidth + subjectWidth + tokenWidth + 16))
		echo("  AVAILABLE CERTIFICATES (${certificates.size})")
		echo("═".repeat(aliasWidth + subjectWidth + tokenWidth + 16))

		val dateFormat = loadFormatPreferences().dateFormat
		certificates.forEachIndexed { index, cert ->
			echo("")
			echo("  [${index + 1}] Alias      : ${shownInReport(cert.alias)}")
			echo("      Subject    : ${shownInReport(cert.subjectDN)}")
			echo("      Issuer     : ${shownInReport(cert.issuerDN)}")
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
		echo("  Use '$signUsage' to sign with a specific certificate.")
		echo("═".repeat(aliasWidth + subjectWidth + tokenWidth + 16))
	}
}
