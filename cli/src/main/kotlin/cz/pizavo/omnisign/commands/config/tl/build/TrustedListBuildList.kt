package cz.pizavo.omnisign.commands.config.tl.build

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.json.JsonTrustedListDraftList
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.cli.json.toJsonDraftSummary
import cz.pizavo.omnisign.cli.json.toJsonError
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * CLI subcommand for listing all stored TL builder drafts.
 *
 * Prints a summary line for every draft (name, territory, scheme-operator and TSP count), or with
 * `--json` a [JsonTrustedListDraftList].
 * Use `config tl build show <name>` to inspect a specific draft in detail.
 */
class TrustedListBuildList : CliktCommand(name = "list"), KoinComponent {
	private val manageTl: ManageTrustedListsUseCase by inject()
	private val output by requireObject<OutputConfig>()

	override fun help(context: Context): String = "List all stored TL builder drafts"

	override fun run(): Unit = runBlocking {
		manageTl.listDrafts().fold(
			ifLeft = { error ->
				if (output.json) {
					echo(cliJson.encodeToString(JsonTrustedListDraftList(success = false, error = error.toJsonError())))
					throw ProgramResult(1)
				}
				failWith(error)
			},
			ifRight = { drafts ->
				if (output.json) {
					val listed = JsonTrustedListDraftList(true, drafts.values.map { it.toJsonDraftSummary() })
					echo(cliJson.encodeToString(listed))
				} else if (drafts.isEmpty()) {
					echo("No TL builder drafts found. Create one with: config tl build create <name>")
				} else {
					echo("TL builder drafts (${drafts.size}):")
					drafts.values.forEach { draft ->
						echo("  ● ${draft.name}  [${draft.territory}]")
						echo("    Scheme operator: ${draft.schemeOperatorName.ifBlank { "(not set)" }}")
						echo("    TSPs           : ${draft.trustServiceProviders.size}")
					}
				}
			}
		)
	}
}
