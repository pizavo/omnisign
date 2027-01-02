package cz.pizavo.omnisign.commands.config.tl.build

import arrow.core.left
import arrow.core.right
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.cli.withRelativeFile
import cz.pizavo.omnisign.commands.config.tl.trustedListSource
import cz.pizavo.omnisign.data.file.IncompleteWriteException
import cz.pizavo.omnisign.data.file.WriteRefusedException
import cz.pizavo.omnisign.data.service.TrustedListCompiler
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.SERVICE_TYPE_HINTS
import cz.pizavo.omnisign.domain.model.config.TrustServiceDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.config.TrustedListAddress
import cz.pizavo.omnisign.domain.model.config.withStatusStarts
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.usecase.ManageTrustedListsUseCase
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.koin.KoinExtension
import io.kotest.koin.KoinLifecycleMode
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.koin.dsl.module
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.time.Instant

/**
 * Behavioral tests for how the `config tl build` subcommands that change a draft, or turn it into a
 * trusted list, report a failure: `compile`, the `create` wizard, `delete`, `tsp remove` and the
 * `service` subcommands.
 *
 * Each says why on stderr and exits with status 1, so a script that builds a list step by step
 * stops at the first step that did not take. The `create` wizard saves the draft after the scheme
 * step and after every provider, each as answered; a save that fails stops it there, instead of
 * asking for more input that would not be saved either. Input that ends before every question is
 * answered stops it too, whatever kind of question meets the end, keeping what was saved and
 * neither compiling nor registering the draft. The wizard refuses the name of a draft that exists
 * before its first question, so it never replaces one. It asks for the territory again until it is a
 * two-letter code, rather than cutting a country's name short, and takes a certificate's path and the
 * output file's pasted in quotes without them. `service add` stores a certificate given by
 * a relative path by its absolute path, which `compile` finds whatever directory it runs in.
 * After registering the list it compiled, `compile --register` and the wizard both say that it is
 * unsigned and how to have it verified, naming the profile it went into; `compile` says so on
 * stderr, as a warning `--quiet` keeps while it leaves out the confirmations of `compile`, `delete`,
 * `tsp remove` and the `service` subcommands. Both also keep in the draft when the
 * status of each service began, as the list they wrote states it, and warn when they cannot. A list
 * that compiled but cannot be written is reported as every file a command writes is, with why and what
 * became of the file there, and is not registered.
 */
