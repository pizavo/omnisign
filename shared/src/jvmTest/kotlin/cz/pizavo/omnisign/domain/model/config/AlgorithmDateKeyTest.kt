package cz.pizavo.omnisign.domain.model.config

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDate

/**
 * Verifies that an [AlgorithmDateKey] is the same for every spelling of a key that stands for one entry of a
 * validation policy, as DSS itself reads the names, and that it is written as the settings write it.
 */
class AlgorithmDateKeyTest : FunSpec({

	/** The key that [text] writes. */
	fun key(text: String): AlgorithmDateKey = AlgorithmDateKey.parse(text).shouldNotBeNull()

	test("a key is its algorithm, with the key size behind a colon where it names one") {
		key("SHA224") shouldBe AlgorithmDateKey.of("SHA224", null)
		key("RSA:1900") shouldBe AlgorithmDateKey.of("RSA", 1900)
		key("RSA:1") shouldBe AlgorithmDateKey.of("RSA", 1)
		(key("RSA:1900") == key("RSA:3000")) shouldBe false
		(key("RSA:1900") == key("RSA")) shouldBe false
		AlgorithmDateKey.of("SHA224", null).text shouldBe "SHA224"
		AlgorithmDateKey.of("RSA", 1900).text shouldBe "RSA:1900"
		key("RSA:1900").keySize shouldBe 1900
	}

	test("a key whose size is no positive number stands for no entry, as the validation policy passes over it") {
		for (text in listOf("RSA:", "RSA:0", "RSA:-1900", "RSA:large", "RSA:1900:1")) {
			AlgorithmDateKey.parse(text).shouldBeNull()
		}
	}

	test("the names DSS reads as one encryption algorithm give one key, and no other name gives it") {
		val names = EncryptionAlgorithm.entries.flatMap { listOf(it.getName(), it.name) }.distinct() +
			listOf("EC", "ECC", "Ed25519", "Ed448")

		for (name in names) {
			names.filter { key("$it:256") == key("$name:256") } shouldBe
				names.filter { EncryptionAlgorithm.forName(it) == EncryptionAlgorithm.forName(name) }
			key(name).algorithm shouldBe EncryptionAlgorithm.forName(name).getName()
		}
	}

	test("a hash algorithm has one key under its constant and under the policy's name for it") {
		for (algorithm in HashAlgorithm.entries) {
			key(algorithm.name) shouldBe key(algorithm.dssName)
			key(algorithm.name).text shouldBe algorithm.dssName
		}
		HashAlgorithm.entries.map { key(it.name) }.distinct().size shouldBe HashAlgorithm.entries.size
	}

	test("the key of an algorithm that expires is that of its name and key size") {
		ExpiringAlgorithm("RSASSA_PSS", 1900, LocalDate(2030, 1, 1)).key shouldBe key("RSASSA-PSS:1900")
		ExpiringAlgorithm("SHA224", null, LocalDate(2030, 1, 1)).key shouldBe key("SHA224")
	}
})
