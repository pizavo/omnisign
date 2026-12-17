package cz.pizavo.omnisign.commands.config.tl.build

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.arguments.argument
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.cli.json.JsonTrustedListDraftResult
import cz.pizavo.omnisign.cli.json.cliJson
import cz.pizavo.omnisign.cli.json.toJsonDraft
import cz.pizavo.omnisign.cli.json.toJsonError
import cz.pizavo.omnisign.domain.model.config.TrustedListAddress
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Render an address on one line, or say it is missing.
 *
 * A draft is routinely shown mid-authoring, so an absent address is expected rather than an error —
 * but it does stop the list compiling, which is why it is spelled out rather than left blank. So
 * does a mandatory part an address lacks, which is named after the parts it has, as
 * `Praha (missing: street address, country, electronic address — required to compile)`.
 */
private fun TrustedListAddress?.describe(): String {
	if (this == null) return "(not set — required to compile)"
	val written = listOfNotNull(
		streetAddress.takeIf { it.isNotBlank() },
		postalCode?.takeIf { it.isNotBlank() },
		locality.takeIf { it.isNotBlank() },
		stateOrProvince?.takeIf { it.isNotBlank() },
		countryName.takeIf { it.isNotBlank() },
		electronicAddress.takeIf { it.isNotBlank() },
	).joinToString(", ")
	val missing = missingParts()
	if (missing.isEmpty()) return written
	return "$written (missing: ${missing.joinToString(", ")} — required to compile)".trimStart()
}

/**
 * The parts of this address that ETSI TS 119612 requires and it lacks, named as the compiler names
 * them when it refuses the draft, in the order the address is written.
 */
private fun TrustedListAddress.missingParts(): List<String> = buildList {
	if (streetAddress.isBlank()) add("street address")
	if (locality.isBlank()) add("locality")
	if (countryName.isBlank()) add("country")
	if (electronicAddress.isBlank()) add("electronic address")
}

/**
 * Show the current state of a TL builder draft; with `--json`, as a [JsonTrustedListDraftResult].
 */
class TrustedListBuildShow : CliktCommand(name = "show"), KoinComponent {
	private val manageTl: ManageTrustedListsUseCase by inject()
	private val output by requireObject<OutputConfig>()

	private val name by argument(help = "Draft name")

	override fun help(context: Context): String = "Show the contents of a TL builder draft"

	override fun run(): Unit = runBlocking {
		manageTl.getDraft(name).fold(
			ifLeft = { error ->
				if (output.json) {
					val failed = JsonTrustedListDraftResult(success = false, error = error.toJsonError())
					echo(cliJson.encodeToString(failed))
					throw ProgramResult(1)
				}
				failWith(error)
			},
			ifRight = { draft ->
				if (output.json) {
					echo(cliJson.encodeToString(JsonTrustedListDraftResult(success = true, draft = draft.toJsonDraft())))
					return@fold
				}
				echo("Draft          : ${draft.name}")
				echo("Territory      : ${draft.territory}")
				echo("Scheme name    : ${draft.schemeName.ifBlank { "(not set)" }}")
				echo("Scheme info URI: ${draft.schemeInformationUri.ifBlank { "(not set)" }}")
				echo("Scheme operator: ${draft.schemeOperatorName.ifBlank { "(not set)" }}")
				echo("Operator addr. : ${draft.schemeOperatorAddress.describe()}")
				echo("Status approach: ${draft.statusDeterminationApproach}")
				echo("History period : ${draft.historicalInformationPeriod} day(s)")
				if (draft.trustServiceProviders.isEmpty()) {
					echo("TSPs           : (none)")
				} else {
					echo("TSPs:")
					draft.trustServiceProviders.forEach { tsp ->
						echo("  ● ${tsp.name}${tsp.tradeName?.let { " ($it)" } ?: ""}")
						echo("    Info URL : ${tsp.infoUrl.ifBlank { "(not set)" }}")
						echo("    Address  : ${tsp.address.describe()}")
						if (tsp.services.isEmpty()) {
							echo("    Services : (none — at least one required to compile)")
						} else {
							tsp.services.forEach { svc ->
								echo("    ▸ ${svc.name}")
								echo("      Type  : ${svc.typeIdentifier}")
								echo("      Status: ${svc.status}")
								echo("      Cert  : ${svc.certificatePath}")
							}
						}
					}
				}
			}
		)
	}
}

