package cz.pizavo.omnisign.api

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.net.InetAddress

/**
 * Verifies that [addressKeyOf] gives one key to each client: an IPv4 address by itself, all addresses of one IPv6 /64
 * network together, and every spelling of an address alike, with a zone or as an IPv4 address written as IPv6, by Java
 * or by a translator. A text that is no address gives the one key all such texts share, never a key of its own.
 */
class ClientKeyTest : FunSpec({

	/** The key of the client whose network is, or starts with, [address]. */
	fun client(address: String): ClientKey = ClientKey.Address(InetAddress.ofLiteral(address))

	test("each IPv4 address is a client of its own") {
		addressKeyOf("192.0.2.1") shouldBe client("192.0.2.1")
		addressKeyOf("192.0.2.2") shouldBe client("192.0.2.2")
		addressKeyOf("192.0.2.1") shouldNotBe addressKeyOf("192.0.2.2")
	}

	test("the addresses of one IPv6 /64 network are one client") {
		val addresses = listOf(
			"2001:db8:0:1::", "2001:db8:0:1::1", "2001:db8:0:1:8000::", "2001:db8:0:1:a11:22ff:fe33:4455",
			"2001:db8:0:1:ffff:ffff:ffff:ffff",
		)
		for (address in addresses) withClue(address) { addressKeyOf(address) shouldBe client("2001:db8:0:1::") }
	}

	test("the neighbouring IPv6 /64 networks are other clients") {
		addressKeyOf("2001:db8:0:0:ffff:ffff:ffff:ffff") shouldBe client("2001:db8::")
		addressKeyOf("2001:db8:0:2::") shouldBe client("2001:db8:0:2::")
		addressKeyOf("2001:db8:0:101::1") shouldBe client("2001:db8:0:101::")
	}

	test("an IPv4 address written as IPv6 is the client with that IPv4 address") {
		for (address in listOf("::ffff:192.0.2.1", "::FFFF:c000:201", "0:0:0:0:0:ffff:c000:201")) {
			withClue(address) { addressKeyOf(address) shouldBe client("192.0.2.1") }
		}
	}

	test("an IPv4 address that a translator wrote as IPv6 is the client with that IPv4 address") {
		for (address in listOf("64:ff9b::192.0.2.1", "64:FF9B::c000:201", "64:ff9b:0:0:0:0:c000:0201")) {
			withClue(address) { addressKeyOf(address) shouldBe client("192.0.2.1") }
		}
		addressKeyOf("64:ff9b::192.0.2.2") shouldBe client("192.0.2.2")
	}

	test("an address that only begins like a translated one counts by its /64 network") {
		addressKeyOf("64:ff9b::1:c000:201") shouldBe client("64:ff9b::")
		addressKeyOf("64:ff9b:1::c000:201") shouldBe client("64:ff9b:1::")
	}

	test("the spelling of an IPv6 address makes no new client") {
		val spellings = listOf("2001:DB8:0:1::7", "2001:0db8:0000:0001:0000:0000:0000:0007", "[2001:db8:0:1::7]")
		for (spelling in spellings) withClue(spelling) { addressKeyOf(spelling) shouldBe client("2001:db8:0:1::") }
	}

	test("a zone makes no new client, even one that names no interface of this machine") {
		for (address in listOf("fe80::1", "fe80::1%1", "fe80:0:0:0:0:0:0:1%no-such-interface", "[fe80::1%7]")) {
			withClue(address) { addressKeyOf(address) shouldBe client("fe80::") }
		}
	}

	test("all texts that are no address are one client together") {
		val texts = listOf("unknown", "localhost", "client.example", "other.example", "", "999.0.2.1", "2001:db8::x")
		for (text in texts) withClue("'$text'") { addressKeyOf(text) shouldBe ClientKey.UnknownAddress }
	}
})
