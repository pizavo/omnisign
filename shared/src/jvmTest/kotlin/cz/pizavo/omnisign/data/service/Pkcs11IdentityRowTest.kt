package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.ByteArrayOutputStream
import java.io.PrintStream

/**
 * Verifies the identity rows a [Pkcs11ProbeWorker] prints ([formatIdentityRow]) and the parent reads back
 * ([parseIdentityRow]): a token label set to hold a tab, a line break or a backslash reaches the parent as it was.
 *
 * The worker runs in this JVM with its native call mocked, so no process starts and no PKCS#11 library is loaded.
 * The test logging writes to the same `System.out`, so the worker's test looks for the identities it expects
 * rather than compare all that the output gives.
 */
class Pkcs11IdentityRowTest : FunSpec({

	val libraryPath = "/opt/pkcs11/vendor-pkcs11.so"
	val awkwardLabel = "Work\tKey\nsecond line\r\nthird \\t not a tab \\"

	afterEach { unmockkAll() }

	/**
	 * Run [block] with `System.out` writing into memory, restore it afterwards, and return what it received.
	 */
	fun capturedStandardOutput(block: () -> Unit): String {
		val originalOut = System.out
		val originalErr = System.err
		val out = ByteArrayOutputStream()
		System.setOut(PrintStream(out, true, Charsets.UTF_8))
		try {
			block()
			System.out.flush()
		} finally {
			System.setOut(originalOut)
			System.setErr(originalErr)
		}
		return out.toByteArray().decodeToString()
	}

	test("a label and a serial number holding tabs, line breaks and backslashes survive the row") {
		val identity = Pkcs11TokenIdentity(
			label = awkwardLabel,
			serialNumber = "SN\t1\\",
			libraryPath = libraryPath,
			slotId = 7L,
		)

		val row = formatIdentityRow(identity)

		row.count { it == '\t' } shouldBe 2
		row shouldNotContain "\n"
		row shouldNotContain "\r"
		parseIdentityRow(row, libraryPath) shouldBe identity
	}

	test("the probe worker gives the parent a token whose label holds a tab and a line break") {
		mockkStatic(::probeTokenIdentities)
		every { probeTokenIdentities(libraryPath) } returns listOf(
			Pkcs11TokenIdentity(label = awkwardLabel, serialNumber = "SN-1", libraryPath = libraryPath, slotId = 2L),
			Pkcs11TokenIdentity(label = "Plain", serialNumber = "SN-2", libraryPath = libraryPath, slotId = 3L),
		)

		val out = capturedStandardOutput { Pkcs11ProbeWorker.main(arrayOf(libraryPath)) }

		Pkcs11SubprocessProber().parseIdentities(out, libraryPath).shouldContainAll(
			Pkcs11TokenIdentity(label = awkwardLabel, serialNumber = "SN-1", libraryPath = libraryPath, slotId = 2L),
			Pkcs11TokenIdentity(label = "Plain", serialNumber = "SN-2", libraryPath = libraryPath, slotId = 3L),
		)
	}

	test("a row without a slot ID or with one that is not a number takes slot 0") {
		parseIdentityRow("Label\tSN-1", libraryPath) shouldBe
			Pkcs11TokenIdentity(label = "Label", serialNumber = "SN-1", libraryPath = libraryPath, slotId = 0L)
		parseIdentityRow("Label\tSN-1\tslot", libraryPath)?.slotId shouldBe 0L
	}

	test("a line of another number of fields is not an identity row") {
		parseIdentityRow("Label", libraryPath).shouldBeNull()
		parseIdentityRow("Work\tKey\tSN-1\t0", libraryPath).shouldBeNull()
		parseIdentityRow("CERT\t0\t01\tbGFiZWw=\tMA==", libraryPath).shouldBeNull()
	}

	test("a backslash that ends a field stays as it is") {
		parseIdentityRow("Label\\\tSN-1\t0", libraryPath)?.label shouldBe "Label\\"
	}
})
