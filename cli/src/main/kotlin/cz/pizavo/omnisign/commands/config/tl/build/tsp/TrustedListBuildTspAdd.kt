package cz.pizavo.omnisign.commands.config.tl.build.tsp

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import cz.pizavo.omnisign.cli.OutputConfig
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.config.TrustedListAddress
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Add a Trust Service Provider to a draft, or update the one of the same name (non-interactive).
 *
 * A draft is built up across several invocations, so running the command again for a provider the draft already has
 * completes that provider rather than starting it afresh: each option given replaces its field, and the provider keeps
 * its services, its place among the draft's providers and every field whose option is left out. An empty value clears
 * an optional field: the trade name, the state or the postal code. `--quiet` leaves out the confirmation and the note
 * on the provider's services.
 */
class TrustedListBuildTspAdd : CliktCommand(name = "add"), KoinComponent {
	private val manageTl: ManageTrustedListsUseCase by inject()
	private val output by requireObject<OutputConfig>()
	
	private val draftName by argument(help = "Draft name")
	private val tspName by option("--name", "-n", help = "Official name of the TSP").required()
	private val tradeName by option(
		"--trade-name",
		help = "Optional trade/brand name of the TSP; an empty value clears it",
	)
	private val infoUrl by option("--info-url", help = "URL pointing to the TSP's information page or registration")
	private val street by option("--street", help = "TSP street address (ETSI TS 119612 clause 5.4.4)")
	private val locality by option("--locality", help = "TSP town or city")
	private val country by option("--country", help = "TSP country name or ISO 3166-1 code")
	private val stateOrProvince by option("--state", help = "Optional TSP state or province; an empty value clears it")
	private val postalCode by option("--postal-code", help = "Optional TSP postal code; an empty value clears it")
	private val electronicAddress by option(
		"--electronic-address",
		help = "TSP contact URI, e.g. mailto:info@tsp.example or https://tsp.example/contact"
	)

	override fun help(context: Context): String =
		"Add a Trust Service Provider to a draft, or update the one of that name; options left out keep their values"

	/**
	 * Assemble the supplied address options over [existing], the address the provider already has, or return
	 * [existing] as it is when no address option was given. An address whose every part is left empty is no address,
	 * so the result is then `null` rather than a hollow address, whether the provider had none and was given only
	 * empty values or the values given emptied every part it had.
	 *
	 * A partially supplied address is kept rather than rejected here: the draft is an in-progress
	 * definition, and [cz.pizavo.omnisign.domain.port.TrustedListCompilerPort] names every gap when
	 * the list is eventually compiled.
	 */
	private fun address(existing: TrustedListAddress?): TrustedListAddress? {
		val given = listOfNotNull(street, locality, country, stateOrProvince, postalCode, electronicAddress)
		if (given.isEmpty()) return existing
		val address = TrustedListAddress(
			streetAddress = street ?: existing?.streetAddress ?: "",
			locality = locality ?: existing?.locality ?: "",
			countryName = country ?: existing?.countryName ?: "",
			stateOrProvince = optional(stateOrProvince, existing?.stateOrProvince),
			postalCode = optional(postalCode, existing?.postalCode),
			electronicAddress = electronicAddress ?: existing?.electronicAddress ?: "",
		)
		val parts = with(address) {
			listOfNotNull(streetAddress, locality, countryName, stateOrProvince, postalCode, electronicAddress)
		}
		return address.takeIf { parts.any { it.isNotBlank() } }
	}

	/**
	 * The provider to store: [existing] with the given options applied and its services kept, or a new provider when
	 * the draft has none of this name.
	 */
	private fun provider(existing: TrustServiceProviderDraft?): TrustServiceProviderDraft =
		existing?.copy(
			tradeName = optional(tradeName, existing.tradeName),
			address = address(existing.address),
			infoUrl = infoUrl ?: existing.infoUrl,
		) ?: TrustServiceProviderDraft(
			name = tspName,
			tradeName = optional(tradeName, null),
			address = address(null),
			infoUrl = infoUrl ?: "",
		)

	/**
	 * The value of an optional field: [kept] when its option was left out, and otherwise [given], or `null` when it was
	 * given empty, so that an empty value clears the field instead of storing a blank one.
	 */
	private fun optional(given: String?, kept: String?): String? = if (given == null) kept else given.ifBlank { null }

	override fun run(): Unit = runBlocking {
		val existing = manageTl.getDraft(draftName).fold(
			ifLeft = { failWith(it) },
			ifRight = { draft -> draft.trustServiceProviders.firstOrNull { it.name == tspName } },
		)
		manageTl.upsertTsp(draftName, provider(existing)).fold(
			ifLeft = { failWith(it) },
			ifRight = {
				if (output.quiet) return@fold
				val services = existing?.services?.size ?: 0
				echo(
					if (existing == null) "✅ TSP '$tspName' added to draft '$draftName'."
					else "✅ TSP '$tspName' updated in draft '$draftName'."
				)
				when (services) {
					0 -> echo("   Add services with: config tl build service add $draftName \"$tspName\" ...")
					1 -> echo("   Its service is kept.")
					else -> echo("   Its $services services are kept.")
				}
			}
		)
	}
}



