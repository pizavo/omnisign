package cz.pizavo.omnisign

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies the subcommands before which [movesTsaPasswordsFirst] has the CLI move timestamp server passwords stored
 * under a username alone to the key of their server.
 *
 * Those that send a password move them first, and so does every `config` subcommand: run before the move, one that
 * changed a configuration sharing a password with another on a different server could leave the other the only one
 * naming it, and the move would then keep that password for the other's server. No other subcommand moves them, as
 * moving one may wait for the keyring to be unlocked.
 */
class MovesTsaPasswordsFirstTest : FunSpec({

	test("moves them before the subcommands that send a timestamp server password") {
		movesTsaPasswordsFirst(arrayOf("sign", "-f", "in.pdf", "-o", "out.pdf")) shouldBe true
		movesTsaPasswordsFirst(arrayOf("timestamp", "-f", "in.pdf", "-o", "out.pdf")) shouldBe true
		movesTsaPasswordsFirst(arrayOf("--json", "renew", "--all")) shouldBe true
		movesTsaPasswordsFirst(arrayOf("--log-file", "sign", "renew", "--all")) shouldBe true
	}

	test("moves them before every config subcommand, which can change the configurations that name a password") {
		movesTsaPasswordsFirst(arrayOf("config", "profile", "edit", "b", "--timestamp-password", "-")) shouldBe true
		movesTsaPasswordsFirst(arrayOf("config", "profile", "remove", "b")) shouldBe true
		movesTsaPasswordsFirst(arrayOf("config", "set", "--timestamp-url", "https://tsa.example.com")) shouldBe true
		movesTsaPasswordsFirst(arrayOf("--log-file=run.log", "config", "import", "config.json")) shouldBe true
	}

	test("moves none before any other subcommand, or when none is invoked") {
		movesTsaPasswordsFirst(arrayOf("validate", "-f", "in.pdf")) shouldBe false
		movesTsaPasswordsFirst(arrayOf("certificates", "list")) shouldBe false
		movesTsaPasswordsFirst(arrayOf("diagnose", "pkcs11")) shouldBe false
		movesTsaPasswordsFirst(arrayOf("schedule", "status")) shouldBe false
		movesTsaPasswordsFirst(arrayOf("--help")) shouldBe false
		movesTsaPasswordsFirst(arrayOf("--log-file", "sign")) shouldBe false
		movesTsaPasswordsFirst(emptyArray()) shouldBe false
	}
})
