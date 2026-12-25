package cz.pizavo.omnisign.commands

import arrow.core.flatMap
import arrow.core.getOrElse
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.float
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.OperationConfigOptions
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.SigningConfigOptions
import cz.pizavo.omnisign.cli.asSensitive
import cz.pizavo.omnisign.cli.commandLineOnly
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.failWithIncompleteResult
import cz.pizavo.omnisign.cli.json.JsonError
import cz.pizavo.omnisign.cli.json.JsonSigningResult
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.cli.json.toJsonError
import cz.pizavo.omnisign.cli.json.toJsonResult
import cz.pizavo.omnisign.cli.overwrittenInput
import cz.pizavo.omnisign.cli.profileForRun
import cz.pizavo.omnisign.cli.readDocument
import cz.pizavo.omnisign.cli.resolveSecretOption
import cz.pizavo.omnisign.cli.warnIfTimestampPasswordInClear
import cz.pizavo.omnisign.cli.writeOutputFile
import cz.pizavo.omnisign.data.secret.EnvironmentSecretReader
import cz.pizavo.omnisign.data.secret.SecretSource
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.SignDocumentUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI command for signing PDF documents with a PAdES digital signature.
 *
 * The active profile and global configuration are resolved at runtime and can be
 * overridden per-execution with the shared [OperationConfigOptions] group. A profile the
 * configuration does not have ends the command before anything is signed, as [profileForRun] says.
 */
class Sign : CliktCommand(name = "sign"), KoinComponent {
	
	private val signUseCase: SignDocumentUseCase by inject()
	private val configRepository: ConfigRepository by inject()
	private val passwordCallback: PasswordCallback by inject()
	private val secretReader: EnvironmentSecretReader by inject()
	private val output by requireObject<OutputConfig>()
	
	private val inputFile by option("-f", "--file", help = "Path to the PDF file to sign")
		.path(mustExist = true, canBeDir = false, mustBeReadable = true)
		.required()
	
	private val outputFile by option("-o", "--output", help = "Path for the signed output PDF file")
		.path(canBeDir = false)
		.required()
	
	private val certificate by option(
		"-c", "--certificate",
		help = "Certificate alias to use for signing. Run 'omnisign certificates list' to see available aliases. " +
				"Required unless --keystore is given; with --keystore, selects a certificate within the keystore, " +
				"and is required when it holds more than one key ('omnisign certificates list --keystore <file>' " +
				"shows their aliases)."
	)

	private val keystore by option(
		"-k", "--keystore",
		help = "Sign with a PKCS#12 (.p12/.pfx) keystore file instead of a discovered token. With --keystore, " +
				"--certificate selects a certificate within the keystore (optional for a single-key keystore)."
	).path(mustExist = true, canBeDir = false, mustBeReadable = true)

	/**
	 * The keystore password as given on the command line; without it, [run] takes the password
	 * from the environment, as [resolveSecretOption] describes.
	 */
	private val keystorePassword by option(
		"--keystore-password",
		help = "Password for --keystore (in-memory only, never persisted). Use '-' to prompt with hidden input; " +
				"omit to be prompted only when the keystore is password-protected. Also read from " +
				"$KEYSTORE_PASSWORD_ENVVAR, or from the file ${KEYSTORE_PASSWORD_ENVVAR}${SecretSource.FILE_SUFFIX} names."
	).asSensitive().commandLineOnly()

	private val reason by option("-r", "--reason", help = "Reason for signing (embedded in the signature)")
	
	private val location by option("--location", help = "Location of signing (embedded in the signature)")
	
	private val contact by option("--contact", help = "Contact information of the signer (embedded in the signature)")
	
	private val noTimestamp by option(
		"--no-timestamp",
		help = "Sign without an RFC 3161 timestamp, at PADES_BASELINE_B whatever level the configuration " +
				"names. Refused with a --signature-level above PADES_BASELINE_B."
	).flag(default = false)
	
	private val profile by option(
		"--profile",
		help = "Use a named configuration profile for this operation"
	)

	private val allowExpiredCertificate by option(
		"--allow-expired-certificate",
		help = "Allow signing even if the signing certificate has expired " +
				"(such signatures will fail validation)"
	).flag(default = false)
	
	private val signingOverrides by SigningConfigOptions()
	
	private val configOverrides by OperationConfigOptions()
	
	private val visibleSignature by option(
		"--visible",
		help = "Add a visible signature appearance to the document"
	).flag(default = false)
	
	private val visPage by option("--vis-page", help = "Page number for the visible signature (default: 1)")
		.int()
		.default(1)
	
