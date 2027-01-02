package cz.pizavo.omnisign.commands.config.tl.build

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.mordant.terminal.Terminal
import cz.pizavo.omnisign.cli.failWith
import cz.pizavo.omnisign.data.service.TrustedListCompiler
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.SERVICE_STATUS_HINTS
import cz.pizavo.omnisign.domain.model.config.SERVICE_TYPE_HINTS
import cz.pizavo.omnisign.domain.model.config.TrustServiceDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import cz.pizavo.omnisign.extensions.*
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.io.path.absolute

/**
 * Interactive wizard that builds an entire [CustomTrustedListDraft] in a single session.
 *
 * The user is guided step by step:
 * 1. Draft metadata (territory, scheme operator name)
 * 2. One or more Trust Service Providers — name, optional trade name and info URL
 * 3. For each TSP: one or more services — name, type URI, status URI, signing cert
 * 4. Optional immediate compilation and registration as a trusted list source
 *
 * Required fields are re-prompted until a non-blank answer is given, and the territory until it is
 * a two-letter code ([promptTerritory]). A certificate's path and the output file's are read with
 * [pathFromAnswer], so a path pasted in quotes is taken without them.
 * Progress is persisted after each completed TSP so the session can be
 * resumed via the non-interactive subcommands.  If the user presses Ctrl+C
 * at any point the in-progress draft is deleted and the process exits cleanly.
 * A TSP that cannot be saved stops the wizard instead, with status 1, and the
 * draft is kept with the TSPs saved before it. So does the end of the input
 * ([InputEndedError]), which every later question would meet too.
 *
 * The name of a draft that exists already is refused before the first question, and nothing is
 * changed: the wizard would replace that draft, providers and services included, with the new one,
 * and Ctrl+C would then delete it. For the same reason it asks nothing while the configuration cannot
 * be read, since such a draft may be in it, and ends the same way when another program has created a
 * draft of that name by the time the scheme is to be saved.
 */
class TrustedListBuildCreate : CliktCommand(name = "create"), KoinComponent {
	private val manageTl: ManageTrustedListsUseCase by inject()
	private val compiler: TrustedListCompiler by inject()
	
	private val name by argument(
		help = "Name of the new draft, which no draft may have yet (also the default output file stem)"
	)
	
	private val profile by option(
		"--profile", "-p",
		help = "When registering the compiled TL, store it in this profile instead of the global config"
	)
	
	override fun help(context: Context): String =
		"Interactively build a complete trusted list draft in one guided session"
	
	@OptIn(ExperimentalAtomicApi::class)
	override fun run(): Unit = runBlocking {
		val existing = manageTl.getDraft(name)
		existing.onLeft { if (it is ConfigurationError.LoadFailed) failWith(it) }
		if (existing.isRight()) failWithExistingDraft()
		val draftCreated = AtomicBoolean(false)
		
		val shutdownHook = thread(start = false, name = "tl-wizard-cleanup") {
			if (draftCreated.load()) {
				runBlocking { manageTl.deleteDraft(name) }
			}
		}
		Runtime.getRuntime().addShutdownHook(shutdownHook)
		try {
			runWizard(terminal, draftCreated, shutdownHook)
		} catch (_: InputEndedError) {
			Runtime.getRuntime().removeShutdownHook(shutdownHook)
			if (draftCreated.load()) {
				echo(
					"❌ The input ended before the wizard finished. Draft '$name' keeps the scheme and every " +
							"provider finished so far; continue it with 'config tl build tsp add', 'service add' " +
							"and 'compile', or remove it with 'config tl build delete $name'.",
					err = true
				)
			} else {
				echo("❌ The input ended before the wizard finished, so no draft was saved.", err = true)
			}
			throw ProgramResult(1)
		}
	}
	
	/**
	 * Say that there is a draft named [name] already and that it was left as it is, and end with status 1.
	 */
	private fun failWithExistingDraft(): Nothing {
		echo(
			"❌ Draft '$name' exists already, so nothing was changed: the wizard starts a new draft, which " +
					"would replace it, providers and services included. Change its providers and services with " +
					"'config tl build tsp add' and 'service add', or delete it with " +
					"'config tl build delete $name' and run the wizard again.",
			err = true
		)
		throw ProgramResult(1)
	}
	
