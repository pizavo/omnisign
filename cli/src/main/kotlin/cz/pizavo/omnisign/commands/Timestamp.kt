package cz.pizavo.omnisign.commands

import arrow.core.flatMap
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.OperationConfigOptions
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.failWithIncompleteResult
import cz.pizavo.omnisign.cli.json.JsonExtensionResult
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.cli.json.toJsonError
import cz.pizavo.omnisign.cli.json.toJsonResult
import cz.pizavo.omnisign.cli.profileForRun
import cz.pizavo.omnisign.cli.readDocument
import cz.pizavo.omnisign.cli.warnIfTimestampPasswordInClear
import cz.pizavo.omnisign.cli.writeOutputFile
import cz.pizavo.omnisign.data.secret.EnvironmentSecretReader
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ExtendDocumentUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI command for extending a signed PDF to a higher PAdES level.
 *
 * Wraps [ExtendDocumentUseCase], which delegates to
 * [cz.pizavo.omnisign.domain.repository.ArchivingRepository.extendDocument].
 * Supported promotion paths:
 * - B-B → B-T (add RFC 3161 document timestamp)
 * - B-T → B-LT (embed CRL/OCSP revocation data)
 * - B-LT → B-LTA (add archival document timestamp)
 * - B-LTA → B-LTA (archival renewal — re-timestamp before expiry)
 *
 * A timestamp server (TSA) must be configured or supplied via `--timestamp-url`
 * for any target level of B-T or above.
 */
class Timestamp : CliktCommand(name = "timestamp"), KoinComponent {
	
	private val extendUseCase: ExtendDocumentUseCase by inject()
	private val configRepository: ConfigRepository by inject()
	private val passwordCallback: PasswordCallback by inject()
	private val secretReader: EnvironmentSecretReader by inject()
	private val output by requireObject<OutputConfig>()
	
	private val inputFile by option("-f", "--file", help = "Path to the signed PDF file to extend")
		.path(mustExist = true, canBeDir = false, mustBeReadable = true)
		.required()
	
	private val outputFile by option("-o", "--output", help = "Path for the extended output PDF file")
		.path(canBeDir = false)
		.required()
	
	private val targetLevel by option(
		"-l", "--level",
		help = "Target PAdES level to extend to (${extendableLevels().joinToString { it.name }}). Default: PADES_BASELINE_T"
	).enum<SignatureLevel>().default(SignatureLevel.PADES_BASELINE_T)
	
	private val profile by option(
		"--profile",
		help = "Use a named configuration profile for this operation"
	)
	
	private val configOverrides by OperationConfigOptions()
	
	override fun help(context: Context): String =
		"Extend a signed PDF to a higher PAdES level (add timestamp, revocation data, or archival timestamp)"
	
	override fun run(): Unit = runBlocking {
		val resolvedConfigResult = configRepository.profileForRun(profile)
			.flatMap { (global, profileConfig) ->
				configOverrides.resolve(
					global, profileConfig, passwordCallback, secretReader, currentContext.readEnvvar
				)
			}
		if (resolvedConfigResult.isLeft()) {
			val error = resolvedConfigResult.leftOrNull()!!
			if (output.json) {
				echo(
					cliJson.encodeToString(
						JsonExtensionResult(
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
		val resolvedConfig = resolvedConfigResult.getOrNull()!!
		if (configOverrides.setsTimestampServer) {
			resolvedConfig.timestampServer.let { warnIfTimestampPasswordInClear(it?.url, it?.username) }
		}
		
		val parameters = ArchivingParameters(
			inputBytes = readDocument(inputFile, output.json) { error ->
				cliJson.encodeToString(JsonExtensionResult(success = false, error = error))
			},
			inputName = inputFile.fileName.toString(),
			targetLevel = targetLevel,
			resolvedConfig = resolvedConfig
		)

		extendUseCase(parameters).fold(
			ifLeft = { error ->
				if (output.json) {
					echo(
						cliJson.encodeToString(
							JsonExtensionResult(
								success = false,
								error = error.toJsonError()
							)
						)
					)
					throw ProgramResult(1)
				}
				failWith(error, "Extension Error")
			},
			ifRight = { result ->
				if (result.revocationDataMissing || result.fallsShortOf(targetLevel)) {
					reportIncompleteExtension(result, targetLevel)
				}
				val outputPath = outputFile.toAbsolutePath().toString()
				writeOutputFile(outputFile, result.outputBytes, output.json) { error ->
					cliJson.encodeToString(JsonExtensionResult(success = false, error = error))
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
					printExtensionResult(outputPath, result.newSignatureLevel)
				}
			}
		)
	}
	
	/**
	 * Report an extension that did not reach the [requested] level, or whose level could not be read back,
	 * or that lacks revocation data that level needs though it reads as reached, and end the command with a
	 * failure exit code without writing anything.
	 *
	 * [failWithIncompleteResult] tells why such a document is not written. The error is the message about
	 * the level, which names the one reached, or the missing revocation data where the level reads as
	 * reached, and its details are the other warnings, which name the certificates involved.
	 */
	private fun reportIncompleteExtension(result: ArchivingResult, requested: SignatureLevel): Nothing {
		val shortfall = if (result.fallsShortOf(requested)) {
			result.levelShortfall ?: LocalizableText.of(MessageKey.WARNING_LEVEL_UNCONFIRMED, requested.name)
		} else {
			null
		}
		val reasons = result.warnings - listOfNotNull(shortfall?.english()).toSet()
		val details = reasons.joinToString("; ").ifBlank { null }
		val error = shortfall?.let { ArchivingError.levelNotReached(it, details) }
			?: ArchivingError.revocationInfoFailed(details)
		failWithIncompleteResult("Extension incomplete", error, reasons, output.json) {
			cliJson.encodeToString(JsonExtensionResult(success = false, error = it))
		}
	}

	/**
	 * Print a formatted summary of the completed extension operation to stdout.
	 */
	private fun printExtensionResult(outputFile: String, newLevel: String) {
		if (output.quiet) return
		echo("═══════════════════════════════════════════════════════════════")
		echo("                     TIMESTAMP RESULT")
		echo("═══════════════════════════════════════════════════════════════")
		echo("✅ Document extended successfully")
		echo("")
		echo("Output file    : $outputFile")
		echo("New level      : $newLevel")
		echo("═══════════════════════════════════════════════════════════════")
	}
}

/**
 * Returns the PAdES levels that are valid extension targets (B-T and above).
 */
private fun extendableLevels() = SignatureLevel.entries.filter { it != SignatureLevel.PADES_BASELINE_B }