	private val visX by option(
		"--vis-x",
		help = "Distance of the visible signature's left edge from the page's left edge, in PDF user units",
	)
		.float()
	
	private val visY by option(
		"--vis-y",
		help = "Distance of the visible signature's top edge from the page's top edge, in PDF user units",
	)
		.float()
	
	private val visWidth by option("--vis-width", help = "Width of the visible signature in PDF user units")
		.float()
	
	private val visHeight by option("--vis-height", help = "Height of the visible signature in PDF user units")
		.float()
	
	private val visText by option(
		"--vis-text",
		help = "Text inside the visible signature (default without --vis-image: who signed and when)",
	)
	
	private val visImage by option("--vis-image", help = "Path to an image for the visible signature")
		.path(mustExist = true, canBeDir = false, mustBeReadable = true)
	
	override fun help(context: Context): String =
		"Sign a PDF document with a PAdES digital signature"
	
	override fun run(): Unit = runBlocking {
		if (keystore == null && certificate == null) {
			failWithUsageError(
				"Specify the signing key: --certificate <alias> for a discovered token, " +
						"or --keystore <file> for a PKCS#12 keystore."
			)
		}
		val requestedLevel = signingOverrides.signatureLevel
		if (noTimestamp && requestedLevel != null && requestedLevel != SignatureLevel.PADES_BASELINE_B) {
			failWithUsageError(
				"--no-timestamp signs at PADES_BASELINE_B, the only level without a timestamp, " +
						"so it cannot be combined with --signature-level $requestedLevel."
			)
		}
		overwrittenInput(outputFile, mapOf("--keystore" to keystore, "--vis-image" to visImage))?.let { input ->
			failWithUsageError(
				"--output names the same file as $input, so the signed PDF would overwrite it. " +
						"Choose another path for --output."
			)
		}
		val visibleSignatureParameters = buildVisibleSignatureParameters()

		val resolvedConfig = configRepository.profileForRun(profile)
			.flatMap { (global, profileConfig) ->
				configOverrides.resolve(
					global, profileConfig, passwordCallback, secretReader, currentContext.readEnvvar, signingOverrides
				)
			}
			.getOrElse { failWithConfigurationError(it) }
			.let {
				if (allowExpiredCertificate) {
					it.copy(validation = it.validation.copy(allowExpiredCertificate = true))
				} else {
					it
				}
			}
		if (configOverrides.setsTimestampServer) {
			resolvedConfig.timestampServer.let { warnIfTimestampPasswordInClear(it?.url, it?.username) }
		}

		val outputPath = outputFile.toAbsolutePath().toString()
		val resolvedKeystorePassword = keystore?.let {
			resolveSecretOption(
				commandLineValue = keystorePassword,
				variable = KEYSTORE_PASSWORD_ENVVAR,
				environment = currentContext.readEnvvar,
				secretReader = secretReader,
				passwordCallback = passwordCallback,
				prompt = "Keystore password",
			).getOrElse { failWithConfigurationError(it) }
		}
		val signatureLevel = if (noTimestamp) SignatureLevel.PADES_BASELINE_B else resolvedConfig.signatureLevel
		val parameters = SigningParameters(
			inputBytes = readDocument(inputFile, output.json) { error ->
				cliJson.encodeToString(JsonSigningResult(success = false, error = error))
			},
			inputName = inputFile.fileName.toString(),
			certificateAlias = certificate,
			keystoreFile = keystore?.toAbsolutePath()?.toString(),
			keystorePassword = resolvedKeystorePassword,
			hashAlgorithm = resolvedConfig.hashAlgorithm,
			signatureLevel = signatureLevel,
			reason = reason,
			location = location,
			contactInfo = contact,
			addTimestamp = !noTimestamp,
			visibleSignature = visibleSignatureParameters,
			resolvedConfig = resolvedConfig
		)

		signUseCase(parameters).fold(
			ifLeft = { error ->
				if (output.json) {
					echo(
						cliJson.encodeToString(
							JsonSigningResult(
								success = false,
								error = error.toJsonError()
							)
						)
					)
					throw ProgramResult(1)
				}
				failWith(error, "Signing Error")
			},
			ifRight = { result ->
				if (result.fallsShortOf(signatureLevel)) {
					reportIncompleteSignature(result, signatureLevel)
				}
				writeOutputFile(outputFile, result.outputBytes, output.json) { error ->
					cliJson.encodeToString(JsonSigningResult(success = false, error = error))
				}
				if (output.json) {
					echo(cliJson.encodeToString(result.toJsonResult(outputPath)))
				} else {
					result.warnings.forEach { warning ->
						echo("⚠️ Warning: $warning", err = true)
					}
					if (output.verbose && result.rawWarnings.isNotEmpty()) {
						echo("  Raw DSS warnings:", err = true)
						result.rawWarnings.forEach { raw ->
							echo("    • $raw", err = true)
						}
					}
					printSigningResult(outputPath, result.signatureId, result.signatureLevel)
				}
			}
		)
	}
	
