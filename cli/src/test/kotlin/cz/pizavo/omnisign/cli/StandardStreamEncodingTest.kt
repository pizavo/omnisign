package cz.pizavo.omnisign.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.io.PrintStream
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path

/**
 * Verifies that the CLI's standard streams write UTF-8 everywhere except to a Windows console, which keeps its code
 * page, as [useUtf8OutsideConsoles] and [utf8UnlessConsole] decide.
 *
 * The JDK writes a stream that does not go to a Windows console in the platform's `native.encoding`, so here a stream
 * in that encoding stands for redirected output, and a stream in another code page for a console. The last three tests
 * run the probe in `Utf8OutputProbe.kt` in a JVM of its own, whose streams are pipes. The first of them fails without
 * the switch to UTF-8 where the native encoding is a single-byte code page, as on Windows outside its UTF-8 option. The
 * one under the C locale, which makes the native encoding ASCII, fails without it on Linux and macOS, where it runs. It
 * needs a classpath in ASCII, the only one such a JVM can read.
 */
class StandardStreamEncodingTest : FunSpec({

	val windows1250 = Charset.forName("windows-1250")
	val ibm852 = Charset.forName("IBM852")
	val windows = System.getProperty("os.name").lowercase().contains("win")
	val classpath = System.getProperty("java.class.path")

	/**
	 * Run [block] with `System.out` and `System.err` set to [out] and [err] and the `native.encoding` property set to
	 * [nativeEncoding], and restore all three afterwards.
	 */
	fun withStandardStreams(out: PrintStream, err: PrintStream, nativeEncoding: String, block: () -> Unit) {
		val originalOut = System.out
		val originalErr = System.err
		val originalNativeEncoding = System.getProperty("native.encoding")
		System.setOut(out)
		System.setErr(err)
		System.setProperty("native.encoding", nativeEncoding)
		try {
			block()
		} finally {
			System.setOut(originalOut)
			System.setErr(originalErr)
			System.setProperty("native.encoding", originalNativeEncoding)
		}
	}

	/**
	 * Run the probe in `Utf8OutputProbe.kt` in a JVM of its own with [jvmOptions] and the variables of [environment],
	 * without the JVM options the environment may hold, and return what it wrote to stdout and to stderr, both pipes.
	 */
	fun runProbe(
		jvmOptions: List<String> = emptyList(),
		environment: Map<String, String> = emptyMap(),
	): Pair<ByteArray, ByteArray> {
		val java = Path(System.getProperty("java.home"), "bin", if (windows) "java.exe" else "java").toString()
		val probe = "cz.pizavo.omnisign.cli.Utf8OutputProbeKt"
		val builder = ProcessBuilder(listOf(java) + jvmOptions + listOf("-cp", classpath, probe))
		listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").forEach { builder.environment().remove(it) }
		builder.environment().putAll(environment)
		val process = builder.start()
		val stdout = process.inputStream.use { it.readBytes() }
		val stderr = process.errorStream.use { it.readBytes() }
		process.waitFor(60, TimeUnit.SECONDS) shouldBe true
		process.exitValue() shouldBe 0
		return stdout to stderr
	}

	test("a stream in the native encoding, which the JDK uses for anything but a console, writes UTF-8 instead") {
		val file = tempfile()
		FileOutputStream(file).use { output ->
			utf8UnlessConsole(PrintStream(output, true, windows1250), output.fd, windows1250).print(UTF8_PROBE_TEXT)
		}
		file.readBytes() shouldBe UTF8_PROBE_TEXT.toByteArray(Charsets.UTF_8)
	}

	test("what the replaced stream still held is written before the UTF-8 stream takes over") {
		val file = tempfile()
		FileOutputStream(file).use { output ->
			val buffered = PrintStream(BufferedOutputStream(output), false, windows1250)
			buffered.print("Před ")
			utf8UnlessConsole(buffered, output.fd, windows1250).print(UTF8_PROBE_TEXT)
		}
		file.readBytes() shouldBe "Před ".toByteArray(windows1250) + UTF8_PROBE_TEXT.toByteArray(Charsets.UTF_8)
	}

	test("a stream in a console's code page keeps it") {
		FileOutputStream(tempfile()).use { output ->
			val console = PrintStream(output, true, ibm852)
			utf8UnlessConsole(console, output.fd, windows1250) shouldBeSameInstanceAs console
		}
	}

	test("a stream that writes UTF-8 already stays as it is") {
		FileOutputStream(tempfile()).use { output ->
			val stream = PrintStream(output, true, Charsets.UTF_8)
			utf8UnlessConsole(stream, output.fd, Charsets.UTF_8) shouldBeSameInstanceAs stream
		}
	}

	test("both standard streams switch to UTF-8 when they write in the native encoding") {
		FileOutputStream(tempfile()).use { output ->
			val out = PrintStream(output, true, windows1250)
			val err = PrintStream(output, true, windows1250)
			withStandardStreams(out, err, "windows-1250") {
				useUtf8OutsideConsoles()
				System.out.charset() shouldBe Charsets.UTF_8
				System.err.charset() shouldBe Charsets.UTF_8
			}
		}
	}

	test("both standard streams keep a console's code page") {
		FileOutputStream(tempfile()).use { output ->
			val out = PrintStream(output, true, ibm852)
			val err = PrintStream(output, true, ibm852)
			withStandardStreams(out, err, "windows-1250") {
				useUtf8OutsideConsoles()
				System.out shouldBeSameInstanceAs out
				System.err shouldBeSameInstanceAs err
			}
		}
	}

	test("a JVM whose stdout and stderr are pipes writes UTF-8 to both") {
		val (stdout, stderr) = runProbe()
		stdout shouldBe UTF8_PROBE_TEXT.toByteArray(Charsets.UTF_8)
		stderr shouldBe UTF8_PROBE_TEXT.toByteArray(Charsets.UTF_8)
	}

	test("a JVM under the C locale, whose native encoding is ASCII, writes UTF-8 to pipes as well").config(
		enabledIf = { !windows && classpath.all { it.code < 128 } },
	) {
		val (stdout, stderr) = runProbe(environment = mapOf("LC_ALL" to "C"))
		stdout shouldBe UTF8_PROBE_TEXT.toByteArray(Charsets.UTF_8)
		stderr shouldBe UTF8_PROBE_TEXT.toByteArray(Charsets.UTF_8)
	}

	test("a JVM whose streams the JDK writes in another code page than the native one keeps it, as for a console") {
		val (stdout, stderr) = runProbe(jvmOptions = listOf("-Dstdout.encoding=IBM852", "-Dstderr.encoding=IBM852"))
		stdout shouldBe UTF8_PROBE_TEXT.toByteArray(ibm852)
		stderr shouldBe UTF8_PROBE_TEXT.toByteArray(ibm852)
	}
})
