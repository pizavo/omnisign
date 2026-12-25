package cz.pizavo.omnisign.data.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

/**
 * Verifies [Pkcs11TokenInfoDeduplicator]: the serial-based collapse, the
 * direct-before-proxy-before-CryptoTokenKit-bridge ordering, the "identities required" rule,
 * proxy-path and bridge recognition, serial normalisation, and the mark on a token that its library
 * presents in several slots.
 */
class Pkcs11TokenInfoDeduplicatorTest : FunSpec({

	/** The NUL character PKCS#11 pads its fields with, written without a Unicode escape. */
	val nul = Char(0)

	fun id(label: String, serial: String, path: String) =
		Pkcs11TokenIdentity(label = label, serialNumber = serial, libraryPath = path)

	test("isProxyPath recognises p11-kit-proxy paths") {
		val d = Pkcs11TokenInfoDeduplicator()
		d.isProxyPath("/usr/lib/x86_64-linux-gnu/pkcs11/p11-kit-proxy.so").shouldBeTrue()
		d.isProxyPath("/usr/lib64/pkcs11/p11-kit-proxy.so").shouldBeTrue()
	}

	test("isProxyPath rejects non-proxy paths") {
		val d = Pkcs11TokenInfoDeduplicator()
		d.isProxyPath("/usr/lib/libeTPkcs11.so").shouldBeFalse()
		d.isProxyPath("/usr/lib/opensc-pkcs11.so").shouldBeFalse()
	}

	test("normalizeSerial strips whitespace, null bytes, and uppercases") {
		normalizeSerial("abc 123$nul$nul") shouldBe "ABC123"
	}

	test("normalizeSerial produces identical output for space-padded and null-padded serials") {
		normalizeSerial("SN-42$nul$nul$nul") shouldBe normalizeSerial("SN-42" + " ".repeat(3))
	}

	test("normalizeSerial handles already-clean serial unchanged except for case") {
		normalizeSerial("ABC123") shouldBe "ABC123"
		normalizeSerial("abc123") shouldBe "ABC123"
	}

	test("buildTokenInfoList drops libraries that returned no identities") {
		val d = Pkcs11TokenInfoDeduplicator()

		val tokens = d.buildTokenInfoList(
			listOf(
				Triple("Empty Lib", "/empty.so", emptyList()),
				Triple("Real Lib", "/real.so", listOf(id("Token", "SN1", "/real.so"))),
			)
		)

		tokens.shouldHaveSize(1)
		tokens.first().id shouldBe "pkcs11-SN1"
		tokens.first().path shouldBe "/real.so"
	}

	test("buildTokenInfoList collapses the same serial reported by multiple libraries") {
		val d = Pkcs11TokenInfoDeduplicator()

		val tokens = d.buildTokenInfoList(
			listOf(
				Triple("Lib A", "/a.so", listOf(id("Token", "DUP", "/a.so"))),
				Triple("Lib B", "/b.so", listOf(id("Token", "DUP", "/b.so"))),
			)
		)

		tokens.shouldHaveSize(1)
	}

	test("buildTokenInfoList marks the token that its own library presents in several slots, and no other") {
		val d = Pkcs11TokenInfoDeduplicator()

		val tokens = d.buildTokenInfoList(
			listOf(
				Triple(
					"Lib A",
					"/a.so",
					listOf(
						id("Dual", "SN1", "/a.so").copy(slotId = 1),
						id("Dual PIN 2", "sn1 ", "/a.so").copy(slotId = 2),
						id("Single", "SN2", "/a.so").copy(slotId = 3),
					),
				),
				Triple("Lib B", "/b.so", listOf(id("Single", "SN2", "/b.so"))),
			)
		)

		tokens.map { Triple(it.name, it.pkcs11SlotId, it.severalSlots) } shouldBe
			listOf(Triple("Dual", 1L, true), Triple("Single", 3L, false))
	}

	test("buildTokenInfoList prefers a direct path over the p11-kit proxy for the same serial") {
		val d = Pkcs11TokenInfoDeduplicator()

		val tokens = d.buildTokenInfoList(
			listOf(
				Triple("p11-kit Proxy", "/usr/lib/pkcs11/p11-kit-proxy.so", listOf(id("T", "SHARED", "/usr/lib/pkcs11/p11-kit-proxy.so"))),
				Triple("SafeNet eToken", "/usr/lib/libeTPkcs11.so", listOf(id("T", "SHARED", "/usr/lib/libeTPkcs11.so"))),
			)
		)

		tokens.shouldHaveSize(1)
		tokens.first().path shouldBe "/usr/lib/libeTPkcs11.so"
	}

	test("buildTokenInfoList prefers a direct library and the p11-kit proxy over the CryptoTokenKit bridge") {
		val d = Pkcs11TokenInfoDeduplicator()
		val bridge = "/usr/lib/ssh-keychain.dylib"
		val proxy = "/opt/homebrew/lib/pkcs11/p11-kit-proxy.so"
		val opensc = "/Library/OpenSC/lib/opensc-pkcs11.so"

		val tokens = d.buildTokenInfoList(
			listOf(
				Triple(
					"macOS Smart Card (PC/SC)",
					bridge,
					listOf(id("PIV", "CARD-1", bridge), id("PIV", "CARD-2", bridge)),
				),
				Triple("p11-kit Proxy", proxy, listOf(id("PIV", "CARD-2", proxy), id("PIV", "CARD-3", proxy))),
				Triple("OpenSC", opensc, listOf(id("PIV", "CARD-3", opensc))),
			)
		)

		tokens.map { it.id to it.path } shouldBe listOf(
			"pkcs11-CARD-3" to opensc,
			"pkcs11-CARD-2" to proxy,
			"pkcs11-CARD-1" to bridge,
		)
	}

	test("isCryptoTokenKitBridge recognises ssh-keychain.dylib by its file name only") {
		val d = Pkcs11TokenInfoDeduplicator()
		d.isCryptoTokenKitBridge("/usr/lib/ssh-keychain.dylib").shouldBeTrue()
		d.isCryptoTokenKitBridge("/opt/ssh-keychain.dylib/opensc-pkcs11.so").shouldBeFalse()
		d.isCryptoTokenKitBridge("/usr/lib/libssh-keychain.dylib").shouldBeFalse()
	}

	test("buildTokenInfoList produces separate entries for distinct serials") {
		val d = Pkcs11TokenInfoDeduplicator()

		val tokens = d.buildTokenInfoList(
			listOf(
				Triple("Lib", "/lib.so", listOf(id("A", "SN-1", "/lib.so"), id("B", "SN-2", "/lib.so"))),
			)
		)

		tokens.shouldHaveSize(2)
		tokens.map { it.name }.toSet() shouldBe setOf("A", "B")
	}

	test("buildTokenInfoList returns empty for no candidates") {
		Pkcs11TokenInfoDeduplicator().buildTokenInfoList(emptyList()).shouldBeEmpty()
	}
})