	/**
	 * Build [VisibleSignatureParameters] when [visibleSignature] is enabled, or return `null` when
	 * it is not.
	 *
	 * A visible signature needs the position and the size of its box. When [visibleSignature] is
	 * enabled without all four of [visX], [visY], [visWidth] and [visHeight], the command ends
	 * with status 1, as [failWithUsageError] ends it, rather than sign without the visible
	 * signature it was asked for.
	 *
	 * @throws ProgramResult with status 1, when a position or a size is missing.
	 */
	private fun buildVisibleSignatureParameters(): VisibleSignatureParameters? {
		if (!visibleSignature) return null
		
		val x = visX
		val y = visY
		val w = visWidth
		val h = visHeight
		
		if (x == null || y == null || w == null || h == null) {
			val missing = listOf("--vis-x" to x, "--vis-y" to y, "--vis-width" to w, "--vis-height" to h)
				.filter { it.second == null }
				.joinToString { it.first }
			failWithUsageError(
				"--visible needs the position and the size of the signature's box: " +
						"--vis-x, --vis-y, --vis-width and --vis-height. Missing: $missing."
			)
		}
		
		return VisibleSignatureParameters(
			page = visPage,
			x = x,
			y = y,
			width = w,
			height = h,
			text = visText,
			imagePath = visImage?.toAbsolutePath()?.toString()
		)
	}
	
	/**
	 * Report a signature that did not reach the [requested] level, or whose level could not be read back
	 * from the document, and end the command with a failure exit code without writing anything.
	 *
	 * [failWithIncompleteResult] tells why such a document is not written. The error is the message about
	 * the level, which names the one reached, to ask for instead, and its details are the other warnings,
	 * which name the certificates involved.
	 */
	private fun reportIncompleteSignature(result: SigningResult, requested: SignatureLevel): Nothing {
		val shortfall = result.levelShortfall
			?: LocalizableText.of(MessageKey.WARNING_LEVEL_UNCONFIRMED, requested.name)
		val reasons = result.warnings - shortfall.english()
		val error = SigningError.levelNotReached(shortfall, details = reasons.joinToString("; ").ifBlank { null })
		failWithIncompleteResult("Signature incomplete", error, reasons, output.json) {
			cliJson.encodeToString(JsonSigningResult(success = false, error = it))
		}
	}

	/**
	 * Print a formatted summary of the completed signing operation to stdout.
	 */
	private fun printSigningResult(outputFile: String, signatureId: String, signatureLevel: String) {
		if (output.quiet) return
		echo("═══════════════════════════════════════════════════════════════")
		echo("                      SIGNING RESULT")
		echo("═══════════════════════════════════════════════════════════════")
		echo("✅ Document signed successfully")
		echo("")
		echo("Output file    : $outputFile")
		echo("Signature ID   : $signatureId")
		echo("Signature level: $signatureLevel")
		echo("═══════════════════════════════════════════════════════════════")
	}

	/**
	 * End the command with status 1 because its options are incomplete or cannot be used together,
	 * after printing [message]: as a JSON result with `--json`, or on stderr otherwise.
	 *
	 * @throws ProgramResult with status 1, always.
	 */
	private fun failWithUsageError(message: String): Nothing {
		if (output.json) {
			echo(cliJson.encodeToString(JsonSigningResult(success = false, error = JsonError(message = message))))
		} else {
			echo("❌ $message", err = true)
		}
		throw ProgramResult(1)
	}
	
	/**
	 * Report [error], which keeps the configuration of this run from being resolved, and end the
	 * command with exit code 1.
	 */
	private fun failWithConfigurationError(error: OperationError): Nothing {
		if (output.json) {
			echo(
				cliJson.encodeToString(
					JsonSigningResult(
						success = false,
						error = error.toJsonError()
							.copy(message = "Configuration Error: ${error.message}")
					)
				)
			)
			throw ProgramResult(1)
		}
		failWith(error, "Configuration Error")
	}

	companion object {
		/**
		 * Variable that supplies the keystore password when [keystorePassword] is not given, here and on
		 * `certificates list --keystore`, fixed rather than inferred from the command path.
		 */
		const val KEYSTORE_PASSWORD_ENVVAR = "OMNISIGN_KEYSTORE_PASSWORD"
	}
}

