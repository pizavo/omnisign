package cz.pizavo.omnisign.commands

import arrow.core.flatMap
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.enum
import com.github.ajalt.clikt.parameters.types.path
import cz.pizavo.omnisign.cli.NOTHING_WRITTEN
import cz.pizavo.omnisign.cli.OperationConfigOptions
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.echoWriteFailure
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.json.JsonError
import cz.pizavo.omnisign.cli.json.JsonValidationResult
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.cli.json.toJsonError
import cz.pizavo.omnisign.cli.json.toJsonResult
import cz.pizavo.omnisign.cli.overwrittenInput
import cz.pizavo.omnisign.cli.profileForRun
import cz.pizavo.omnisign.cli.readDocument
import cz.pizavo.omnisign.cli.writeFailureOf
import cz.pizavo.omnisign.data.preferences.loadFormatPreferences
import cz.pizavo.omnisign.data.secret.EnvironmentSecretReader
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.text.shownUrl
import cz.pizavo.omnisign.domain.model.validation.*
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ValidateDocumentUseCase
import cz.pizavo.omnisign.platform.PasswordCallback
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.nio.file.InvalidPathException
import java.nio.file.Path
import kotlin.io.path.Path

/**
 * CLI command for validating signed PDF documents.
 *
 * The exit status gives the verdict, so a script can act on it without reading the report: 0 when
 * every signature is valid, 2 when one is not, 3 when the result could not be determined, and 4
 * when the document has no signatures. Status 1 means the command could not do all it was asked: the
 * document could not be validated at all, or it was, and its verdict is printed, but the raw report
 * `--report-out` asks for could not be written, which stderr then says together with the verdict. With
 * `--quiet` the report is left out and only such a failure is printed, while `--json` output stays
 * complete.
 */
