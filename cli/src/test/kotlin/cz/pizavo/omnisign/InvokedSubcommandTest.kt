package cz.pizavo.omnisign

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies that [invokedSubcommand] finds the subcommand the arguments invoke, which decides the work the CLI does
 * before the command runs, past the root command's options and the value of its `--log-file`.
 */
class InvokedSubcommandTest : FunSpec({

	test("finds the subcommand after the root command's flags and the value of --log-file") {
		invokedSubcommand(arrayOf("sign", "-f", "in.pdf")) shouldBe "sign"
		invokedSubcommand(arrayOf("--json", "--verbose", "renew", "--all")) shouldBe "renew"
		invokedSubcommand(arrayOf("--log-file", "run.log", "timestamp", "in.pdf")) shouldBe "timestamp"
		invokedSubcommand(arrayOf("--log-file=run.log", "validate", "in.pdf")) shouldBe "validate"
		invokedSubcommand(arrayOf("--log-file", "sign", "renew", "--all")) shouldBe "renew"
	}

	test("finds none when the arguments name no subcommand") {
		invokedSubcommand(emptyArray()).shouldBeNull()
		invokedSubcommand(arrayOf("--help")).shouldBeNull()
		invokedSubcommand(arrayOf("--log-file", "run.log")).shouldBeNull()
	}
})
