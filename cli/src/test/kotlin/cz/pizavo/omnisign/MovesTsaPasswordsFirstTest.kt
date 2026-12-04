package cz.pizavo.omnisign

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies the subcommands before which [movesTsaPasswordsFirst] has the CLI move timestamp server passwords stored
 * under a username alone to the key of their server.
 *
 * Only those that send a password move them first, as moving one may wait for the keyring to be unlocked. A `config`
 * subcommand only stops configurations on different servers from sharing one, which [migrateBeforeRun] does without
 * the keyring, as [MigrateBeforeRunTest] verifies.
 */
class MovesTsaPasswordsFirstTest : FunSpec({

	test("moves them before the subcommands that send a timestamp server password") {
		movesTsaPasswordsFirst(arrayOf("sign", "-f", "in.pdf", "-o", "out.pdf")) shouldBe true
		movesTsaPasswordsFirst(arrayOf("timestamp", "-f", "in.pdf", "-o", "out.pdf")) shouldBe true
		movesTsaPasswordsFirst(arrayOf("--json", "renew", "--all")) shouldBe true
		movesTsaPasswordsFirst(arrayOf("--log-file", "sign", "renew", "--all")) shouldBe true
	}

	test("moves none before a config subcommand, which may not need the keyring at all") {
		movesTsaPasswordsFirst(arrayOf("config", "profile", "edit", "b", "--timestamp-password", "-")) shouldBe false
		movesTsaPasswordsFirst(arrayOf("config", "profile", "show", "b")) shouldBe false
		movesTsaPasswordsFirst(arrayOf("--log-file=run.log", "config", "import", "config.json")) shouldBe false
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
