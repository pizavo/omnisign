package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.Charset

/**
 * Verifies that the PKCS#11 workers print UTF-8 ([useUtf8WorkerStreams]), the encoding [Pkcs11SubprocessProber]
 * reads their output in, whatever encoding the JDK gave their standard streams.
 *
 * The JDK writes a standard stream that goes to a pipe, as a worker's do, in the platform's `native.encoding`, which
 * is windows-1250 on a Czech Windows. Here `System.out` and `System.err` stand for such pipes: streams that write
 * windows-1250 into memory. Each test runs the code in this JVM and starts no process, and the native calls the
 * workers make are mocked, so that no PKCS#11 library and no libp11-kit is loaded. The tests look for the lines they
 * expect rather than compare the whole output, as the test logging writes to the same `System.out`.
 */
class Pkcs11WorkerStreamsTest : FunSpec({

	val windows1250 = Charset.forName("windows-1250")
	val label = "Podpis Vojtěch"
	val libraryPath = "/opt/pkcs11/vendor-pkcs11.so"

	afterEach { unmockkAll() }

	/**
	 * Run [block] with `System.out` and `System.err` writing windows-1250 into memory, restore both afterwards, and
	 * return the bytes each of them received.
	 */
	fun capturedStandardStreams(block: () -> Unit): Pair<ByteArray, ByteArray> {
		val originalOut = System.out
		val originalErr = System.err
		val out = ByteArrayOutputStream()
		val err = ByteArrayOutputStream()
		System.setOut(PrintStream(out, true, windows1250))
		System.setErr(PrintStream(err, true, windows1250))
		try {
			block()
			System.out.flush()
			System.err.flush()
		} finally {
			System.setOut(originalOut)
			System.setErr(originalErr)
		}
		return out.toByteArray() to err.toByteArray()
	}

	test("both standard streams write UTF-8 after the switch") {
		val (out, err) = capturedStandardStreams {
			useUtf8WorkerStreams()
			print(label)
			System.err.print(label)
		}

		out.decodeToString() shouldContain label
		err.decodeToString() shouldContain label
	}

	test("the probe worker prints a token label outside ASCII that the parent parses intact") {
		mockkStatic(::probeTokenIdentities)
		every { probeTokenIdentities(libraryPath) } returns listOf(
			Pkcs11TokenIdentity(label = label, serialNumber = "SN-1", libraryPath = libraryPath, slotId = 2L),
		)
		every { probeNoLoginCertificates(any()) } returns emptyList()

		val (out, _) = capturedStandardStreams { Pkcs11ProbeWorker.main(arrayOf(libraryPath)) }

		val identities = Pkcs11SubprocessProber().parseIdentities(out.decodeToString(), libraryPath)
		identities.map { it.label } shouldContainExactly listOf(label)
	}

	test("the module-discovery worker prints a module path outside ASCII intact") {
		val modulePath = "/usr/lib/čtečky/opensc-pkcs11.so"
		mockkObject(Pkcs11ModuleDiscoveryWorker)
		every { Pkcs11ModuleDiscoveryWorker["discoverModulePaths"]() } returns listOf(modulePath)

		val (out, _) = capturedStandardStreams { Pkcs11ModuleDiscoveryWorker.main(emptyArray()) }

		out.decodeToString().lines() shouldContain modulePath
	}
})
