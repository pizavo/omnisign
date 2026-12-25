package cz.pizavo.omnisign.config

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * Unit tests for [DocumentRequestsConfig] and [validateDocumentRequestsConfig].
 *
 * One client may have half of all document requests unless `perClient` says otherwise. A limit of 0 or less, which
 * would refuse every document, and a limit for one client above the one for all together, which would never apply,
 * fail startup with a message that names the key.
 */
class DocumentRequestsConfigValidatorTest : FunSpec({

	test("one client may have half of all document requests, rounded up, unless perClient is set") {
		DocumentRequestsConfig() shouldBe DocumentRequestsConfig(total = 100, perClient = 50)
		DocumentRequestsConfig(total = 15).perClient shouldBe 8
		DocumentRequestsConfig(total = 1).perClient shouldBe 1
	}

	test("the largest number is a limit like any other, and one client may have half of it") {
		val config = DocumentRequestsConfig(total = Int.MAX_VALUE)

		config.perClient shouldBe 1_073_741_824
		shouldNotThrowAny { validateDocumentRequestsConfig(config) }
	}

	test("accepts the defaults, a single document at a time, and as many for one client as for all") {
		shouldNotThrowAny {
			validateDocumentRequestsConfig(DocumentRequestsConfig())
			validateDocumentRequestsConfig(DocumentRequestsConfig(total = 1, perClient = 1))
			validateDocumentRequestsConfig(DocumentRequestsConfig(total = 30, perClient = 30))
		}
	}

	test("rejects a limit of 0 or less, naming the key and what to write") {
		for (limit in listOf(0, -1)) {
			for ((key, config) in listOf(
				"total" to DocumentRequestsConfig(total = limit, perClient = 1),
				"perClient" to DocumentRequestsConfig(total = 10, perClient = limit),
			)) {
				val ex = shouldThrow<IllegalArgumentException> { validateDocumentRequestsConfig(config) }
				withClue("$key $limit") {
					ex.message!! shouldContain "documentRequests.$key is $limit, which would refuse every document"
					ex.message!! shouldContain "1 or more"
				}
			}
		}
	}

	test("rejects a perClient above total, naming both") {
		val ex = shouldThrow<IllegalArgumentException> {
			validateDocumentRequestsConfig(DocumentRequestsConfig(total = 20, perClient = 21))
		}
		ex.message shouldBe "documentRequests.perClient is 21, more than documentRequests.total, which is 20. " +
			"Raise documentRequests.total or lower documentRequests.perClient."
	}
})
