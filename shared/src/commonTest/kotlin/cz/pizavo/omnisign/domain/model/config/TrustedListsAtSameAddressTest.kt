package cz.pizavo.omnisign.domain.model.config

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

/**
 * Verifies which trusted lists [sharingAddressOf] finds: those loaded from the same address, however it is written,
 * and none that the list or a profile replaces.
 */
class TrustedListsAtSameAddressTest : FunSpec({

	/** Whether a list loaded from [other] is found at the address of one loaded from [source]. */
	fun same(source: String, other: String): Boolean =
		listOf(CustomTrustedListConfig("other", other)).sharingAddressOf(CustomTrustedListConfig("list", source))
			.isNotEmpty()

	test("spellings that lead to the same address are the same") {
		listOf(
			"https://tl.example.org/tl.xml" to "HTTPS://TL.Example.ORG:443/tl.xml#lists",
			"http://tl.example.org" to "http://tl.example.org:80/",
			"http://tl.example.org?a=1" to "http://tl.example.org/?a=1",
			"ftp://tl.example.org/tl.xml" to "ftp://tl.example.org:21/tl.xml",
			"ldap://tl.example.org/cn=TL" to "ldap://tl.example.org:389/cn=TL",
			"https://reader@tl.example.org/tl.xml" to "https://reader@TL.example.org/tl.xml",
			"https://[2001:DB8::1]/tl.xml" to "https://[2001:db8::1]:443/tl.xml",
			"file:///srv/lists/tl.xml" to "file:/srv/lists/tl.xml",
			"file:///C:/Lists/TL.xml" to "file:/c:/lists/tl.xml",
			"tl.xml" to "tl.xml",
		).forEach { (source, other) -> withClue("$source and $other") { same(source, other) shouldBe true } }
	}

	test("addresses that lead to different places are different") {
		listOf(
			"https://tl.example.org/tl.xml" to "https://tl.example.org/TL.xml",
			"https://tl.example.org/tl.xml?country=CZ" to "https://tl.example.org/tl.xml?country=SK",
			"https://tl.example.org/tl.xml" to "http://tl.example.org/tl.xml",
			"https://tl.example.org/tl.xml" to "https://tl.example.org:8443/tl.xml",
			"https://tl.example.org/tl.xml" to "https://tl.example.org:80/tl.xml",
			"https://tl.example.org/tl.xml" to "https://tl2.example.org/tl.xml",
			"https://reader@tl.example.org/tl.xml" to "https://Reader@tl.example.org/tl.xml",
			"file:///srv/lists/tl.xml" to "file:///srv/lists/TL.xml",
			"tl.xml" to "TL.xml",
		).forEach { (source, other) -> withClue("$source and $other") { same(source, other) shouldBe false } }
	}

	test("every other list at the address is found, whatever its signing certificate, and no list of the same name") {
		val address = "https://tl.example.org/tl.xml"
		val signed = CustomTrustedListConfig("signed", address, "/certs/signer.pem")
		val unsigned = CustomTrustedListConfig("unsigned", address)
		val elsewhere = CustomTrustedListConfig("elsewhere", "https://tl.example.org/other.xml")
		val lists = listOf(signed, elsewhere, unsigned)

		lists.sharingAddressOf(CustomTrustedListConfig("new", address)) shouldContainExactly listOf(signed, unsigned)
		lists.sharingAddressOf(signed) shouldContainExactly listOf(unsigned)
		lists.sharingAddressOf(elsewhere).shouldBeEmpty()
	}

	test("a global list does not count while a list of the profile stands in for it") {
		val address = "https://tl.example.org/tl.xml"
		val global = listOf(CustomTrustedListConfig("national", address), CustomTrustedListConfig("state", address))
		val own = CustomTrustedListConfig("ours", address)
		val replacing = CustomTrustedListConfig("national", "https://tl.example.org/other.xml")

		global.sharingAddressOf(own, replacing = listOf(own, replacing)).map { it.name } shouldContainExactly
			listOf("state")
	}
})
