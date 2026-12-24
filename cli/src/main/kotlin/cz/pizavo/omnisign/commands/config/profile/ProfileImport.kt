package cz.pizavo.omnisign.commands.config.profile

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.warnIfTimestampPasswordInClear
import cz.pizavo.omnisign.domain.model.config.enums.ConfigFormat
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.usecase.ConfigArchiveUseCase
import cz.pizavo.omnisign.domain.usecase.ExportImportConfigUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.io.path.Path
import kotlin.io.path.readBytes

/**
 * CLI subcommand that imports a profile and upserts it into the configuration.
 *
 * A ZIP archive produced by `config profile export` is detected automatically and its bundled
 * trusted certificates are restored into the imported profile's trust scope; a plain configuration
 * file (the legacy text format) is still accepted, with its format inferred from the extension or
 * `--format`. After the import it warns, as `config profile create` does, when the profile's own
 * timestamp server receives its password in clear text.
 *
 * Usage examples:
 * ```
 * omnisign config profile import my-profile.zip
 * omnisign config profile import my-profile.zip --name renamed-profile
 * omnisign config profile import legacy-profile.yaml
 * ```
 */
class ProfileImport : CliktCommand(name = "import"), KoinComponent {
	private val archive: ConfigArchiveUseCase by inject()
	private val exportImport: ExportImportConfigUseCase by inject()
	private val configRepository: ConfigRepository by inject()

	private val inputFile by argument(
		help = "Source file path: a ZIP archive, or a plain profile file in the legacy text format."
	)

	private val format by option(
		"--format", "-f",
		help = "Format of a legacy plain profile file (${ConfigFormat.entries.joinToString { it.name }}). " +
				"Ignored for ZIP archives; inferred from the input file extension when omitted."
	).enum<ConfigFormat>()

	private val name by option(
		"--name", "-n",
		help = "Override the profile name from the file. If omitted, the name embedded in the file is used."
	)

	override fun help(context: Context): String =
		"Import a profile from a ZIP archive or legacy text file"

	override fun run(): Unit = runBlocking {
		val bytes = runCatching { Path(inputFile).readBytes() }.getOrElse { e ->
			echo("❌ Cannot read file '$inputFile': ${e.message}", err = true)
			throw ProgramResult(1)
		}

		val result = if (ConfigArchiveUseCase.isArchive(bytes)) {
			archive.importProfile(bytes, name)
		} else {
			val resolvedFormat = resolveFormat(inputFile, format) ?: throw ProgramResult(1)
			exportImport.importProfile(bytes.decodeToString(), resolvedFormat, name)
		}

		val savedName = result.fold(
			ifLeft = { failWith(it, "Import failed") },
			ifRight = { savedName ->
				echo("✅ Profile '$savedName' imported from $inputFile")
				savedName
			}
		)
		val saved = configRepository.getCurrentConfig().profiles[savedName]
		warnIfTimestampPasswordInClear(global = null, profiles = mapOf(savedName to saved?.timestampServer))
	}

	/**
	 * The format to read [filePath] in: [explicit] when it is given, or else the one the file's extension names.
	 * Prints an error and returns `null` when the extension names none.
	 */
	private fun resolveFormat(filePath: String, explicit: ConfigFormat?): ConfigFormat? {
		if (explicit != null) return explicit
		val extension = filePath.substringAfterLast('.', "")
		val inferred = ConfigFormat.fromExtension(extension)
		if (inferred == null) {
			echo(
				"❌ Cannot infer format from extension '.$extension'. " +
						"Use --format to specify it explicitly.",
				err = true
			)
		}
		return inferred
	}
}
