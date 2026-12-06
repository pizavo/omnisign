package cz.pizavo.omnisign.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * Unit tests for [chooseLoginEmail], which picks from a GitHub account's addresses the one a login
 * under a list of concrete domains is judged and signed in by.
 */
class GitHubEmailTest : FunSpec({
    val domains = listOf("example.com")

    /**
     * A listed address, verified and not primary unless told otherwise.
     *
     * @param address The address.
     * @param verified Its `verified` flag, or `null` for none.
     * @param primary Whether it is the account's primary address.
     */
    fun listed(address: String, verified: Boolean? = true, primary: Boolean = false) =
        GitHubEmail(address, verified, primary)

    test("the primary address is chosen when it is verified and in the domains") {
        val emails = listOf(listed("a@example.com"), listed("b@example.com", primary = true))

        emails.chooseLoginEmail(domains) shouldBe listed("b@example.com", primary = true)
    }

    test("the first verified address in the domains is chosen when the primary one is outside them") {
        val emails = listOf(
            listed("me@personal.example", primary = true),
            listed("a@example.com"),
            listed("b@example.com"),
        )

        emails.chooseLoginEmail(domains) shouldBe listed("a@example.com")
    }

    test("a verified address in the domains is chosen over an unverified primary one") {
        val emails = listOf(listed("a@example.com", verified = false, primary = true), listed("b@example.com"))

        emails.chooseLoginEmail(domains) shouldBe listed("b@example.com")
    }

    test("an address the list says nothing about does not count as verified") {
        val emails = listOf(listed("a@example.com", verified = null, primary = true), listed("b@example.com"))

        emails.chooseLoginEmail(domains) shouldBe listed("b@example.com")
    }

    test("with no verified address in the domains, the primary one in them is chosen, unverified") {
        val emails = listOf(
            listed("me@personal.example"),
            listed("a@example.com", verified = false),
            listed("b@example.com", verified = false, primary = true),
        )

        emails.chooseLoginEmail(domains) shouldBe listed("b@example.com", verified = false, primary = true)
    }

    test("with no verified and no primary address in the domains, the first one in them is chosen") {
        val emails = listOf(
            listed("me@personal.example", primary = true),
            listed("a@example.com", verified = false),
            listed("b@example.com", verified = null),
        )

        emails.chooseLoginEmail(domains) shouldBe listed("a@example.com", verified = false)
    }

    test("no address is chosen when none is in the domains") {
        val emails = listOf(listed("me@personal.example", primary = true), listed("dev@example.org"))

        emails.chooseLoginEmail(domains).shouldBeNull()
    }

    test("an address in a lookalike of a listed domain does not count as in it") {
        val emails = listOf(listed("ceo@fabrıkam.com", primary = true))

        emails.chooseLoginEmail(listOf("fabrikam.com")).shouldBeNull()
    }

    test("an address in any of several domains counts, whatever its case") {
        val emails = listOf(listed("me@personal.example", primary = true), listed("Dev@Fabrikam.COM"))

        emails.chooseLoginEmail(listOf("contoso.com", "fabrikam.com")) shouldBe listed("Dev@Fabrikam.COM")
    }
})