class Validate : CliktCommand(
	name = "validate",
), KoinComponent {
	private val validateUseCase: ValidateDocumentUseCase by inject()
	private val configRepository: ConfigRepository by inject()
	private val passwordCallback: PasswordCallback by inject()
	private val secretReader: EnvironmentSecretReader by inject()
	private val output by requireObject<OutputConfig>()

	private val file by option("-f", "--file", help = "Path to the PDF file to validate")
		.path(
			mustExist = true,
			canBeDir = false,
			mustBeReadable = true,
		).required()

	private val policy by option("-p", "--policy", help = "Path to custom validation policy file")
		.path(mustExist = true, canBeDir = false, mustBeReadable = true)

	private val profile by option(
		"--profile",
		help = "Use a named configuration profile for this operation"
	)

	private val detailed by option(
		"-d",
		"--detailed",
		help = "Show detailed validation output: every certificate's full parsed dump, the raw DSS signature/timestamp IDs, and the resolved configuration"
	).flag(default = false)

	private val reportOut by option(
		"--report-out",
		help = "Write the raw DSS report to this file path (XML format chosen by --report-format). If it cannot be " +
				"written, the verdict is still printed, and the command ends with status 1"
	).path(canBeDir = false)

	private val reportFormat by option(
		"--report-format",
		help = "Format of the raw report written by --report-out (${RawReportFormat.entries.joinToString { it.name }}). Default: XML_DETAILED"
	).enum<RawReportFormat>().default(RawReportFormat.XML_DETAILED)

	private val configOverrides by OperationConfigOptions()

	override fun help(context: Context): String =
		"Validate a signed PDF document"

	override fun run(): Unit = runBlocking {
		refuseReportOver(mapOf("--file" to file, "--policy" to policy))
		val resolvedConfigResult = configRepository.profileForRun(profile)
			.flatMap { (global, profileConfig) ->
				configOverrides.resolve(
					global, profileConfig, passwordCallback, secretReader, currentContext.readEnvvar
				)
			}
		if (resolvedConfigResult.isLeft()) {
			val error = resolvedConfigResult.leftOrNull()!!
			if (output.json) {
				echo(cliJson.encodeToString(JsonValidationResult(
					success = false,
					error = error.toJsonError()
						.copy(message = "Configuration Error: ${error.message}")
				)))
				throw ProgramResult(1)
			}
			failWith(error, "Configuration Error")
		}
		val resolvedConfig = resolvedConfigResult.getOrNull()!!
		refuseReportOver(mapOf(CONFIGURED_POLICY to configuredPolicyFile(resolvedConfig)))

		val parameters = ValidationParameters(
			inputBytes = readDocument(file, output.json) { error ->
				cliJson.encodeToString(JsonValidationResult(success = false, error = error))
			},
			inputName = file.fileName.toString(),
			customPolicyPath = policy?.toAbsolutePath()?.toString(),
			resolvedConfig = resolvedConfig,
			rawReportFormats = if (reportOut == null) emptySet() else setOf(reportFormat),
		)

		validateUseCase(parameters).fold(
			ifLeft = { error ->
				if (output.json) {
					echo(cliJson.encodeToString(JsonValidationResult(
						success = false,
						error = error.toJsonError()
					)))
					throw ProgramResult(1)
				}
				failWith(error, "Validation Error")
			},
			ifRight = { report ->
				val writeFailure = reportOut?.let { writeRawReport(report, it) }
				val written = reportOut?.toAbsolutePath()?.takeIf { writeFailure == null }
				if (output.json) {
					echo(cliJson.encodeToString(report.toJsonResult(rawReportPath = written?.toString())))
				} else if (!output.quiet) {
					printValidationReport(report, parameters, resolvedConfig)
					written?.let { echo("\n📄 Raw report (${reportFormat.name}) written to: $it") }
				}
				if (writeFailure != null) {
					echoWriteFailure(writeFailure)
					echo(
						"The document was validated all the same, with the result ${report.overallResult}.",
						err = true
					)
					throw ProgramResult(1)
				}
				exitStatusOf(report).takeIf { it != 0 }?.let { throw ProgramResult(it) }
			}
		)
	}

	/**
	 * Write the raw DSS report [report] carries in the format --report-format asks for to the file at [path].
	 *
	 * @return `null` once it is written, or why it could not be, for the command to say after the verdict, which a
	 *   missing file must not hide.
	 */
	private fun writeRawReport(report: ValidationReport, path: Path): JsonError? {
		val xml = report.rawReports[reportFormat] ?: return JsonError(
			message = "Could not write $path: the validation could not produce the ${reportFormat.name} report",
			details = NOTHING_WRITTEN,
		)
		return writeFailureOf(path, xml.encodeToByteArray())
	}

	/**
	 * End the command with a usage error when --report-out names one of [inputs], each given under what the error
	 * calls it, so that the report would overwrite that input.
	 */
	private fun refuseReportOver(inputs: Map<String, Path?>) {
		overwrittenInput(reportOut, inputs)?.let { input ->
			failWithUsageError(
				"--report-out names the same file as $input, so the report would overwrite it. " +
						"Choose another path for --report-out."
			)
		}
	}

	/**
	 * The validation policy file [config] names, which the validation reads when [config] selects
	 * [ValidationPolicyType.CUSTOM_FILE] and the run is given no --policy; `null` otherwise, and for a path that is
	 * no valid path at all, which the validation reports itself.
	 */
	private fun configuredPolicyFile(config: ResolvedConfig): Path? {
		val path = config.validation.customPolicyPath
				?.takeIf { policy == null && config.validation.policyType == ValidationPolicyType.CUSTOM_FILE }
				?: return null
		return try {
			Path(path)
		} catch (_: InvalidPathException) {
			null
		}
	}

	/**
	 * End the command with status 1 because its options cannot be used as given, after printing [message]: as a
	 * JSON result with `--json`, or on stderr otherwise.
	 *
	 * @throws ProgramResult with status 1, always.
	 */
	private fun failWithUsageError(message: String): Nothing {
		if (output.json) {
			echo(cliJson.encodeToString(JsonValidationResult(success = false, error = JsonError(message = message))))
		} else {
			echo("❌ $message", err = true)
		}
		throw ProgramResult(1)
	}

	/**
	 * The exit status that gives the verdict on [report], its [ValidationReport.overallResult].
	 */
	private fun exitStatusOf(report: ValidationReport): Int = when (report.overallResult) {
		ValidationResult.VALID -> 0
		ValidationResult.INVALID -> EXIT_INVALID
		ValidationResult.INDETERMINATE -> EXIT_INDETERMINATE
		ValidationResult.NO_SIGNATURES -> EXIT_NO_SIGNATURES
	}

	/**
	 * Print the validation report as plain text via [toPlainText] — the same rendering the desktop
	 * `.txt` export uses, so the terminal and the export never drift and both carry the full
	 * certificate chain and revocation evidence. [detailed] is forwarded to name each signature and
	 * timestamp by its DSS identifier and to expand every certificate into its full parsed dump, and
	 * every date is written in the format `config date-format` set.
	 *
	 * Two CLI-only additions wrap that shared body: in [detailed] mode the resolved configuration that
	 * was actually applied, and — for a [ValidationResult.VALID] signature whose timestamps report
	 * [ValidationIndication.INDETERMINATE] — a note explaining why that is expected and not a problem.
	 * The body's trailing line breaks are trimmed, because `echo` ends the line itself: the output ends
	 * with one line break, and each addition prints the blank line that sets it apart.
	 */
	private fun printValidationReport(
		report: ValidationReport,
		parameters: ValidationParameters,
		resolvedConfig: ResolvedConfig?,
	) {
		echo(report.toPlainText(detailed = detailed, dateFormat = loadFormatPreferences().dateFormat).trimEnd())

		if (detailed) {
			echo("")
			echo("── Configuration ──")
			echo("Policy: ${appliedPolicy(parameters, resolvedConfig)}")
			echo("Revocation: ${if (resolvedConfig?.validation?.checkRevocation != false) "Enabled" else "Disabled"}")
			echo("EU LOTL: ${if (resolvedConfig?.validation?.useEuLotl != false) "Enabled" else "Disabled"}")
			val trustedLists = resolvedConfig?.validation?.customTrustedLists.orEmpty()
			if (trustedLists.isNotEmpty()) {
				echo("Trusted lists:")
				trustedLists.forEach { echo("• ${it.name} (${shownUrl(it.source)})") }
			}
		}

		val expectedIndeterminate = report.overallResult == ValidationResult.VALID &&
			report.timestamps.any { it.indication == ValidationIndication.INDETERMINATE }
		if (expectedIndeterminate) {
			echo("")
			echo("Note: timestamps shown INDETERMINATE are a normal artefact of DSS's strict ETSI EN")
			echo("319 102-1 standalone validation — each timestamp is verified in isolation, so the TSA")
			echo("certificate's revocation cannot always be proven at its exact production time. The")
			echo("overall result above is authoritative; renew the archive timestamp periodically to keep")
			echo("the chain cryptographically provable.")
		}
	}

	/**
	 * The validation policy [parameters] were validated under, as the detailed output names it, chosen as the
	 * validation chooses it: the [ValidationPolicyType.CUSTOM_FILE] policy with the file --policy gives, or with the
	 * file [config] names while [config] selects that policy, and otherwise the policy [config] selects, without a
	 * file. A file stored for the custom policy is thus left out while another policy is used.
	 */
	private fun appliedPolicy(parameters: ValidationParameters, config: ResolvedConfig?): String {
		val validation = config?.validation
		val policyFile = parameters.customPolicyPath
			?: validation?.takeIf { it.policyType == ValidationPolicyType.CUSTOM_FILE }?.customPolicyPath
		return policyFile?.let { "${ValidationPolicyType.CUSTOM_FILE.name} ($it)" }
			?: (validation?.policyType ?: ValidationPolicyType.DEFAULT_ETSI).name
	}

	private companion object {
		/** Exit status for a document with a signature that is not valid ([ValidationResult.INVALID]). */
		const val EXIT_INVALID = 2

		/** Exit status for a document whose result could not be determined ([ValidationResult.INDETERMINATE]). */
		const val EXIT_INDETERMINATE = 3

		/** Exit status for a document that has no signatures ([ValidationResult.NO_SIGNATURES]). */
		const val EXIT_NO_SIGNATURES = 4

		/** What a usage error calls the validation policy file the configuration names. */
		const val CONFIGURED_POLICY = "the validation policy file the configuration names"
	}
}