	/**
	 * Ask the wizard's questions on [t] and save the draft after the scheme step, setting
	 * [draftCreated], and after every provider, then offer to compile and register it. [shutdownHook],
	 * which deletes the draft when the user presses Ctrl+C, is removed once every provider is saved
	 * or one cannot be.
	 *
	 * @throws InputEndedError when the input ends before a question is answered.
	 */
	@OptIn(ExperimentalAtomicApi::class)
	private suspend fun runWizard(t: Terminal, draftCreated: AtomicBoolean, shutdownHook: Thread) {
		t.println("\n╔══════════════════════════════════════════════════════════╗")
		t.println("║     Trusted List Builder — interactive wizard            ║")
		t.println("╚══════════════════════════════════════════════════════════╝")
		t.println("  Draft name : $name")
		t.println("  Press Ctrl+C at any time to cancel and discard the draft.\n")
		
		t.println("── Step 1: Scheme information ───────────────────────────────")
		val territory = t.promptTerritory(default = "XX")
		
		val operatorName = t.promptRequired(
			"Scheme operator name",
			hint = "The organisation publishing this trusted list"
		)

		val schemeName = t.promptRequired(
			"Scheme name",
			default = name,
			hint = "What this list of trust anchors is called"
		)

		val schemeInformationUri = t.promptRequired(
			"Scheme information URI",
			hint = "Where readers can find out about this scheme"
		)

		t.println("\n  ── Scheme operator address ──────────────────────────────")
		t.println("  ETSI TS 119612 requires a postal and electronic address for the")
		t.println("  organisation publishing the list.")
		val operatorAddress = t.promptAddress(defaultCountry = territory)

		var draft = CustomTrustedListDraft(
			name = name,
			territory = territory,
			schemeOperatorName = operatorName,
			schemeOperatorAddress = operatorAddress,
			schemeName = schemeName,
			schemeInformationUri = schemeInformationUri,
		)
		manageTl.createDraft(draft).fold(
			ifLeft = { failWith(it, "Failed to save draft") },
			ifRight = { created -> if (!created) failWithExistingDraft() },
		)
		draftCreated.store(true)
		
		t.println("\n── Step 2: Trust Service Providers ──────────────────────────")
		var addAnotherTsp = t.confirm("Add a Trust Service Provider?", default = true)
		
		while (addAnotherTsp) {
			t.println("\n  ── New TSP ──────────────────────────────────────────────")
			val tspName = t.promptRequired("  TSP official name")
			val tradeName = t.promptOptional("  TSP trade/brand name", hint = "(optional — press Enter to skip)")
			val infoUrl = t.promptRequired("  TSP information URL", hint = "Homepage or registry entry")
			t.println("\n  ── Address for '$tspName' ───────────────────────────────")
			val tspAddress = t.promptAddress(defaultCountry = territory)

			val services = mutableListOf<TrustServiceDraft>()
			
			t.println("\n  ── Services for '$tspName' ──────────────────────────────")
			var addAnotherService = t.confirm("  Add a service to '$tspName'?", default = true)
			
			while (addAnotherService) {
				t.println("\n    ── New service ────────────────────────────────────────")
				val svcName = t.promptRequired("    Service name")
				val typeId = t.promptUriWithHints("Service type identifier", SERVICE_TYPE_HINTS.map { it.uri to it.label })
				val status = t.promptUriWithHints("Service status", SERVICE_STATUS_HINTS.map { it.uri to it.label })
				val certPath = t.promptCertPath()
				
				services += TrustServiceDraft(
					name = svcName,
					typeIdentifier = typeId,
					status = status,
					certificatePath = certPath
				)
				t.println("    ✔ Service '$svcName' added.")
				addAnotherService = t.confirm("  Add another service to '$tspName'?", default = false)
			}
			
			val tsp = TrustServiceProviderDraft(
				name = tspName,
				tradeName = tradeName,
				address = tspAddress,
				infoUrl = infoUrl,
				services = services,
			)
			manageTl.upsertTsp(name, tsp).fold(
				ifLeft = { error ->
					Runtime.getRuntime().removeShutdownHook(shutdownHook)
					failWith(error, "Failed to save TSP '$tspName'")
				},
				ifRight = { t.println("\n  ✅ TSP '$tspName' saved (${services.size} service(s)).") }
			)
			
			addAnotherTsp = t.confirm("\nAdd another Trust Service Provider?", default = false)
		}
		
		manageTl.getDraft(name).onRight { draft = it }
		Runtime.getRuntime().removeShutdownHook(shutdownHook)
		
		t.println("\n── Draft summary ────────────────────────────────────────────")
		t.println("  Name      : ${draft.name}")
		t.println("  Territory : ${draft.territory}")
		t.println("  Operator  : ${draft.schemeOperatorName}")
		t.println("  TSPs      : ${draft.trustServiceProviders.size}")
		draft.trustServiceProviders.forEach { tsp ->
			t.println("    ● ${tsp.name} — ${tsp.services.size} service(s)")
		}
		
		t.println("")
		if (!t.confirm("Compile to XML now?", default = true)) {
			t.println("\n✅ Draft '$name' saved. Compile later with:")
			t.println("   config tl build compile $name --out $name.xml")
			return
		}
		
		val defaultOut = "$name.xml"
		val outPath = t.promptOptional("Output file path", hint = "(press Enter for default: $defaultOut)")
			?.let { pathFromAnswer(it) }
			?.ifBlank { null }
			?: defaultOut
		val outputFile = compiledListPath(outPath)
		
		compileDraft(draft, outputFile, compiler, manageTl)
		t.println("\n✅ Trusted list written to: ${outputFile.absolute()}")
		
		if (t.confirm("Register this file as a custom trusted list source?", default = true)) {
			val scope = profile?.let { "profile '$it'" } ?: "global config"
			manageTl.addTrustedList(CustomTrustedListConfig(name, compiledListSource(outputFile)), profile).fold(
				ifLeft = { failWith(it, "Failed to register") },
				ifRight = {
					t.println("✅ Registered as trusted list '$name' in $scope.")
					unsignedListAdvice(name, profile).forEach { t.println(it) }
				}
			)
		} else {
			t.println("   To register later: config tl add --name $name --source ${outputFile.absolute()}")
		}
	}
}

