package cz.pizavo.omnisign

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that [requestsJson] finds the root command's `--json` before the subcommand the arguments invoke, which
 * decides how the CLI reports a failure nothing reported.
 */
class RequestsJsonTest : FunSpec({

	test("asks for JSON when --json comes before the subcommand, or with no subcommand at all") {
		requestsJson(arrayOf("--json", "sign", "-f", "in.pdf")) shouldBe true
		requestsJson(arrayOf("--verbose", "--json", "validate", "-f", "in.pdf")) shouldBe true
		requestsJson(arrayOf("--log-file", "run.log", "--json", "timestamp")) shouldBe true
		requestsJson(arrayOf("--json")) shouldBe true
	}

	test("does not without --json before the subcommand") {
		requestsJson(arrayOf("sign", "-f", "in.pdf")) shouldBe false
		requestsJson(arrayOf("config", "export", "--json")) shouldBe false
		requestsJson(arrayOf("--log-file", "run.log")) shouldBe false
		requestsJson(emptyArray()) shouldBe false
	}
})
