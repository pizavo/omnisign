package cz.pizavo.omnisign.data.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.lang.ProcessBuilder.Redirect

/**
 * Verifies that [Pkcs11CryptoTokenKitResolver] offers the CryptoTokenKit bridge only when it is a regular file
 * and `security` or `pluginkit` finds a token, and that it kills a command that runs past its time limit, logs
 * it and takes it as finding nothing.
 *
 * Every resolver is given a starter that hands out [FakePipedProcess]es, and the bridge is a temporary file, so
 * no spec starts `security`, `pluginkit` or any other process, on macOS or elsewhere.
 */
class Pkcs11CryptoTokenKitResolverTest : FunSpec({

	val securityCommand = listOf("security", "list-smartcards")
	val pluginkitCommand = listOf("pluginkit", "-mAT", "com.apple.ctk.token")

	/**
	 * A starter that records each process it starts in [started] and starts it as a [FakePipedProcess] printing
	 * what [outputs] holds for its program, one that never exits for a program in [hanging], and throws as a
	 * missing program does for one in [unstartable].
	 */
	fun fakeStarter(
		started: MutableList<FakePipedProcess>,
		outputs: Map<String, String> = emptyMap(),
		hanging: Set<String> = emptySet(),
		unstartable: Set<String> = emptySet(),
	): (ProcessBuilder) -> Process = { builder ->
		val program = builder.command().first()
		if (program in unstartable) throw IOException("Cannot run program \"$program\"")
		FakePipedProcess(builder, stdout = outputs[program].orEmpty(), hangs = program in hanging)
			.also { started += it }
	}

	/** A regular file standing in for the bridge library. */
	fun bridgeFile(): File = File.createTempFile("ssh-keychain", ".dylib").also { it.deleteOnExit() }

	/** Run [block] and return the warnings [Pkcs11CryptoTokenKitResolver] logged meanwhile. */
	fun warningsLoggedDuring(block: () -> Unit): List<String> {
		val logbackLogger = LoggerFactory.getLogger(Pkcs11CryptoTokenKitResolver::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		try {
			block()
		} finally {
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	test("offers nothing and starts no command when the bridge is no regular file") {
		val started = mutableListOf<FakePipedProcess>()
		val folder = File.createTempFile("ssh-keychain", ".d").also { it.delete(); it.mkdir(); it.deleteOnExit() }
		val outputs = mapOf("security" to "com.apple.pivtoken:1234\n")

		for (path in listOf(folder.absolutePath, File(folder, "missing.dylib").absolutePath)) {
			val resolver = Pkcs11CryptoTokenKitResolver(fakeStarter(started, outputs), bridgePath = path)

			resolver.resolvePkcs11Libraries().shouldBeEmpty()
		}
		started.shouldBeEmpty()
	}

	test("offers the bridge as a smart card when security lists one, without asking pluginkit") {
		val started = mutableListOf<FakePipedProcess>()
		val bridge = bridgeFile()
		val resolver = Pkcs11CryptoTokenKitResolver(
			fakeStarter(started, mapOf("security" to "com.apple.pivtoken:1234ABCD\n")),
			bridgePath = bridge.absolutePath,
		)

		resolver.resolvePkcs11Libraries() shouldBe listOf("macOS Smart Card (PC/SC)" to bridge.absolutePath)
		started.map { it.command } shouldBe listOf(securityCommand)
	}

	test("offers the bridge named by its enabled token extensions when security lists no card") {
		val started = mutableListOf<FakePipedProcess>()
		val bridge = bridgeFile()
		val pluginkitOutput = "+    com.apple.CryptoTokenKit.pivtoken(1.0)\n" +
			"     com.example.disabled.token(1.0)\n" +
			"+    com.example.token(2.0)\n"
		val resolver = Pkcs11CryptoTokenKitResolver(
			fakeStarter(started, mapOf("security" to "  \n", "pluginkit" to pluginkitOutput)),
			bridgePath = bridge.absolutePath,
		)

		resolver.resolvePkcs11Libraries() shouldBe
			listOf("macOS CryptoTokenKit (2 extension(s))" to bridge.absolutePath)
		started.map { it.command to it.outputClosed } shouldBe listOf(securityCommand to true, pluginkitCommand to true)
	}

	test("offers nothing when neither command finds a token") {
		val started = mutableListOf<FakePipedProcess>()
		val resolver = Pkcs11CryptoTokenKitResolver(
			fakeStarter(started, mapOf("pluginkit" to "     com.example.disabled.token(1.0)\n")),
			bridgePath = bridgeFile().absolutePath,
		)

		resolver.resolvePkcs11Libraries().shouldBeEmpty()
		started shouldHaveSize 2
	}

	test("discards what the commands write to standard error") {
		val builders = mutableListOf<ProcessBuilder>()
		val resolver = Pkcs11CryptoTokenKitResolver(
			{ builder -> builders += builder; FakePipedProcess(builder, stdout = "", stderr = "x".repeat(100_000)) },
			bridgePath = bridgeFile().absolutePath,
		)

		resolver.resolvePkcs11Libraries().shouldBeEmpty()
		builders.map { it.redirectError() } shouldBe listOf(Redirect.DISCARD, Redirect.DISCARD)
	}

	test("kills a command that runs past its time limit, logs it, and takes it as finding no token") {
		val started = mutableListOf<FakePipedProcess>()
		val bridge = bridgeFile()
		val resolver = Pkcs11CryptoTokenKitResolver(
			fakeStarter(started, mapOf("pluginkit" to "+    com.example.token(2.0)\n"), hanging = setOf("security")),
			timeoutSeconds = 1,
			bridgePath = bridge.absolutePath,
		)

		lateinit var offered: List<Pair<String, String>>
		val warnings = warningsLoggedDuring { offered = resolver.resolvePkcs11Libraries() }

		offered shouldBe listOf("macOS CryptoTokenKit (1 extension(s))" to bridge.absolutePath)
		started.map { it.command to it.destroyed } shouldBe listOf(securityCommand to true, pluginkitCommand to false)
		warnings shouldHaveSize 1
		warnings.single() shouldContain "'security list-smartcards' did not finish within 1 s"
	}

	test("offers nothing when both commands run past their time limit, and kills both") {
		val started = mutableListOf<FakePipedProcess>()
		val resolver = Pkcs11CryptoTokenKitResolver(
			fakeStarter(started, hanging = setOf("security", "pluginkit")),
			timeoutSeconds = 1,
			bridgePath = bridgeFile().absolutePath,
		)

		val warnings = warningsLoggedDuring { resolver.resolvePkcs11Libraries().shouldBeEmpty() }

		started.map { it.destroyed } shouldBe listOf(true, true)
		warnings shouldHaveSize 2
	}

	test("kills a command whose wait is interrupted, and takes it as finding no token") {
		val started = mutableListOf<FakePipedProcess>()
		val bridge = bridgeFile()
		val resolver = Pkcs11CryptoTokenKitResolver(
			fakeStarter(started, mapOf("pluginkit" to "+    com.example.token(2.0)\n"), hanging = setOf("security")),
			bridgePath = bridge.absolutePath,
		)

		Thread.currentThread().interrupt()
		val offered = try {
			resolver.resolvePkcs11Libraries()
		} finally {
			Thread.interrupted()
		}

		offered shouldBe listOf("macOS CryptoTokenKit (1 extension(s))" to bridge.absolutePath)
		started.map { it.command to it.destroyed } shouldBe listOf(securityCommand to true, pluginkitCommand to false)
	}

	test("takes a command that cannot start as finding no token") {
		val started = mutableListOf<FakePipedProcess>()
		val bridge = bridgeFile()
		val withPluginkit = Pkcs11CryptoTokenKitResolver(
			fakeStarter(
				started,
				mapOf("pluginkit" to "+    com.example.token(2.0)\n"),
				unstartable = setOf("security"),
			),
			bridgePath = bridge.absolutePath,
		)
		val withNeither = Pkcs11CryptoTokenKitResolver(
			fakeStarter(started, unstartable = setOf("security", "pluginkit")),
			bridgePath = bridge.absolutePath,
		)

		withPluginkit.resolvePkcs11Libraries() shouldBe
			listOf("macOS CryptoTokenKit (1 extension(s))" to bridge.absolutePath)
		withNeither.resolvePkcs11Libraries().shouldBeEmpty()
	}
})
