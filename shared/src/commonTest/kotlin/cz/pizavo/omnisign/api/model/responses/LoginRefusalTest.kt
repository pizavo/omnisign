package cz.pizavo.omnisign.api.model.responses

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * Pins the codes of [LoginRefusal], which servers and web apps of different versions exchange, and checks that only
 * those are read back.
 */
class LoginRefusalTest : FunSpec({

	test("the codes stay as servers and web apps already released know them") {
		LoginRefusal.PARAMETER shouldBe "error"
		LoginRefusal.entries.map { it.name } shouldContainExactly listOf(
			"ACCESS_DENIED",
			"OAUTH_FAILED",
			"PROXY_FAILED",
			"ID_TOKEN_MISSING",
			"ID_TOKEN_INVALID",
			"ID_TOKEN_SUB_MISMATCH",
			"USERINFO_FAILED",
			"DOMAIN_NOT_ALLOWED",
			"EMAIL_NOT_VERIFIED",
			"CLAIMS_NOT_SATISFIED",
		)
	}

	test("each code is read back, and nothing else is") {
		LoginRefusal.entries.forEach { LoginRefusal.ofCode(it.name) shouldBe it }
		listOf(null, "", "access_denied", "domain_not_allowed", "SOMETHING_NEWER", "<b>OAUTH_FAILED</b>").forEach {
			withClue("$it") { LoginRefusal.ofCode(it).shouldBeNull() }
		}
	}
})
