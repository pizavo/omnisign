package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parsers.OptionInvocation
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.Omnisign
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/**
 * Verifies that [asSensitive] hands on the exact text of a password given on the command line, that the help shows
 * such an option as one that takes a text, and that every option of the CLI that takes a password is wrapped by it, so
 * that no command prints one. An option counts as one of these when the last word of its name says so, whichever
 * command has it, `omnisign` itself among them.
 */
class AsSensitiveTest : FunSpec({

	val passwordOption = Regex("--(.+-)?(password|passphrase|secret|pin)")

	/** Every command below [command], each with the names it is called by, such as `config set`. */
	fun commandsOf(command: CoreCliktCommand, prefix: String = ""): List<Pair<String, CoreCliktCommand>> =
		command.registeredSubcommands().flatMap { sub ->
			val path = "$prefix${sub.commandName}"
			listOf(path to sub) + commandsOf(sub, "$path ")
		}

	/** A command with a plain option, a password option, and one that is taken from the command line only. */
	class Probe : CliktCommand(name = "probe") {
		val plain by option("--plain", help = "A text")
		val password by option("--password", help = "A password").asSensitive()
		val secret by option("--secret", help = "A secret").asSensitive().commandLineOnly()

		override fun run() = Unit
	}

	test("the exact text given becomes the value, an empty one told from an option that is not given") {
		for (password in listOf("s3cret", "", " padded ", "Řeřicha €")) {
			val probe = Probe()

			probe.test(listOf("--password", password, "--secret", password)).statusCode shouldBe 0

			withClue(password) {
				probe.password shouldBe password.sensitive()
				probe.secret shouldBe password.sensitive()
			}
		}
		val probe = Probe()

		probe.test(emptyList()).statusCode shouldBe 0
		probe.password.shouldBeNull()
		probe.secret.shouldBeNull()
	}

	test("the help shows a password option as it shows a plain one") {
		val help = Probe().test(listOf("--help")).stdout

		Regex("--\\w+=\\S+").findAll(help).map { it.value }.toList() shouldContainExactlyInAnyOrder
			listOf("--plain=<text>", "--password=<text>", "--secret=<text>")
	}

	test("a command prints its plain options, but not its passwords") {
		val probe = Probe()

		probe.test(listOf("--plain", "shown", "--password", "s3cret", "--secret", "s3cret"))

		probe.toString() shouldContain "shown"
		probe.toString() shouldNotContain "s3cret"
	}

	test("no command of the CLI prints a password it is given") {
		val context = Probe().also { it.test(emptyList()) }.currentContext
		val root = Omnisign()
		val given = (listOf(root.commandName to root) + commandsOf(root)).flatMap { (path, command) ->
			command.registeredOptions().mapNotNull { option ->
				val name = option.names.firstOrNull(passwordOption::matches) ?: return@mapNotNull null
				option.finalize(context, listOf(OptionInvocation(name, listOf("s3cret"))))
				withClue("$path $name") { command.toString() shouldNotContain "s3cret" }
				"$path $name"
			}
		}

		given shouldContainExactlyInAnyOrder listOf(
			"sign --keystore-password", "sign --timestamp-password", "timestamp --timestamp-password",
			"validate --timestamp-password", "certificates list --keystore-password",
			"config set --timestamp-password", "config set --proxy-password",
			"config profile create --timestamp-password", "config profile edit --timestamp-password",
		)
	}
})
