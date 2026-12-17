package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.TokenInfo
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.lang.module.ModuleDescriptor
import java.lang.module.ModuleFinder
import java.lang.module.ModuleReader
import java.lang.module.ModuleReference
import java.net.URI
import java.util.Optional
import java.util.stream.Stream

/**
 * Verifies [Pkcs11DiagnosticsService] correctly classifies subprocess outcomes, builds the
 * per-layer breakdown from the injected [Pkcs11CandidateCollector] helpers, routes the
 * final token list through the shared dedup helper ([Pkcs11TokenInfoDeduplicator.buildTokenInfoList]),
 * probes with the configured probe timeout, which it reports, and runs the `p11-kit` and
 * `pkg-config` helper commands on Linux only, without stalling on a full pipe.
 *
 * The probe seam is the injected [Pkcs11Prober] mock. Every service a spec builds is given a
 * process starter that runs the helper commands as [FakePipedProcess]es, whatever operating
 * system the spec names or runs on, so no spec starts a real process.
 */
class Pkcs11DiagnosticsServiceTest : FunSpec({

	afterEach { unmockkAll() }

	fun newDeduplicator(): Pkcs11TokenInfoDeduplicator = mockk<Pkcs11TokenInfoDeduplicator>().also { d ->
		every { d.buildTokenInfoList(any()) } returns emptyList()
	}

	fun newCandidateCollector(): Pkcs11CandidateCollector = mockk<Pkcs11CandidateCollector>().also { c ->
		every { c.discoverViaOs(any(), any()) } returns emptyList()
		every { c.collectCandidates(any(), any()) } returns emptyList()
		every { c.isPkcs11FileName(any()) } returns false
		every { c.deriveMiddlewareName(any()) } answers { firstArg() }
	}

	fun newProber(): Pkcs11Prober = mockk<Pkcs11Prober>().also { p ->
		every { p.runProbe(any(), any()) } returns null
		every { p.runCertProbe(any(), any()) } returns null
		every { p.parseIdentities(any(), any()) } returns emptyList()
	}

	fun newConfigRepo(): ConfigRepository = mockk<ConfigRepository>().also { repo ->
		coEvery { repo.getCurrentConfig() } returns AppConfig(global = GlobalConfig())
	}

	fun newPcscMonitor(): PcscMonitorService = mockk<PcscMonitorService>().also { monitor ->
		every { monitor.currentReaders() } returns emptyList()
	}

	/**
	 * A named module with no classes, in a layer of its own, which no option has given native access and to which
	 * no JDK module opens a package, unlike the unnamed module the specs run in.
	 */
	fun isolatedModule(): Module {
		val descriptor = ModuleDescriptor.newModule("omnisign.diagnostics.isolated").build()
		val reference = object : ModuleReference(descriptor, null) {
			override fun open(): ModuleReader = object : ModuleReader {
				override fun find(name: String): Optional<URI> = Optional.empty()
				override fun list(): Stream<String> = Stream.empty()
				override fun close() = Unit
			}
		}
		val finder = object : ModuleFinder {
			override fun find(name: String): Optional<ModuleReference> =
				Optional.ofNullable(reference.takeIf { name == descriptor.name() })

			override fun findAll(): Set<ModuleReference> = setOf(reference)
		}
		val boot = ModuleLayer.boot()
		val configuration = boot.configuration().resolve(finder, ModuleFinder.of(), setOf(descriptor.name()))
		val layer = boot.defineModulesWithOneLoader(configuration, ClassLoader.getSystemClassLoader())
		return layer.findModule(descriptor.name()).get()
	}

	/** A configuration whose `pkcs11ProbeTimeoutSeconds` is [seconds]. */
	fun configRepoWithProbeTimeout(seconds: Long): ConfigRepository = mockk<ConfigRepository>().also { repo ->
		coEvery { repo.getCurrentConfig() } returns AppConfig(global = GlobalConfig(pkcs11ProbeTimeoutSeconds = seconds))
	}

	/**
	 * A process starter that starts nothing: it adds each command line to [started] and hands back a
	 * [FakePipedProcess] that prints [outputs]' entry for that command line, or nothing, and exits.
	 */
	fun fakeStarter(
		started: MutableList<List<String>> = mutableListOf(),
		outputs: Map<List<String>, String> = emptyMap(),
	): (ProcessBuilder) -> Process = { builder ->
		val command = builder.command().toList()
		started += command
		FakePipedProcess(builder, stdout = outputs[command].orEmpty())
	}

	/**
	 * A service on an operating system named [osName] whose helper commands run through
	 * [fakeStarter] with [started] and [outputs].
	 */
	fun serviceOn(
		osName: String,
		started: MutableList<List<String>>,
		outputs: Map<List<String>, String> = emptyMap(),
	) = Pkcs11DiagnosticsService(
		newDeduplicator(), newCandidateCollector(), newProber(), newConfigRepo(), newPcscMonitor(),
		startProcess = fakeStarter(started, outputs),
		osName = osName,
	)

	/**
	 * A service whose external commands get [timeoutSeconds] to finish and run as the processes
	 * [start] makes from their builders, so that no real command starts.
	 */
	fun serviceRunning(timeoutSeconds: Long, start: (ProcessBuilder) -> Process) = Pkcs11DiagnosticsService(
		newDeduplicator(), newCandidateCollector(), newProber(), newConfigRepo(), newPcscMonitor(),
		externalCommandTimeoutSeconds = timeoutSeconds,
		startProcess = start,
	)

	test("runExternalCommand reads an output larger than a pipe holds while the command runs") {
		val listing = (1..4_000).joinToString("\n") { "module-$it: /usr/lib/pkcs11/module-$it.so" }

		val output = serviceRunning(5) { FakePipedProcess(it, stdout = listing) }
			.runExternalCommand("p11-kit", "list-modules")

		output shouldBe listing
	}

	test("runExternalCommand discards standard error, however much the command writes there") {
		val warnings = "p11-kit: couldn't load module: /usr/lib/pkcs11/broken.so\n".repeat(5_000)

		val output = serviceRunning(5) { FakePipedProcess(it, stdout = "0.25.5\n", stderr = warnings) }
			.runExternalCommand("p11-kit", "--version")

		output shouldBe "0.25.5"
	}

	test("runExternalCommand runs the command it is given") {
		var started: FakePipedProcess? = null

		val output = serviceRunning(5) { builder ->
			FakePipedProcess(builder, stdout = "/usr/lib/p11-kit-proxy.so").also { started = it }
		}.runExternalCommand("pkg-config", "--variable=proxy_module", "p11-kit-1")

		output shouldBe "/usr/lib/p11-kit-proxy.so"
		started!!.command shouldBe listOf("pkg-config", "--variable=proxy_module", "p11-kit-1")
	}

	test("runExternalCommand closes the command's output once it has read it") {
		var started: FakePipedProcess? = null

		serviceRunning(5) { builder -> FakePipedProcess(builder, stdout = "0.25.5\n").also { started = it } }
			.runExternalCommand("p11-kit", "--version")

		started!!.outputClosed shouldBe true
	}

	test("runExternalCommand returns null for a command that fails") {
		serviceRunning(5) { FakePipedProcess(it, stdout = "partial output", exitCode = 1) }
			.runExternalCommand("p11-kit", "list-tokens") shouldBe null
	}

	test("runExternalCommand returns null for a command that prints nothing but blanks") {
		serviceRunning(5) { FakePipedProcess(it, stdout = " \n\t\n") }
			.runExternalCommand("p11-kit", "list-tokens") shouldBe null
	}

	test("runExternalCommand kills a command that does not finish in time and returns null") {
		var started: FakePipedProcess? = null

		val output = serviceRunning(1) { builder ->
			FakePipedProcess(builder, stdout = "", hangs = true).also { started = it }
		}.runExternalCommand("p11-kit", "list-tokens")

		output shouldBe null
		started!!.destroyed shouldBe true
	}

	test("runExternalCommand returns null when the command cannot be started") {
		serviceRunning(5) { throw IOException("Cannot run program \"p11-kit\"") }
			.runExternalCommand("p11-kit", "--version") shouldBe null
	}

	test("runDiagnostics starts no helper command on Windows or macOS") {
		for (osName in listOf("Windows 11", "Mac OS X")) {
			val started = mutableListOf<List<String>>()

			val report = serviceOn(osName, started).runDiagnostics(appDataPkcs11Dir = File("absent"))

			started.shouldBeEmpty()
			report.p11Kit shouldBe null
			report.environment.osName shouldBe osName
		}
	}

	test("runDiagnostics on Linux runs the four helper commands and reports what they print") {
		val version = listOf("p11-kit", "--version")
		val proxy = listOf("pkg-config", "--variable=proxy_module", "p11-kit-1")
		val modules = listOf("p11-kit", "list-modules")
		val tokens = listOf("p11-kit", "list-tokens")
		val started = mutableListOf<List<String>>()
		val outputs = mapOf(
			version to "p11-kit 0.25.5",
			proxy to "/usr/lib/p11-kit-proxy.so",
			modules to "module: opensc",
			tokens to "token: MyCard",
		)

		val report = serviceOn("Linux", started, outputs).runDiagnostics(appDataPkcs11Dir = File("absent"))

		started shouldBe listOf(version, proxy, modules, tokens)
		report.p11Kit shouldBe Pkcs11DiagnosticsReport.P11KitTruth(
			version = "p11-kit 0.25.5",
			pkgConfigProxyPath = "/usr/lib/p11-kit-proxy.so",
			listModulesOutput = "module: opensc",
			listTokensOutput = "token: MyCard",
		)
	}

	test("runDiagnostics returns a populated environment block") {
		val service = Pkcs11DiagnosticsService(
			newDeduplicator(), newCandidateCollector(), newProber(), newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		)

		val report = service.runDiagnostics()

		report.environment.osName shouldNotBe ""
		report.environment.javaHome shouldNotBe ""
		report.environment.classpathChars shouldNotBe -1
	}

	test("runDiagnostics reports native access and the open smart-card internals of the module the code runs in") {
		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), newCandidateCollector(), newProber(), newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		report.environment.nativeAccessEnabled shouldBe true
		report.environment.nativeAccessFlagPresent shouldBe true
		report.environment.smartcardioOpened shouldBe true
	}

	test("runDiagnostics reports native access as the module has it, not as the command line asks for it") {
		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), newCandidateCollector(), newProber(), newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
			codeModule = isolatedModule(),
		).runDiagnostics()

		report.environment.nativeAccessEnabled shouldBe false
		report.environment.nativeAccessFlagPresent shouldBe true
		report.environment.smartcardioOpened shouldBe false
	}

	test("runDiagnostics with no candidates produces empty probes and tokens") {
		val service = Pkcs11DiagnosticsService(
			newDeduplicator(), newCandidateCollector(), newProber(), newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		)

		val report = service.runDiagnostics()

		report.mergedCandidates.shouldBeEmpty()
		report.probes.shouldBeEmpty()
		report.tokens.shouldBeEmpty()
	}

	test("runDiagnostics records SUCCESS probe with parsed identities") {
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns
				listOf("Safe Lib" to "/test/safe.so")

		val prober = newProber()
		every { prober.runProbe("/test/safe.so", any()) } returns
				Pkcs11SubprocessResult.Success(pid = 100L, stdout = "MyToken\tABC123\n")
		every { prober.parseIdentities(any(), any()) } returns
				listOf(Pkcs11TokenIdentity(label = "MyToken", serialNumber = "ABC123", libraryPath = "/test/safe.so"))

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		report.probes shouldHaveSize 1
		val probe = report.probes.single()
		probe.outcome shouldBe Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SUCCESS
		probe.exitCode shouldBe 0
		probe.pid shouldBe 100L
		probe.identities shouldContain Pkcs11DiagnosticsReport.Identity("MyToken", "ABC123")
	}

	test("runDiagnostics records CRASHED probe with stderr snippet") {
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns
				listOf("Crash Lib" to "/test/crash.so")

		val prober = newProber()
		every { prober.runProbe("/test/crash.so", any()) } returns
				Pkcs11SubprocessResult.Crashed(pid = 200L, exitCode = 139, stderr = "SIGSEGV at 0x0")

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		val probe = report.probes.single()
		probe.outcome shouldBe Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.CRASHED
		probe.exitCode shouldBe 139
		probe.stderrSnippet!! shouldContain "SIGSEGV"
		probe.identities.shouldBeEmpty()
	}

	test("runDiagnostics records TIMED_OUT probe") {
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns
				listOf("Hung Lib" to "/test/hung.so")

		val prober = newProber()
		every { prober.runProbe("/test/hung.so", any()) } returns
				Pkcs11SubprocessResult.TimedOut(pid = 300L)

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		val probe = report.probes.single()
		probe.outcome shouldBe Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.TIMED_OUT
		probe.pid shouldBe 300L
		probe.exitCode shouldBe null
	}

	test("runDiagnostics records NO_COMMAND when subprocess command cannot be resolved") {
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns
				listOf("No Cmd" to "/test/nocmd.so")

		val prober = newProber()
		every { prober.runProbe("/test/nocmd.so", any()) } returns null

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		val probe = report.probes.single()
		probe.outcome shouldBe Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.NO_COMMAND
		probe.pid shouldBe null
		probe.exitCode shouldBe null
	}

	test("runDiagnostics routes final tokens through buildTokenInfoList") {
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns
				listOf("Lib" to "/test/lib.so")

		val deduplicator = newDeduplicator()
		every { deduplicator.buildTokenInfoList(any()) } returns listOf(
			TokenInfo(
				id = "pkcs11-XYZ",
				name = "Final Token",
				type = TokenType.PKCS11,
				path = "/test/lib.so",
				requiresPin = true,
			)
		)

		val prober = newProber()
		every { prober.runProbe("/test/lib.so", any()) } returns
				Pkcs11SubprocessResult.Success(pid = 1L, stdout = "Token\tXYZ\n")

		val report = Pkcs11DiagnosticsService(
			deduplicator, collector, prober, newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		report.tokens shouldHaveSize 1
		report.tokens.single().id shouldBe "pkcs11-XYZ"
		report.tokens.single().name shouldBe "Final Token"
		verify { deduplicator.buildTokenInfoList(any()) }
	}

	test("runDiagnostics breaks down candidates by source layer") {
		val collector = newCandidateCollector()
		every { collector.discoverViaOs(any(), any()) } returns listOf("OS Lib" to "/os/lib.so")

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, newProber(), newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		report.candidatesByLayer.osNative shouldHaveSize 1
		report.candidatesByLayer.osNative.single().name shouldBe "OS Lib"
		report.candidatesByLayer.dropDir.shouldBeEmpty()
		report.candidatesByLayer.userSupplied.shouldBeEmpty()
	}

	test("runDiagnostics measures total elapsed time") {
		val service = Pkcs11DiagnosticsService(
			newDeduplicator(), newCandidateCollector(), newProber(), newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		)

		val report = service.runDiagnostics()

		(report.totalElapsedMillis >= 0L) shouldBe true
	}

	test("runDiagnostics applies the configured probe timeout before it collects and probes the libraries") {
		val probeTimeout = Pkcs11ProbeTimeout()
		val timeoutsSeenByCollection = mutableListOf<Long>()
		val collector = newCandidateCollector()
		every { collector.discoverViaOs(any(), any()) } answers {
			timeoutsSeenByCollection += probeTimeout.seconds
			emptyList()
		}
		every { collector.collectCandidates(any(), any()) } answers {
			timeoutsSeenByCollection += probeTimeout.seconds
			listOf("Lib" to "/test/lib.so")
		}
		val prober = newProber()
		every { prober.runProbe("/test/lib.so", 42) } returns Pkcs11SubprocessResult.Success(pid = 6L, stdout = "")
		every { prober.runCertProbe("/test/lib.so", 42) } returns Pkcs11SubprocessResult.Success(pid = 7L, stdout = "")

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, configRepoWithProbeTimeout(42), newPcscMonitor(),
			startProcess = fakeStarter(),
			probeTimeout = probeTimeout,
		).runDiagnostics()

		timeoutsSeenByCollection shouldBe listOf(42L, 42L)
		verify { prober.runProbe("/test/lib.so", 42) }
		report.rawNoLoginCertificates.single().probe?.outcome shouldBe
			Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SUCCESS
		report.environment.probeTimeoutSeconds shouldBe 42
	}

	test("runDiagnostics probes with the configured probe timeout clamped to the range discovery accepts") {
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns listOf("Lib" to "/test/lib.so")
		val prober = newProber()
		every { prober.runProbe(any(), any()) } returns Pkcs11SubprocessResult.Success(pid = 6L, stdout = "")

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, configRepoWithProbeTimeout(1000), newPcscMonitor(),
			startProcess = fakeStarter(),
			probeTimeout = Pkcs11ProbeTimeout(),
		).runDiagnostics()

		verify { prober.runProbe("/test/lib.so", Pkcs11ProbeTimeout.MAX_SECONDS) }
		verify { prober.runCertProbe("/test/lib.so", Pkcs11ProbeTimeout.MAX_SECONDS) }
		report.environment.probeTimeoutSeconds shouldBe Pkcs11ProbeTimeout.MAX_SECONDS
	}

	test("runDiagnostics reports a candidate as present only when it is a regular file, which a directory is not") {
		val folder = File.createTempFile("pkcs11-folder", "").also { it.delete(); it.mkdirs() }
		val library = File.createTempFile("vendor-pkcs11", ".so").also { it.writeBytes(ByteArray(3)) }
		try {
			val collector = newCandidateCollector()
			every { collector.collectCandidates(any(), any()) } returns listOf(
				"Folder" to folder.absolutePath,
				"Library" to library.absolutePath,
			)

			val report = Pkcs11DiagnosticsService(
				newDeduplicator(), collector, newProber(), newConfigRepo(), newPcscMonitor(),
				startProcess = fakeStarter(),
			).runDiagnostics()

			report.mergedCandidates shouldBe listOf(
				Pkcs11DiagnosticsReport.Candidate("Folder", folder.absolutePath, exists = false, sizeBytes = null),
				Pkcs11DiagnosticsReport.Candidate("Library", library.absolutePath, exists = true, sizeBytes = 3),
			)
		} finally {
			folder.delete()
			library.delete()
		}
	}

	test("runDiagnostics records SPAWN_FAILED with the reason when the probe subprocess cannot start") {
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns listOf("Lib" to "/test/lib.so")
		val prober = newProber()
		every { prober.runProbe("/test/lib.so", any()) } throws
			IOException("Cannot run program \"java\": CreateProcess error=206, The filename or extension is too long")

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		val probe = report.probes.single()
		probe.outcome shouldBe Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SPAWN_FAILED
		probe.failure!! shouldContain "java.io.IOException: Cannot run program"
		probe.failure!! shouldContain "error=206"
		probe.pid shouldBe null
		probe.exitCode shouldBe null
	}

	test("runDiagnostics reports how long a probe took in milliseconds") {
		val probeMillis = 60L
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns listOf("Slow" to "/test/slow.so")
		val prober = newProber()
		every { prober.runProbe("/test/slow.so", any()) } answers {
			Thread.sleep(probeMillis)
			Pkcs11SubprocessResult.TimedOut(pid = 3L)
		}

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		report.probes.single().totalMillis shouldBeInRange probeMillis..probeMillis * 100
	}

	test("runDiagnostics runs no certificate probe for a library whose identity probe did not succeed") {
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns listOf(
			"Crash" to "/test/crash.so",
			"Hung" to "/test/hung.so",
			"No command" to "/test/nocmd.so",
			"Unstartable" to "/test/unstartable.so",
		)
		val prober = newProber()
		every { prober.runProbe("/test/crash.so", any()) } returns
			Pkcs11SubprocessResult.Crashed(pid = 1L, exitCode = 139, stderr = "SIGSEGV")
		every { prober.runProbe("/test/hung.so", any()) } returns Pkcs11SubprocessResult.TimedOut(pid = 2L)
		every { prober.runProbe("/test/unstartable.so", any()) } throws IOException("error=206")

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		verify(exactly = 0) { prober.runCertProbe(any(), any()) }
		report.rawNoLoginCertificates.map { it.libraryPath to it.probe } shouldBe listOf(
			"/test/crash.so" to null,
			"/test/hung.so" to null,
			"/test/nocmd.so" to null,
			"/test/unstartable.so" to null,
		)
	}

	test("runDiagnostics records what came of each certificate probe, apart from the identity probe") {
		val collector = newCandidateCollector()
		every { collector.collectCandidates(any(), any()) } returns listOf(
			"Crash" to "/test/crash.so",
			"Hung" to "/test/hung.so",
			"Unstartable" to "/test/unstartable.so",
		)
		val prober = newProber()
		every { prober.runProbe(any(), any()) } returns Pkcs11SubprocessResult.Success(pid = 1L, stdout = "")
		every { prober.runCertProbe("/test/crash.so", any()) } returns
			Pkcs11SubprocessResult.Crashed(pid = 11L, exitCode = 139, stderr = "SIGSEGV in C_FindObjects")
		every { prober.runCertProbe("/test/hung.so", any()) } returns Pkcs11SubprocessResult.TimedOut(pid = 12L)
		every { prober.runCertProbe("/test/unstartable.so", any()) } throws IOException("error=206")

		val report = Pkcs11DiagnosticsService(
			newDeduplicator(), collector, prober, newConfigRepo(), newPcscMonitor(),
			startProcess = fakeStarter(),
		).runDiagnostics()

		report.probes.map { it.outcome }.toSet() shouldBe setOf(Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SUCCESS)
		val (crashed, hung, unstartable) = report.rawNoLoginCertificates.map { it.probe!! }
		crashed.name shouldBe "Crash"
		crashed.path shouldBe "/test/crash.so"
		crashed.outcome shouldBe Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.CRASHED
		crashed.pid shouldBe 11L
		crashed.exitCode shouldBe 139
		crashed.stderrSnippet shouldBe "SIGSEGV in C_FindObjects"
		hung.outcome shouldBe Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.TIMED_OUT
		hung.pid shouldBe 12L
		unstartable.outcome shouldBe Pkcs11DiagnosticsReport.ProbeOutcome.Outcome.SPAWN_FAILED
		unstartable.failure shouldBe "java.io.IOException: error=206"
		report.rawNoLoginCertificates.forEach { it.certificates.shouldBeEmpty() }
	}
})
