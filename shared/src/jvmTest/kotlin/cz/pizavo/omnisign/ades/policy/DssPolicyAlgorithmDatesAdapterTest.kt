package cz.pizavo.omnisign.ades.policy

import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.datetime.LocalDate
import java.io.File
import kotlin.time.Instant

/**
 * Verifies which algorithms [DssPolicyAlgorithmDatesAdapter] reads from a validation policy: those that expire after
 * the policy's update date, in the policy's order and with the policy's dates, from the table that judges signatures.
 * What the default policy holds is read from its own XML, as an update of DSS changes it. A policy file that cannot
 * be used is an error, never an exception, and never the default policy in its place.
 */
class DssPolicyAlgorithmDatesAdapterTest : FunSpec({

	val adapter = DssPolicyAlgorithmDatesAdapter()
	val policyXml = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
	val expirationTable = Regex("<AlgoExpirationDate .*?</AlgoExpirationDate>", RegexOption.DOT_MATCHES_ALL)

	/** What [adapter] reads from a policy file that holds [xml]. */
	fun algorithmsOf(xml: String): List<ExpiringAlgorithm> {
		val file = tempfile(suffix = ".xml").apply { writeText(xml) }
		return adapter.expiringAlgorithms(ValidationPolicyType.CUSTOM_FILE, file.path).shouldBeRight()
	}

	/** The bundled policy with [table] in place of its only table of expiration dates. */
	fun policyWith(table: String): String {
		expirationTable.findAll(policyXml).count() shouldBe 1
		return policyXml.replace(expirationTable, Regex.escapeReplacement(table))
	}

	/** An [ExpiringAlgorithm] whose dates are written `YYYY-MM-DD`. */
	fun algorithm(name: String, keySize: Int?, date: String, latestDate: String? = null) =
		ExpiringAlgorithm(name, keySize, LocalDate.parse(date), latestDate?.let(LocalDate::parse))

	test("the default policy gives every algorithm that expires after its update date, and none that had expired") {
		val table = expirationTable.find(policyXml).shouldNotBeNull().value
		val updateDate = Regex("""UpdateDate="([^"]+)"""").find(table).shouldNotBeNull().groupValues[1]
		val entries = Regex("""<Algo([^>]*)>([^<]+)</Algo>""").findAll(table).map { entry ->
			val (attributes, name) = entry.destructured
			Triple(
				name,
				Regex("""Size="(\d+)"""").find(attributes)?.groupValues?.get(1)?.toInt(),
				Regex("""Date="([^"]+)"""").find(attributes)?.groupValues?.get(1),
			)
		}.toList()
		val expected = entries.filter { (_, _, date) -> date != null && date > updateDate }.map { (name, size, date) ->
			val nextLarger = entries.filter { it.first == name && size != null && it.second!! > size }
				.minByOrNull { it.second!! }
			algorithm(name, size, date!!, nextLarger?.third)
		}

		val read = adapter.expiringAlgorithms(ValidationPolicyType.DEFAULT_ETSI, null).shouldBeRight()

		entries.map { it.first } shouldContain "MD5"
		entries.map { it.first } shouldContain "SHA1"
		read.shouldNotBeEmpty()
		read shouldBe expected
		read.map { it.algorithm } shouldNotContain "MD5"
		read.map { it.algorithm } shouldNotContain "SHA1"
	}

	test("the default policy is read whatever policy file is set beside it") {
		val missing = File(tempdir(), "missing.xml").path

		adapter.expiringAlgorithms(ValidationPolicyType.DEFAULT_ETSI, missing) shouldBe
			adapter.expiringAlgorithms(ValidationPolicyType.DEFAULT_ETSI, null)
	}

	test("a policy file gives its own algorithms in its own order, its dates read in its own date format") {
		val table = """
			<AlgoExpirationDate Level="FAIL" Format="dd/MM/yyyy" UpdateDate="15/06/2030">
				<Algo Date="31/12/2041">SHA512</Algo>
				<Algo Date="15/06/2030">SHA256</Algo>
				<Algo Date="16/06/2030">SHA384</Algo>
				<Algo Date="14/06/2030">MD5</Algo>
				<Algo>SHA3-256</Algo>
				<Algo Date="soon">SHA3-384</Algo>
				<Algo Date="01/02/2035" Size="1900">RSA</Algo>
			</AlgoExpirationDate>
		""".trimIndent()

		algorithmsOf(policyWith(table)) shouldBe listOf(
			algorithm("SHA512", null, "2041-12-31"),
			algorithm("SHA384", null, "2030-06-16"),
			algorithm("RSA", 1900, "2035-02-01"),
		)
	}

	test("each key size may be accepted as long as the policy accepts the next larger one, and no longer") {
		val table = """
			<AlgoExpirationDate Level="FAIL" Format="yyyy-MM-dd" UpdateDate="2026-01-01">
				<Algo Date="2050-01-01" Size="4096">RSA</Algo>
				<Algo Date="2027-01-01" Size="1900">RSA</Algo>
				<Algo Date="2040-01-01" Size="3000">RSA</Algo>
				<Algo Date="2027-01-01" Size="1900">RSASSA-PSS</Algo>
				<Algo Date="2033-01-01" Size="3000">RSASSA_PSS</Algo>
				<Algo Date="2028-01-01" Size="1900">DSA</Algo>
				<Algo Size="3000">DSA</Algo>
				<Algo Date="2029-01-01">ECDSA</Algo>
				<Algo Date="2031-01-01" Size="256">EC</Algo>
			</AlgoExpirationDate>
		""".trimIndent()

		algorithmsOf(policyWith(table)).map { "${it.algorithm} ${it.keySize} ${it.date} ${it.latestDate}" } shouldBe
			listOf(
				"RSA 4096 2050-01-01 null",
				"RSA 1900 2027-01-01 2040-01-01",
				"RSA 3000 2040-01-01 2050-01-01",
				"RSASSA-PSS 1900 2027-01-01 2033-01-01",
				"RSASSA_PSS 3000 2033-01-01 null",
				"DSA 1900 2028-01-01 null",
				"ECDSA null 2029-01-01 2029-01-01",
				"EC 256 2031-01-01 null",
			)
	}

	test("the table a policy gives signatures of their own counts, not its main one or that of timestamps") {
		/** The policy [xml] with a table in the last `Cryptographic` section of [element] that dates SHA-512 [date]. */
		fun withOwnTable(xml: String, element: String, date: String): String {
			val section = xml.substringAfter("<$element>").substringBefore("</BasicSignatureConstraints>")
			val dated = section.substringBeforeLast("<Cryptographic />") +
				"<Cryptographic Level=\"FAIL\"><AlgoExpirationDate Level=\"FAIL\" Format=\"yyyy-MM-dd\" " +
				"UpdateDate=\"2026-01-01\"><Algo Date=\"$date\">SHA512</Algo></AlgoExpirationDate></Cryptographic>"
			return xml.replace(section, dated)
		}
		val ofTimestamps = withOwnTable(policyXml, "Timestamp", "2051-01-01")
		val ofBoth = withOwnTable(ofTimestamps, "SignatureConstraints", "2052-01-01")

		algorithmsOf(ofTimestamps) shouldBe
			adapter.expiringAlgorithms(ValidationPolicyType.DEFAULT_ETSI, null).shouldBeRight()
		algorithmsOf(ofBoth) shouldBe listOf(algorithm("SHA512", null, "2052-01-01"))
	}

	test("a policy that does not say when it was updated gives the algorithms that are still to expire") {
		val table = """
			<AlgoExpirationDate Level="FAIL" Format="yyyy-MM-dd">
				<Algo Date="2030-01-01">SHA256</Algo>
				<Algo Date="2030-01-02">SHA384</Algo>
			</AlgoExpirationDate>
		""".trimIndent()
		val file = tempfile(suffix = ".xml").apply { writeText(policyWith(table)) }

		AdESPolicy().expiringAlgorithms(file, Instant.parse("2030-01-01T00:00:00Z")) shouldBe
			listOf(algorithm("SHA384", null, "2030-01-02"))
	}

	test("a policy without expiration dates gives none") {
		algorithmsOf(policyWith("")).shouldBeEmpty()
	}

	test("a policy file that is not set, cannot be read or holds no policy gives the error validation gives") {
		/** The error for the policy file at [path]. */
		fun errorFor(path: String?): ValidationError.InvalidPolicy =
			adapter.expiringAlgorithms(ValidationPolicyType.CUSTOM_FILE, path).shouldBeLeft()
				.shouldBeInstanceOf<ValidationError.InvalidPolicy>()

		val folder = tempdir()
		val missing = File(folder, "missing.xml").path
		val noPolicy = tempfile(suffix = ".xml").apply { writeText("<NotAPolicy/>") }

		for (path in listOf(null, "", "  ")) {
			errorFor(path).text shouldBe LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_NOT_SET)
		}
		for (path in listOf(missing, folder.path, "no\u0000path")) {
			errorFor(path).text shouldBe LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_UNREADABLE, path)
		}
		val invalid = errorFor(noPolicy.path)
		invalid.text shouldBe LocalizableText.of(MessageKey.VALIDATION_POLICY_FILE_INVALID, noPolicy.path)
		invalid.details.shouldNotBeNull() shouldContain "NotAPolicy"
	}

	test("a default policy that does not load is an error too, and so is a JVM error") {
		val broken = mockk<AdESPolicy>()
		val failing = DssPolicyAlgorithmDatesAdapter(broken)
		val withoutMessage = IllegalStateException(null, IllegalStateException("why"))

		every { broken.expiringAlgorithms(any(), any()) } throws withoutMessage
		failing.expiringAlgorithms(ValidationPolicyType.DEFAULT_ETSI, null).shouldBeLeft()
			.shouldBeInstanceOf<ValidationError.ValidationFailed>().details shouldBe "why"

		every { broken.expiringAlgorithms(any(), any()) } throws NoClassDefFoundError("missing/Class")
		failing.expiringAlgorithms(ValidationPolicyType.DEFAULT_ETSI, null).shouldBeLeft()
			.shouldBeInstanceOf<ValidationError.ValidationFailed>().details shouldBe
			"java.lang.NoClassDefFoundError: missing/Class"
	}
})
