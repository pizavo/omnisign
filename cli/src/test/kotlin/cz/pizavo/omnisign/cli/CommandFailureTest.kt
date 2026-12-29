package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import com.github.ajalt.clikt.testing.test
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith

/**
 * Behavioral tests for [failWith], through which CLI commands report an operation that failed.
 *
 * The exit status is what a script relies on, and the lines on stderr are what a reader relies on,
 * so both are pinned: the summary comes before the error's message unless it is that message, the
 * details follow it, a cause that only repeats the details is left out, and a hint at the CLI
 * options or commands that remedy the error comes last, for the errors that have one.
 */
class CommandFailureTest : FunSpec({

	val expiredHint = "Hint: To go on with this algorithm alone, give it a later date with --algo-expiry-override, " +
		"such as RIPEMD160=2030-12-31 or RSA:1900=2030-12-31, in 'omnisign config set' or 'omnisign config profile " +
		"edit'. --algo-expiration-level WARN there, or --algo-expiration-level-after-update WARN for one that has " +
		"expired since the validation policy was issued, accepts every expired algorithm."

	/** Run a command that reports [error] through [failWith], with [summary], and return the result. */
	fun failingWith(error: OperationError, summary: String? = null): CliktCommandTestResult =
		object : CliktCommand(name = "failing") {
			override fun run() {
				failWith(error, summary)
			}
		}.test(emptyList())

	/** The non-empty lines the command printed on stderr. */
	fun CliktCommandTestResult.errorLines(): List<String> = stderr.lines().filter { it.isNotEmpty() }

	test("exits with status 1 and prints nothing on stdout") {
		val result = failingWith(ConfigurationError.profileNotFound("ghost"))

		result.statusCode shouldBe 1
		result.stdout shouldBe ""
	}

	test("prints the message alone when there is no summary") {
		val result = failingWith(ConfigurationError.profileNotFound("ghost"))

		result.errorLines() shouldBe listOf("❌ Profile 'ghost' does not exist")
	}

	test("puts the summary before the message") {
		val result = failingWith(ConfigurationError.saveFailed(), summary = "Failed to save profile")

		result.errorLines() shouldBe listOf("❌ Failed to save profile: Failed to save configuration")
	}

	test("prints a summary that is the message itself only once") {
		val result = failingWith(ConfigurationError.saveFailed(), summary = "Failed to save configuration")

		result.errorLines() shouldBe listOf("❌ Failed to save configuration")
	}

	test("escapes control characters in the details and the cause, and keeps their lines and tabs") {
		val result = failingWith(
			ConfigurationError.loadFailed(
				details = "token 'Card\u001B[2K'\n\tslot 1",
				cause = RuntimeException("no token\rCard\u0007"),
			),
		)

		result.errorLines() shouldBe listOf(
			"❌ Failed to load configuration",
			"Details: token 'Card\\u001b[2K'",
			"        slot 1",
			"Cause: no token",
			"Card\\u0007",
		)
	}

	test("follows the message with the details and a cause that adds to them") {
		val result = failingWith(
			ConfigurationError.loadFailed(
				details = "config file is not valid JSON",
				cause = RuntimeException("Unexpected token at offset 42"),
			),
		)

		result.errorLines() shouldBe listOf(
			"❌ Failed to load configuration",
			"Details: config file is not valid JSON",
			"Cause: Unexpected token at offset 42",
		)
	}

	test("leaves out a cause that only repeats the details") {
		val message = "config file is not valid JSON"

		val result = failingWith(ConfigurationError.loadFailed(details = message, cause = RuntimeException(message)))

		result.errorLines() shouldBe listOf("❌ Failed to load configuration", "Details: $message")
	}

	test("prints the cause of an error that carries no details") {
		val result = failingWith(ConfigurationError.loadFailed(cause = RuntimeException("disk unplugged")))

		result.errorLines() shouldBe listOf("❌ Failed to load configuration", "Cause: disk unplugged")
	}

	test("ends a missing timestamp server with the options that configure one, which the message leaves out") {
		val result = failingWith(SigningError.timestampServerRequired("PADES_BASELINE_T"), summary = "Signing Error")

		result.errorLines() shouldBe listOf(
			"❌ Signing Error: A timestamp server (TSA) must be configured to sign at level PADES_BASELINE_T.",
			"Hint: Use 'omnisign config set --timestamp-url <url>' or supply '--timestamp-url' for this operation.",
		)
	}

	test("ends an expired hash algorithm with the option that extends it alone and those that accept every one") {
		val error = SigningError.expiredAlgorithm(
			algorithm = "RIPEMD160",
			expirationDate = "2014-12-31",
			details = "Change the hash algorithm.",
		)

		val lines = failingWith(error).errorLines()

		lines.first() shouldStartWith "❌ Algorithm RIPEMD160 expired on 2014-12-31 per ETSI TS 119 312."
		lines[1] shouldStartWith "Details: Change the hash algorithm"
		lines.last() shouldBe expiredHint
		lines.size shouldBe 3
	}

	test("ends an expired hash algorithm of the timestamp server with the same hint") {
		val error = ConfigurationError.InvalidConfiguration(
			LocalizableText.of(MessageKey.TIMESTAMP_ALGORITHM_EXPIRED, "RIPEMD160", "2014-08-01"),
			details = "Choose another hash algorithm for the timestamp server.",
		)

		val lines = failingWith(error).errorLines()

		lines.first() shouldStartWith "❌ Timestamp hash algorithm RIPEMD160 expired on 2014-08-01"
		lines[1] shouldBe "Details: Choose another hash algorithm for the timestamp server."
		lines.last() shouldBe expiredHint
		lines.size shouldBe 3
	}

	test("ends an expired signing key with the option that extends it alone and those that accept every one") {
		val error = SigningError.expiredKey("RSA", 1024, "2019-10-01", details = "Sign with another certificate")

		val lines = failingWith(error).errorLines()

		lines.first() shouldStartWith "❌ The signing key, RSA with 1024 bits, expired on 2019-10-01"
		lines[1] shouldBe "Details: Sign with another certificate"
		lines.last() shouldBe expiredHint
		lines.size shouldBe 3
	}

	test("ends an expired certificate with the option that signs with it all the same") {
		val error = SigningError.certificateExpired("Jan Novák", "2026-10-01, 10:00:00 (+02:00)")

		failingWith(error).errorLines() shouldBe listOf(
			"❌ The certificate issued to Jan Novák expired on 2026-10-01, 10:00:00 (+02:00), so the document was not " +
				"signed: the signature would not validate. Sign with another certificate",
			"Hint: Add --allow-expired-certificate to sign with this certificate all the same. Such a signature " +
				"fails validation.",
		)
	}

	test("gives no hint for a certificate that is not valid yet, which no option lets sign") {
		val error = SigningError.certificateNotYetValid("Jan Novák", "2027-10-01, 10:00:00 (+02:00)")

		failingWith(error).errorLines() shouldBe listOf(
			"❌ The certificate issued to Jan Novák is not valid until 2027-10-01, 10:00:00 (+02:00), so the document " +
				"was not signed. Check the clock of the computer that signs, or sign with another certificate",
		)
	}

	test("gives no hint for a failure the timestamp server reports, which no option remedies") {
		val error = SigningError.TimestampError(LocalizableText.of(MessageKey.TIMESTAMP_NO_TOKEN, "http://tsa.example"))

		failingWith(error).errorLines() shouldBe
			listOf("❌ Timestamp server (http://tsa.example) failed to produce a timestamp token")
	}

	test("ends a keystore that holds several keys, and no alias, with the command that lists their aliases") {
		val result = failingWith(SigningError.keystoreCertificateRequired(), summary = "Signing Error")

		result.errorLines() shouldBe listOf(
			"❌ Signing Error: The PKCS#12 file holds more than one key, so the alias of the certificate to sign " +
				"with is required",
			"Hint: Run 'omnisign certificates list --keystore <file>' to see the aliases of its certificates, and " +
				"pass one with --certificate.",
		)
	}

	test("ends an alias that matches no certificate with the commands that list the aliases of tokens and files") {
		val result = failingWith(SigningError.noCertificateFoundForAlias("signer"), summary = "Signing Error")

		result.errorLines() shouldBe listOf(
			"❌ Signing Error: No suitable certificate found for alias 'signer'",
			"Hint: Run 'omnisign certificates list' to see the aliases of the certificates on your tokens, or " +
				"'omnisign certificates list --keystore <file>' for those of a PKCS#12 file.",
		)
	}

	test("ends a new profile named none with why the name is refused and how an import takes another") {
		val result = failingWith(ConfigurationError.profileNameReserved("None"), summary = "Failed to save profile")

		result.errorLines() shouldBe listOf(
			"❌ Failed to save profile: A profile cannot be named 'None', which stands for no profile; choose " +
				"another name",
			"Hint: 'omnisign config profile use none' clears the active profile, so it could never activate a " +
				"profile of that name. Choose another name; 'omnisign config profile import' takes one with --name.",
		)
	}
})