class TrustedListBuildTest : FunSpec({

	val manageTl: ManageTrustedListsUseCase = mockk()
	val compiler: TrustedListCompiler = mockk()

	extension(
		KoinExtension(
			module {
				single { manageTl }
				single { compiler }
			},
			mode = KoinLifecycleMode.Test,
		),
	)

	beforeTest {
		clearMocks(manageTl, compiler)
		coEvery { manageTl.getDraft(any()) } answers { ConfigurationError.draftNotFound(firstArg()).left() }
	}

	val tmpDir = tempdir()
	val certificate = tempfile(suffix = ".pem")
	val draft = CustomTrustedListDraft(name = "internal", territory = "CZ", schemeOperatorName = "OmniSign Test Operator")

	/** The answers the `create` wizard asks for before it first saves the draft. */
	val schemeAnswers = listOf(
		"CZ",
		"OmniSign Test Operator",
		"Internal trust anchors",
		"https://tl.omnisign.test",
		"Technicka 2",
		"Praha",
		"CZ",
		"",
		"",
		"mailto:tl@omnisign.test",
	)

	/** The answers that add one provider, with no services, once the draft is saved. */
	val providerAnswers = listOf(
		"y",
		"OmniSign Test TSP",
		"",
		"https://tsp.omnisign.test",
		"Technicka 2",
		"Praha",
		"CZ",
		"",
		"",
		"mailto:tsp@omnisign.test",
		"n",
	)

	test("compile names a draft that does not exist and exits non-zero") {
		coEvery { manageTl.getDraft("internal") } returns ConfigurationError.draftNotFound("internal").left()

		val result = Omnisign().test(listOf("config", "tl", "build", "compile", "internal"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No TL draft named 'internal' found"
		verify(exactly = 0) { compiler.compileTo(any(), any()) }
	}

	test("compile reports a draft that does not compile, and registers nothing") {
		coEvery { manageTl.getDraft("internal") } returns draft.right()
		every { compiler.compileTo(any(), any()) } throws IllegalStateException("the operator address is missing")

		val result = Omnisign().test(
			listOf(
				"config", "tl", "build", "compile", "internal",
				"--out", File(tmpDir, "internal.xml").absolutePath,
				"--register",
			),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Compilation failed: the operator address is missing"
		coVerify(exactly = 0) { manageTl.addTrustedList(any(), any()) }
	}

	test("compile says why a list could not be written and what became of the file there, and registers nothing") {
		val output = File(tmpDir, "refused.xml")
		val refused = WriteRefusedException(output.toPath(), WriteRefusedException.Refusal.READ_ONLY)
		val partWay = IncompleteWriteException(output.toPath(), IOException("No space left on device"))
		coEvery { manageTl.getDraft("internal") } returns draft.right()
		every { compiler.compileTo(any(), any()) } throwsMany listOf(refused, partWay)
		val command = listOf(
			"config", "tl", "build", "compile", "internal", "--out", output.absolutePath, "--register",
		)

		val refusal = Omnisign().test(command)
		val incomplete = Omnisign().test(command)

		refusal.statusCode shouldBe 1
		refusal.stdout shouldBe ""
		refusal.stderr.trim().lines() shouldBe listOf(
			"❌ Could not write ${output.absolutePath}: it is read-only",
			"Nothing was written there, and a file that was there is unchanged.",
		)
		incomplete.statusCode shouldBe 1
		incomplete.stderr.trim().lines() shouldBe listOf(
			"❌ Could not write ${output.absolutePath}: No space left on device",
			"It was being written in place, so what is there now may be incomplete.",
		)
		coVerify(exactly = 0) { manageTl.addTrustedList(any(), any()) }
		coVerify(exactly = 0) { manageTl.keepStatusStarts(any()) }
	}

	test("compile reports a list it compiled but could not register, and exits non-zero") {
		coEvery { manageTl.getDraft("internal") } returns draft.right()
		every { compiler.compileTo(any(), any()) } returnsArgument 0
		coEvery { manageTl.addTrustedList(any(), "ghost") } returns ConfigurationError.noProfileNamed("ghost").left()

		val result = Omnisign().test(
			listOf(
				"config", "tl", "build", "compile", "internal",
				"--out", File(tmpDir, "registered.xml").absolutePath,
				"--register", "--profile", "ghost",
			),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Failed to register: No profile named 'ghost' found"
	}

	test("compile writes <draft-name>.xml in the current directory without --out, and names its absolute path") {
		val written = slot<Path>()
		coEvery { manageTl.getDraft("internal") } returns draft.right()
		every { compiler.compileTo(any(), capture(written)) } returnsArgument 0

		val result = Omnisign().test(listOf("config", "tl", "build", "compile", "internal"))

		written.captured shouldBe Path("internal.xml")
		result.stdout shouldContain "Trusted list written to: ${File("internal.xml").absolutePath}"
	}

	test("compile reports a draft whose name makes no file name as one that does not compile") {
		coEvery { manageTl.getDraft(any()) } returns draft.right()
		every { compiler.compileTo(any(), any()) } returnsArgument 0

		val result = Omnisign().test(listOf("config", "tl", "build", "compile", "bad${Char(0)}name", "--register"))

		result.statusCode shouldBe 1
		result.stderr shouldStartWith "❌ Compilation failed: "
		result.stdout shouldBe ""
		coVerify(exactly = 0) { manageTl.addTrustedList(any(), any()) }
	}

	test("compile --register stores the address config tl add gives the file, percent-encoded and without ..") {
		val registered = slot<CustomTrustedListConfig>()
		coEvery { manageTl.getDraft("internal") } returns draft.right()
		every { compiler.compileTo(any(), any()) } returnsArgument 0
		coEvery { manageTl.addTrustedList(capture(registered), null) } returns Unit.right()

		listOf("my list.xml", "drafts/../my list.xml").map { File(tmpDir, it) }.forEach { output ->
			Omnisign().test(
				listOf("config", "tl", "build", "compile", "internal", "--out", output.absolutePath, "--register"),
			).statusCode shouldBe 0

			registered.captured shouldBe
				CustomTrustedListConfig("internal", trustedListSource(output.path) { true }.shouldBeRight())
			registered.captured.source shouldMatch Regex("file:///[^/].*/my%20list[.]xml")
			registered.captured.source shouldNotContain ".."
		}
	}

	/** The lines that say a registered list is unsigned and how to have it verified in [profile]. */
	fun unsignedAdvice(profile: String) = listOf(
		"⚠️ The compiled list is unsigned, so its signature will not be verified.",
		"   To have it verified, sign it with an enveloped XAdES signature,",
		"   then: config tl add --name internal --source <signed file> --signing-cert <cert> --profile $profile",
	)

	test("compile --register says that the list it registered is unsigned and how to have it verified") {
		coEvery { manageTl.getDraft("internal") } returns draft.right()
		every { compiler.compileTo(any(), any()) } returnsArgument 0
		coEvery { manageTl.addTrustedList(any(), "archive") } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "tl", "build", "compile", "internal",
				"--out", File(tmpDir, "advised.xml").absolutePath,
				"--register", "--profile", "archive",
			),
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "Registered as trusted list 'internal' in profile 'archive'."
		result.stderr.lines() shouldContainAll unsignedAdvice("archive")
		result.stderr shouldNotContain "No signing certificate"
	}

	test("compile --register with --quiet leaves out its confirmations and keeps its advice on stderr") {
		coEvery { manageTl.getDraft("internal") } returns draft.right()
		every { compiler.compileTo(any(), any()) } returnsArgument 0
		coEvery { manageTl.addTrustedList(any(), "archive") } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"--quiet", "config", "tl", "build", "compile", "internal",
				"--out", File(tmpDir, "advised.xml").absolutePath,
				"--register", "--profile", "archive",
			),
		)

		result.statusCode shouldBe 0
		result.stdout shouldBe ""
		result.stderr.lines() shouldContainAll unsignedAdvice("archive")
	}

	test("compile with --quiet leaves out the confirmation and the hint on registering the list") {
		coEvery { manageTl.getDraft("internal") } returns draft.right()
		every { compiler.compileTo(any(), any()) } returnsArgument 0
		val output = File(tmpDir, "unregistered.xml").absolutePath

		val quiet = Omnisign().test(listOf("--quiet", "config", "tl", "build", "compile", "internal", "--out", output))
		val plain = Omnisign().test(listOf("config", "tl", "build", "compile", "internal", "--out", output))

		quiet.statusCode shouldBe 0
		quiet.stdout shouldBe ""
		plain.stdout shouldContain "Trusted list written to: $output"
		plain.stdout shouldContain "To register it: config tl add --name internal --source $output"
	}

	val service = TrustServiceDraft("Internal CA", "CA/QC", "granted", certificate.absolutePath)

	/** The draft `internal` with one provider that has [services]. */
	fun draftWith(vararg services: TrustServiceDraft) = draft.copy(
		trustServiceProviders = listOf(TrustServiceProviderDraft(name = "TSP", services = services.toList())),
	)

	/** The draft [draftWith] gives [service], as the compiler returns it: with a start for the service's status. */
	val dated = draftWith(service).withStatusStarts(Instant.parse("2026-01-10T08:30:15Z")) { "sha256-ca" }

	test("compile keeps the draft as the compiler returns it, with the start the list states for a status") {
		coEvery { manageTl.getDraft("internal") } returns draftWith(service).right()
		every { compiler.compileTo(draftWith(service), any()) } returns dated
		coEvery { manageTl.keepStatusStarts(any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "compile", "internal", "--out", File(tmpDir, "dated.xml").absolutePath),
		)

		result.statusCode shouldBe 0
		result.stderr shouldBe ""
		coVerify(exactly = 1) { manageTl.keepStatusStarts(dated) }
	}

	test("compile saves nothing for a draft whose services all have a start, nor for one that does not compile") {
		val output = listOf("--out", File(tmpDir, "unchanged.xml").absolutePath)
		coEvery { manageTl.getDraft("internal") } returnsMany listOf(dated.right(), draftWith(service).right())
		every { compiler.compileTo(dated, any()) } returns dated
		every { compiler.compileTo(draftWith(service), any()) } throws IllegalStateException("incomplete")

		Omnisign().test(listOf("config", "tl", "build", "compile", "internal") + output).statusCode shouldBe 0
		Omnisign().test(listOf("config", "tl", "build", "compile", "internal") + output).statusCode shouldBe 1

		coVerify(exactly = 0) { manageTl.keepStatusStarts(any()) }
	}

	test("compile says, also with --quiet, that it could not keep the start and what to do, and the list stands") {
		coEvery { manageTl.getDraft("internal") } returns draftWith(service).right()
		every { compiler.compileTo(any(), any()) } returns dated
		coEvery { manageTl.keepStatusStarts(any()) } returns ConfigurationError.saveFailed(details = "disk full").left()

		val result = Omnisign().test(
			listOf(
				"--quiet", "config", "tl", "build", "compile", "internal",
				"--out", File(tmpDir, "undated.xml").absolutePath,
			),
		)

		result.statusCode shouldBe 0
		result.stdout shouldBe ""
		result.stderr shouldContain "⚠️ The draft could not be saved: Failed to save configuration"
		result.stderr shouldContain "compile the list again before you change the draft"
	}

	mapOf(
		"delete" to listOf("delete", "internal"),
		"tsp remove" to listOf("tsp", "remove", "internal", "Internal TSP"),
		"service add" to listOf(
			"service", "add", "internal", "Internal TSP",
			"--name", "Internal CA",
			"--type-id", "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
			"--status", "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
			"--cert", certificate.absolutePath,
		),
		"service remove" to listOf("service", "remove", "internal", "Internal TSP", "Internal CA"),
	).forEach { (name, command) ->
		test("$name with --quiet leaves out its confirmation") {
			coEvery { manageTl.deleteDraft("internal") } returns Unit.right()
			coEvery { manageTl.removeTsp("internal", "Internal TSP") } returns Unit.right()
			coEvery { manageTl.upsertService("internal", "Internal TSP", any()) } returns Unit.right()
			coEvery { manageTl.removeService("internal", "Internal TSP", "Internal CA") } returns Unit.right()

			val quiet = Omnisign().test(listOf("--quiet", "config", "tl", "build") + command)
			val plain = Omnisign().test(listOf("config", "tl", "build") + command)

			quiet.statusCode shouldBe 0
			quiet.stdout shouldBe ""
			plain.stdout shouldContain "✅"
		}
	}

	test("compile --register names no profile in its advice when it registered the list globally") {
		coEvery { manageTl.getDraft("internal") } returns draft.right()
		every { compiler.compileTo(any(), any()) } returnsArgument 0
		coEvery { manageTl.addTrustedList(any(), null) } returns Unit.right()

		val result = Omnisign().test(
			listOf(
				"config", "tl", "build", "compile", "internal",
				"--out", File(tmpDir, "advised.xml").absolutePath,
				"--register",
			),
		)

		result.statusCode shouldBe 0
		result.stderr.lines() shouldContain
			"   then: config tl add --name internal --source <signed file> --signing-cert <cert>"
	}

	test("create refuses the name of a draft that exists, asking nothing and changing nothing") {
		coEvery { manageTl.getDraft("internal") } returns draft.right()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers).joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Draft 'internal' exists already, so nothing was changed"
		result.stderr shouldContain "config tl build delete internal"
		result.stdout shouldNotContain "Scheme information"
		coVerify(exactly = 0) { manageTl.createDraft(any()) }
		coVerify(exactly = 0) { manageTl.upsertTsp(any(), any()) }
		coVerify(exactly = 0) { manageTl.deleteDraft(any()) }
	}

	test("create leaves alone a draft of its name that another program created while it asked for the scheme") {
		coEvery { manageTl.createDraft(any()) } returns false.right()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers).joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Draft 'internal' exists already, so nothing was changed"
		result.stdout shouldNotContain "Trust Service Providers"
		coVerify(exactly = 1) { manageTl.createDraft(any()) }
		coVerify(exactly = 0) { manageTl.upsertTsp(any(), any()) }
		coVerify(exactly = 0) { manageTl.deleteDraft(any()) }
	}

	test("create asks nothing and saves nothing when the configuration that may hold such a draft cannot be read") {
		coEvery { manageTl.getDraft("internal") } returns ConfigurationError.unreadable("/cfg/config.json").left()
		coEvery { manageTl.createDraft(any()) } returns true.right()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = schemeAnswers.joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "The configuration file /cfg/config.json cannot be read"
		result.stdout shouldNotContain "Scheme information"
		coVerify(exactly = 0) { manageTl.createDraft(any()) }
	}

	test("create stops when the draft cannot be saved, and exits non-zero") {
		coEvery { manageTl.createDraft(any()) } returns ConfigurationError.saveFailed(details = "disk full").left()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = schemeAnswers.joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Failed to save draft: Failed to save configuration"
		result.stdout shouldNotContain "Trust Service Providers"
		coVerify(exactly = 0) { manageTl.upsertTsp(any(), any()) }
	}

	test("create asks for the territory again until it is two letters, and stores it in upper case") {
		val savedDraft = slot<CustomTrustedListDraft>()
		coEvery { manageTl.createDraft(capture(savedDraft)) } returns
			ConfigurationError.saveFailed(details = "stop here").left()
		val answers = listOf("Slovakia", "S", " sk ") + schemeAnswers.drop(1).toMutableList().apply { set(5, "") }

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = answers.joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 1
		Regex.fromLiteral("rather than its name").findAll(result.stdout).count() shouldBe 2
		savedDraft.captured.territory shouldBe "SK"
		savedDraft.captured.schemeOperatorAddress?.countryName shouldBe "SK"
	}

	test("create stops at a provider it cannot save, and exits non-zero") {
		coEvery { manageTl.createDraft(any()) } returns true.right()
		coEvery { manageTl.upsertTsp("internal", any()) } returns
			ConfigurationError.saveFailed(details = "disk full").left()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers).joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Failed to save TSP 'OmniSign Test TSP': Failed to save configuration"
		result.stdout shouldNotContain "Add another Trust Service Provider?"
	}

	test("create saves the scheme, a provider and its service from complete answers, then stops if not compiling") {
		val savedDraft = slot<CustomTrustedListDraft>()
		val savedTsp = slot<TrustServiceProviderDraft>()
		coEvery { manageTl.createDraft(capture(savedDraft)) } returns true.right()
		coEvery { manageTl.upsertTsp("internal", capture(savedTsp)) } returns Unit.right()
		coEvery { manageTl.getDraft("internal") } returns
			ConfigurationError.draftNotFound("internal").left() andThen draft.right()
		val withdrawn = "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/withdrawn"
		val serviceAnswers = listOf("y", "Timestamping", "2", withdrawn, certificate.absolutePath, "n")

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers.dropLast(1) + serviceAnswers + listOf("n", "n"))
				.joinToString("\n"),
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "Draft 'internal' saved. Compile later with:"
		savedDraft.captured shouldBe CustomTrustedListDraft(
			name = "internal",
			territory = "CZ",
			schemeOperatorName = "OmniSign Test Operator",
			schemeOperatorAddress = TrustedListAddress(
				streetAddress = "Technicka 2",
				locality = "Praha",
				countryName = "CZ",
				electronicAddress = "mailto:tl@omnisign.test",
			),
			schemeName = "Internal trust anchors",
			schemeInformationUri = "https://tl.omnisign.test",
		)
		savedTsp.captured shouldBe TrustServiceProviderDraft(
			name = "OmniSign Test TSP",
			address = TrustedListAddress(
				streetAddress = "Technicka 2",
				locality = "Praha",
				countryName = "CZ",
				electronicAddress = "mailto:tsp@omnisign.test",
			),
			infoUrl = "https://tsp.omnisign.test",
			services = listOf(
				TrustServiceDraft(
					name = "Timestamping",
					typeIdentifier = SERVICE_TYPE_HINTS[1].uri,
					status = withdrawn,
					certificatePath = certificate.absolutePath,
				),
			),
		)
		verify(exactly = 0) { compiler.compileTo(any(), any()) }
	}

	test("create takes a certificate path and an output path pasted in quotes without the quotes") {
		val savedTsp = slot<TrustServiceProviderDraft>()
		val written = slot<Path>()
		coEvery { manageTl.createDraft(any()) } returns true.right()
		coEvery { manageTl.upsertTsp("internal", capture(savedTsp)) } returns Unit.right()
		coEvery { manageTl.getDraft("internal") } returns
			ConfigurationError.draftNotFound("internal").left() andThen draft.right()
		every { compiler.compileTo(any(), capture(written)) } returnsArgument 0
		val output = File(tmpDir, "quoted list.xml")
		val serviceAnswers = listOf("y", "Timestamping", "1", "1", " \"${certificate.absolutePath}\" ", "n")
		val compileAnswers = listOf("n", "y", "\"${output.absolutePath}\"", "n")

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers.dropLast(1) + serviceAnswers + compileAnswers)
				.joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 0
		result.stdout shouldNotContain "File not found or not readable"
		savedTsp.captured.services.single().certificatePath shouldBe certificate.absolutePath
		written.captured shouldBe output.toPath()
		result.stdout shouldContain "To register later: config tl add --name internal --source ${output.absolutePath}"
		coVerify(exactly = 0) { manageTl.addTrustedList(any(), any()) }
	}

	test("create keeps in the draft the start it stated for a service's status, as compile does") {
		val kept = mutableListOf<CustomTrustedListDraft>()
		coEvery { manageTl.createDraft(any()) } returns true.right()
		coEvery { manageTl.keepStatusStarts(capture(kept)) } returns Unit.right()
		coEvery { manageTl.upsertTsp("internal", any()) } returns Unit.right()
		coEvery { manageTl.getDraft("internal") } returns
			ConfigurationError.draftNotFound("internal").left() andThen draftWith(service).right()
		every { compiler.compileTo(draftWith(service), any()) } returns dated
		val serviceAnswers = listOf("y", "Timestamping", "1", "1", certificate.absolutePath, "n")
		val compileAnswers = listOf("n", "y", File(tmpDir, "wizard.xml").absolutePath, "n")

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers.dropLast(1) + serviceAnswers + compileAnswers)
				.joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "Trusted list written to: "
		kept.last() shouldBe dated
	}

	test("create says, as compile does, that the list it registered is unsigned and how to have it verified") {
		coEvery { manageTl.createDraft(any()) } returns true.right()
		coEvery { manageTl.upsertTsp("internal", any()) } returns Unit.right()
		coEvery { manageTl.getDraft("internal") } returns
			ConfigurationError.draftNotFound("internal").left() andThen draft.right()
		every { compiler.compileTo(any(), any()) } returnsArgument 0
		coEvery { manageTl.addTrustedList(any(), "archive") } returns Unit.right()
		val serviceAnswers = listOf("y", "Timestamping", "1", "1", certificate.absolutePath, "n")
		val compileAnswers = listOf("n", "y", File(tmpDir, "advised.xml").absolutePath, "y")

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal", "--profile", "archive"),
			stdin = (schemeAnswers + providerAnswers.dropLast(1) + serviceAnswers + compileAnswers)
				.joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 0
		result.stdout.lines() shouldContainAll unsignedAdvice("archive")
		result.stdout shouldNotContain "No signing certificate"
	}

	test("create asks again for a certificate whose path names no file, or is no path at all") {
		val savedTsp = slot<TrustServiceProviderDraft>()
		coEvery { manageTl.createDraft(any()) } returns true.right()
		coEvery { manageTl.upsertTsp("internal", capture(savedTsp)) } returns Unit.right()
		val absent = File(tmpDir, "absent.pem").absolutePath
		val certificateAnswers = listOf(absent, "bad${Char(0)}name.pem", tmpDir.absolutePath, certificate.absolutePath)

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers.dropLast(1) + listOf("y", "Timestamping", "1", "1") +
				certificateAnswers + listOf("n", "n", "n")).joinToString("\n", postfix = "\n"),
		)

		result.statusCode shouldBe 0
		result.stdout shouldContain "File not found or not readable: $absent"
		Regex.fromLiteral("File not found or not readable").findAll(result.stdout).count() shouldBe 3
		savedTsp.captured.services.single().certificatePath shouldBe certificate.absolutePath
	}

	test("create registers the list by the address compile gives it, and reports an output path that is none") {
		val registered = slot<CustomTrustedListConfig>()
		coEvery { manageTl.createDraft(any()) } returns true.right()
		coEvery { manageTl.upsertTsp("internal", any()) } returns Unit.right()
		val absent = ConfigurationError.draftNotFound("internal").left()
		coEvery { manageTl.getDraft("internal") } returnsMany listOf(absent, draft.right(), absent, draft.right())
		every { compiler.compileTo(any(), any()) } returnsArgument 0
		coEvery { manageTl.addTrustedList(capture(registered), null) } returns Unit.right()
		val output = File(tmpDir, "wizard list.xml")

		/** Run the wizard on complete answers, the last of which name [path] as the output file and register it. */
		fun createInto(path: String) = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers + listOf("n", "y", path, "y")).joinToString("\n", postfix = "\n"),
		)

		val result = createInto(output.absolutePath)
		val refused = createInto("bad${Char(0)}name.xml")

		result.stdout shouldContain "Trusted list written to: ${output.absolutePath}"
		registered.captured shouldBe
			CustomTrustedListConfig("internal", trustedListSource(output.path) { true }.shouldBeRight())
		refused.statusCode shouldBe 1
		refused.stderr shouldStartWith "❌ Compilation failed: "
		coVerify(exactly = 1) { manageTl.addTrustedList(any(), any()) }
	}

	test("create stops when the input ends before the scheme is saved, and saves nothing") {
		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = schemeAnswers.take(2).joinToString("\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "The input ended before the wizard finished, so no draft was saved."
		result.stdout shouldNotContain "This field is required."
		coVerify(exactly = 0) { manageTl.createDraft(any()) }
	}

	test("create stops at an optional question the input ends before, instead of skipping it") {
		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = schemeAnswers.take(7).joinToString("\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "so no draft was saved"
		result.stdout shouldNotContain "Postal code"
		coVerify(exactly = 0) { manageTl.createDraft(any()) }
	}

	test("create keeps the saved draft when the input ends at the service type list, saving no provider") {
		coEvery { manageTl.createDraft(any()) } returns true.right()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers.dropLast(1) + listOf("y", "Timestamping")).joinToString("\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Draft 'internal' keeps the scheme and every provider finished so far"
		result.stdout shouldNotContain "Enter a number from the list"
		coVerify(exactly = 0) { manageTl.upsertTsp(any(), any()) }
	}

	test("create keeps the saved draft when the input ends at the certificate question, saving no provider") {
		coEvery { manageTl.createDraft(any()) } returns true.right()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers.dropLast(1) + listOf("y", "Timestamping", "1", "1"))
				.joinToString("\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Draft 'internal' keeps the scheme and every provider finished so far"
		result.stdout shouldNotContain "File not found or not readable"
		coVerify(exactly = 0) { manageTl.upsertTsp(any(), any()) }
	}

	test("create neither compiles nor registers the draft when the input ends at a yes/no question") {
		coEvery { manageTl.createDraft(any()) } returns true.right()
		coEvery { manageTl.upsertTsp("internal", any()) } returns Unit.right()
		coEvery { manageTl.getDraft("internal") } returns
			ConfigurationError.draftNotFound("internal").left() andThen draft.right()
		every { compiler.compileTo(any(), any()) } returnsArgument 0
		coEvery { manageTl.addTrustedList(any(), any()) } returns Unit.right()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "create", "internal"),
			stdin = (schemeAnswers + providerAnswers + "n").joinToString("\n"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "Draft 'internal' keeps the scheme and every provider finished so far"
		result.stdout shouldContain "Compile to XML now?"
		verify(exactly = 0) { compiler.compileTo(any(), any()) }
		coVerify(exactly = 0) { manageTl.addTrustedList(any(), any()) }
	}

	test("delete names a draft that does not exist and exits non-zero") {
		coEvery { manageTl.deleteDraft("internal") } returns ConfigurationError.draftNotFound("internal").left()

		val result = Omnisign().test(listOf("config", "tl", "build", "delete", "internal"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No TL draft named 'internal' found"
	}

	test("tsp remove names a provider the draft does not have, and exits non-zero") {
		coEvery { manageTl.removeTsp("internal", "Missing TSP") } returns
			ConfigurationError.tspNotFound("Missing TSP", "internal").left()

		val result = Omnisign().test(listOf("config", "tl", "build", "tsp", "remove", "internal", "Missing TSP"))

		result.statusCode shouldBe 1
		result.stderr shouldContain "No TSP named 'Missing TSP' in draft 'internal'"
	}

	test("service add names a provider the draft does not have, and exits non-zero") {
		coEvery { manageTl.upsertService("internal", "Missing TSP", any()) } returns
			ConfigurationError.tspNotFound("Missing TSP", "internal").left()

		val result = Omnisign().test(
			listOf(
				"config", "tl", "build", "service", "add", "internal", "Missing TSP",
				"--name", "Internal CA",
				"--type-id", "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
				"--status", "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
				"--cert", certificate.absolutePath,
			),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "No TSP named 'Missing TSP' in draft 'internal'"
	}

	test("service add stores a certificate given by a relative path as its absolute path") {
		val added = slot<TrustServiceDraft>()
		coEvery { manageTl.upsertService("internal", "Internal TSP", capture(added)) } returns Unit.right()

		withRelativeFile("service.pem") { typed, stored ->
			val result = Omnisign().test(
				listOf(
					"config", "tl", "build", "service", "add", "internal", "Internal TSP",
					"--name", "Internal CA",
					"--type-id", "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
					"--status", "http://uri.etsi.org/TrstSvc/TrustedList/Svcstatus/granted",
					"--cert", typed,
				),
			)

			result.statusCode shouldBe 0
			added.captured.certificatePath shouldBe stored
		}
	}

	test("service remove names a service the provider does not have, and exits non-zero") {
		coEvery { manageTl.removeService("internal", "OmniSign Test TSP", "Missing") } returns
			ConfigurationError.serviceNotFound("Missing", "OmniSign Test TSP").left()

		val result = Omnisign().test(
			listOf("config", "tl", "build", "service", "remove", "internal", "OmniSign Test TSP", "Missing"),
		)

		result.statusCode shouldBe 1
		result.stderr shouldContain "No service named 'Missing' in TSP 'OmniSign Test TSP'"
	}
})
