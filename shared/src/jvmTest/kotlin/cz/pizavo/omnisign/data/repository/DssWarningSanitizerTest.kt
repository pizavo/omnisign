package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.DssWarningSanitizer.WarningCategory
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf

/**
 * Verifies the [DssWarningSanitizer] correctly classifies, groups, and summarizes
 * raw DSS warning messages into user-friendly output, and that a summary asked for with
 * `concerns` counts, names and dates the objects it accepts alone.
 */
class DssWarningSanitizerTest : FunSpec({

	val sanitizer = DssWarningSanitizer()

	val staleDetail = "No revocation data found after the best signature time " +
			"[2026-07-09T09:21:41Z]! The nextUpdate available after : [2026-07-16T02:36:55Z]"
	val laterStaleDetail = "No revocation data found after the best signature time " +
			"[2026-07-09T09:21:41Z]! The nextUpdate available after : [2026-07-23T02:36:55Z]"
	val undatedStaleDetail = "No revocation data found after the best signature time [2026-07-09T09:21:41Z]!"
	val absentDetail = "No revocation data found for certificate!"
	val untrustedChainDetail = "Revocation data is skipped for untrusted certificate chain!"
	val accessPointMissing = "The certificate 'C-ABCD1234' requires a revocation data, which is not " +
			"acceptable due its configuration (no revocation access location points)!"
	val afterExpiry = "The revocation 'R-1234ABCD' was not issued during the validity period of the certificate! " +
			"Certificate: C-ABCD1234"

	val signingSuppressed = setOf(
		WarningCategory.REVOCATION_NOT_FOUND,
		WarningCategory.FRESH_REVOCATION_MISSING,
		WarningCategory.CERTIFICATE_PARSE_ERROR,
	)

	/**
	 * The message key of each summary in [result], in the order they are reported, paired with the
	 * objects that summary names.
	 */
	fun keyedIds(result: SanitizedWarnings) = result.annotatedSummaries.map {
		it.summary.shouldBeInstanceOf<LocalizableText.Keyed>().key to it.affectedIds
	}

	test("empty input produces empty output") {
		val result = sanitizer.sanitize(emptyList())
		result.summaries.shouldBeEmpty()
		result.raw.shouldBeEmpty()
	}

	test("raw list is always preserved intact") {
		val raw = listOf(
			"No revocation found for the certificate C-AAAA",
			"something unexpected",
		)
		val result = sanitizer.sanitize(raw)
		result.raw.shouldContainExactly(raw)
	}

	test("a warning OmniSign words itself keeps its key, between the categories and the unmatched messages") {
		val own = LocalizableText.of(MessageKey.SIGNING_ALGORITHM_EXPIRED, "RIPEMD160", "2014-08-01")
		val raw = listOf("Some completely unknown DSS message", "No revocation found for the certificate C-AAAA1111")

		val result = sanitizer.sanitize(raw, ownWarnings = listOf(own))

		result.annotatedSummaries.first().affectedIds shouldBe listOf("C-AAAA1111")
		result.annotatedSummaries.map { it.summary }.drop(1)
			.shouldContainExactly(own, LocalizableText.Literal("Some completely unknown DSS message"))
		result.raw.shouldContainExactly(listOf(own.english()) + raw)
	}

	test("a warning OmniSign words itself is reported when DSS says nothing") {
		val own = LocalizableText.of(MessageKey.TIMESTAMP_ALGORITHM_EXPIRED, "RIPEMD160", "2014-08-01")

		val result = sanitizer.sanitize(emptyList(), ownWarnings = listOf(own))

		result.annotatedSummaries.map { it.summary }.shouldContainExactly(own)
		result.raw.shouldContainExactly(own.english())
	}

	test("what DSS logs of a broken signature is left out only when OmniSign names the signature itself") {
		val raw = listOf(
			"Determining signing certificate from certificate candidates list failed: " +
				"[Best candidate validation failed : Unable to validate CMS Signature]",
			"Some completely unknown DSS message",
		)
		val unknown = LocalizableText.Literal(raw.last())
		val told = listOf(
			LocalizableText.of(MessageKey.WARNING_SIGNATURE_BROKEN, "Jane"),
			LocalizableText.of(MessageKey.WARNING_SIGNATURE_UNVERIFIABLE),
		)
		val other = LocalizableText.of(MessageKey.SIGNING_ALGORITHM_EXPIRED, "RIPEMD160", "2014-08-01")

		told.forEach { broken ->
			val named = sanitizer.sanitize(raw, ownWarnings = listOf(broken))

			named.annotatedSummaries.map { it.summary }.shouldContainExactly(broken, unknown)
			named.raw.shouldContainExactly(listOf(broken.english()) + raw)
		}
		sanitizer.sanitize(raw, ownWarnings = listOf(other)).annotatedSummaries.map { it.summary }
			.shouldContainExactly(other, LocalizableText.Literal(raw.first()), unknown)
	}

	test("REVOCATION_NOT_FOUND groups multiple certificates") {
		val raw = listOf(
			"No revocation found for the certificate C-AAAA1111BBBB2222CCCC3333DDDD4444EEEE5555FFFF6666",
			"No revocation found for the certificate C-1111222233334444555566667777888899990000AAAABBBB",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "2 certificates"
		result.summaries[0] shouldContain "CRL/OCSP"
	}

	test("REVOCATION_NOT_FOUND with a single certificate uses singular form") {
		val raw = listOf("No revocation found for the certificate C-ABCD1234")
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "1 certificate"
	}

	test("REVOCATION_UNTRUSTED_CHAIN patterns are matched") {
		val raw = listOf(
			"External revocation check is skipped for untrusted certificate : C-AAAA",
			"Revocation data is skipped for untrusted certificate chain! C-BBBB",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "chain ends at no trusted certificate"
	}

	test("REVOCATION_STATUS_UNKNOWN patterns are matched") {
		val raw = listOf(
			"The certificate 'C-ABCD1234' is not known to be not revoked!",
			"The certificate 'C-ABCD1234' does not contain a valid revocation data information!",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "Revocation status could not be confirmed"
	}

	test("POE warning about revocation older than the timestamp is REVOCATION_POE_STALE") {
		val raw = listOf("Revocation data is missing for one or more POE(s). [C-660A98F1: $staleDetail]")
		val result = sanitizer.sanitize(raw)
		result.categories shouldBe setOf(WarningCategory.REVOCATION_POE_STALE)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "1 certificate"
		result.summaries[0] shouldContain "predates the signature timestamp"
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("C-660A98F1")
	}

	test("REVOCATION_POE_STALE keeps its category and counts every certificate of a compound message") {
		val raw = listOf(
			"Revocation data is missing for one or more POE(s). " +
					"[C-660A98F1: $staleDetail; C-AB12CD34: $staleDetail]"
		)
		val result = sanitizer.sanitize(raw)
		result.categories shouldBe setOf(WarningCategory.REVOCATION_POE_STALE)
		result.summaries[0] shouldContain "2 certificates"
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("C-660A98F1", "C-AB12CD34")
	}

	test("the stale POE summary names the time by which newer revocation data is guaranteed") {
		val raw = listOf("Revocation data is missing for one or more POE(s). [C-660A98F1: $staleDetail]")
		val result = sanitizer.sanitize(raw)
		result.summaries[0] shouldContain "guarantees newer revocation data by 2026-07-16T02:36:55Z"
		result.summaries[0] shouldContain "closes the gap"
	}

	test("the stale POE summary reports the latest guaranteed time when certificates refresh separately") {
		val raw = listOf(
			"Revocation data is missing for one or more POE(s). " +
					"[C-660A98F1: $staleDetail; C-AB12CD34: $laterStaleDetail]"
		)
		val result = sanitizer.sanitize(raw)
		result.summaries[0] shouldContain "guarantees newer revocation data by 2026-07-23T02:36:55Z"
		result.summaries[0] shouldNotContain "2026-07-16T02:36:55Z"
	}

	test("the stale POE summary reports the latest guaranteed time of separate warnings, the later one first") {
		val raw = listOf(
			"Revocation data is missing for one or more POE(s). [C-AB12CD34: $laterStaleDetail]",
			"Revocation data is missing for one or more POE(s). [C-660A98F1: $staleDetail]",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries[0] shouldContain "guarantees newer revocation data by 2026-07-23T02:36:55Z"
		result.summaries[0] shouldNotContain "2026-07-16T02:36:55Z"
	}

	test("a summary asked for some of the objects counts, names and dates those alone") {
		val raw = listOf(
			"Revocation data is missing for one or more POE(s). " +
					"[C-660A98F1: $staleDetail; C-AB12CD34: $laterStaleDetail; C-CCCC3333: $undatedStaleDetail]"
		)
		fun summaryFor(vararg ids: String) =
			sanitizer.sanitize(raw, concerns = { it in ids }).annotatedSummaries.single()

		val dated = summaryFor("C-660A98F1", "C-CCCC3333")
		dated.summary shouldBe LocalizableText.of(
			MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME, "2 certificates", "2026-07-16T02:36:55Z",
		)
		dated.affectedIds shouldContainExactly listOf("C-660A98F1", "C-CCCC3333")
		summaryFor("C-AB12CD34").summary shouldBe LocalizableText.of(
			MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME, "1 certificate", "2026-07-23T02:36:55Z",
		)
		summaryFor("C-CCCC3333").summary shouldBe
			LocalizableText.of(MessageKey.WARNING_REVOCATION_POE_STALE_GENERIC, "1 certificate")
	}

	test("a category none of whose objects concern the caller is not reported, nor are messages naming none") {
		val raw = listOf(
			"Revocation data is missing for one or more POE(s). [C-660A98F1: $staleDetail]",
			"No timestamp token has been retrieved",
			"something unexpected",
		)

		val elsewhere = sanitizer.sanitize(raw, concerns = { it == "C-AB12CD34" })
		val nameless = sanitizer.sanitize(raw, concerns = { it == null })

		elsewhere.annotatedSummaries.shouldBeEmpty()
		elsewhere.categories.shouldBeEmpty()
		elsewhere.raw shouldBe raw
		nameless.categories shouldBe setOf(WarningCategory.TSP_FAILURE)
		nameless.annotatedSummaries.map { it.summary } shouldContainExactly listOf(
			LocalizableText.of(MessageKey.WARNING_TSP_FAILURE),
			LocalizableText.Literal("something unexpected"),
		)
	}

	test("a certificate two messages date is due at the later time, whichever message comes first") {
		val messages = listOf(
			"Revocation data is missing for one or more POE(s). [C-660A98F1: $staleDetail]",
			"Revocation data is missing for one or more POE(s). [C-660A98F1: $laterStaleDetail]",
			"Revocation data is missing for one or more POE(s). [C-660A98F1: $undatedStaleDetail]",
		)

		for (raw in listOf(messages, messages.reversed())) {
			sanitizer.sanitize(raw).annotatedSummaries.single().summary shouldBe LocalizableText.of(
				MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME, "1 certificate", "2026-07-23T02:36:55Z",
			)
		}
	}

	test("the stale POE summary falls back to generic advice when DSS reports no due time") {
		val raw = listOf("Revocation data is missing for one or more POE(s). [C-660A98F1: $undatedStaleDetail]")
		val result = sanitizer.sanitize(raw)
		result.categories shouldBe setOf(WarningCategory.REVOCATION_POE_STALE)
		result.summaries[0] shouldContain "once newer revocation data is published"
		result.summaries[0] shouldNotContain "guarantees"
	}

	test("a recognized warning is a translatable Keyed summary carrying the count phrase as its argument") {
		val raw = listOf("Revocation data is missing for one or more certificate(s). [C-AAAA1111: $absentDetail]")
		val keyed = sanitizer.sanitize(raw).annotatedSummaries[0].summary
			.shouldBeInstanceOf<LocalizableText.Keyed>()
		keyed.key shouldBe MessageKey.WARNING_REVOCATION_NOT_FOUND
		keyed.args shouldContainExactly listOf("1 certificate")
	}

	test("a dated stale-POE warning is Keyed with the by-time key and the due time as its second argument") {
		val raw = listOf("Revocation data is missing for one or more POE(s). [C-660A98F1: $staleDetail]")
		val keyed = sanitizer.sanitize(raw).annotatedSummaries[0].summary
			.shouldBeInstanceOf<LocalizableText.Keyed>()
		keyed.key shouldBe MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME
		keyed.args shouldContainExactly listOf("1 certificate", "2026-07-16T02:36:55Z")
	}

	test("an undated stale-POE warning is Keyed with the generic key and only the count phrase") {
		val raw = listOf("Revocation data is missing for one or more POE(s). [C-660A98F1: $undatedStaleDetail]")
		val keyed = sanitizer.sanitize(raw).annotatedSummaries[0].summary
			.shouldBeInstanceOf<LocalizableText.Keyed>()
		keyed.key shouldBe MessageKey.WARNING_REVOCATION_POE_STALE_GENERIC
		keyed.args shouldContainExactly listOf("1 certificate")
	}

	test("an unmatched DSS message is kept as a verbatim Literal") {
		val summary = sanitizer.sanitize(listOf("Some completely unknown DSS message")).annotatedSummaries[0].summary
		summary.shouldBeInstanceOf<LocalizableText.Literal>().value shouldBe "Some completely unknown DSS message"
	}

	test("POE warning with no revocation data at all is REVOCATION_POE_MISSING") {
		val raw = listOf(
			"Revocation data is missing for one or more POE(s). [C-AAAA1111: $absentDetail]"
		)
		val result = sanitizer.sanitize(raw)
		result.categories shouldBe setOf(WarningCategory.REVOCATION_POE_MISSING)
		result.summaries[0] shouldContain "proof-of-existence is missing"
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("C-AAAA1111")
	}

	test("a POE warning mixing absent and stale revocation data reports each certificate under its own category") {
		val raw = listOf(
			"Revocation data is missing for one or more POE(s). " +
					"[C-AAAA1111: $absentDetail; C-BBBB2222: $staleDetail]"
		)
		val result = sanitizer.sanitize(raw)
		keyedIds(result) shouldContainExactly listOf(
			MessageKey.WARNING_REVOCATION_POE_MISSING to listOf("C-AAAA1111"),
			MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME to listOf("C-BBBB2222"),
		)
		result.hasRevocationWarnings shouldBe true
	}

	test("the missing-revocation-data status keeps its own category") {
		val raw = listOf(
			"Revocation data is missing for one or more certificate(s). [C-AAAA1111: $absentDetail]"
		)
		val result = sanitizer.sanitize(raw)
		result.categories shouldBe setOf(WarningCategory.REVOCATION_NOT_FOUND)
		result.summaries[0] shouldContain "CRL/OCSP"
	}

	test("FRESH_REVOCATION_MISSING pattern is matched") {
		val raw = listOf(
			"Fresh revocation data is missing for one or more certificate(s). [C-AAAA: $undatedStaleDetail]"
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "in the signing chain"
		result.summaries[0] shouldContain "does not cover the moment of signing"
	}

	test("TIMESTAMP_UNTRUSTED pattern is matched") {
		val raw = listOf(
			"POE extraction is skipped for untrusted timestamp : T-AAAA1111BBBB2222CCCC3333DDDD4444EEEE5555FFFF6666",
			"POE extraction is skipped for untrusted timestamp : T-1111222233334444555566667777888899990000AAAABBBB",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "2 timestamps"
		result.summaries[0] shouldContain "TSA"
	}

	test("CERTIFICATE_PARSE_ERROR groups different parse failures into one summary") {
		val raw = listOf(
			"Unable to load the alternative name. Reason : Invalid sequence length!",
			"Unable to parse the certificatePolicies extension 'BIHOMIHLMIHIBgAwgcMw...' : Unable to retrieve the ASN1Sequence",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "malformed extensions"
		result.summaries[0] shouldNotContain "BIHOMIHLMIHIBgAwgcMw"
	}

	test("duplicate raw messages in the same category are counted once per unique ID") {
		val raw = listOf(
			"No revocation found for the certificate C-AAAA",
			"No revocation found for the certificate C-AAAA",
			"No revocation found for the certificate C-BBBB",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "2 certificates"
	}

	test("unmatched messages pass through verbatim after categorized summaries") {
		val raw = listOf(
			"No revocation found for the certificate C-AAAA",
			"Some completely unknown DSS message",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 2
		result.summaries[0] shouldContain "CRL/OCSP"
		result.summaries[1] shouldBe "Some completely unknown DSS message"
	}

	test("mixed categories produce one summary per category in enum order") {
		val raw = listOf(
			"POE extraction is skipped for untrusted timestamp : T-FFFF",
			"No revocation found for the certificate C-AAAA",
			"Unable to load the alternative name. Reason : Invalid sequence length!",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 3
		result.summaries[0] shouldContain "CRL/OCSP"
		result.summaries[1] shouldContain "TSA"
		result.summaries[2] shouldContain "malformed extensions"
	}

	test("classify returns null for unknown messages") {
		sanitizer.classify("Totally unknown message") shouldBe null
	}

	test("classify returns correct category for known patterns") {
		sanitizer.classify(
			"No revocation found for the certificate C-AAAA"
		)?.first shouldBe WarningCategory.REVOCATION_NOT_FOUND

		sanitizer.classify(
			"POE extraction is skipped for untrusted timestamp : T-BBBB"
		)?.first shouldBe WarningCategory.TIMESTAMP_UNTRUSTED

		sanitizer.classify(
			"Unable to parse the certificatePolicies extension 'blob'"
		)?.first shouldBe WarningCategory.CERTIFICATE_PARSE_ERROR
	}

	test("full certificate IDs are preserved in affectedIds") {
		val longId = "C-" + "A".repeat(64)
		val raw = listOf("No revocation found for the certificate $longId")
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "1 certificate"
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf(longId)
	}

	test("CollectingStatusAlert compound message with untrusted chain is matched") {
		val raw = listOf(
			"Revocation data is missing for one or more certificate(s). " +
					"[C-AAAA: Revocation data is skipped for untrusted certificate chain!; " +
					"C-BBBB: Revocation data is skipped for untrusted certificate chain!]"
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "chain ends at no trusted certificate"
	}

	test("a missing-revocation status naming missing data beside an untrusted chain reports both, in either order") {
		listOf(
			"[C-AAAA1111: $absentDetail; C-BBBB2222: $untrustedChainDetail]",
			"[C-BBBB2222: $untrustedChainDetail; C-AAAA1111: $absentDetail]",
		).forEach { entries ->
			val result = sanitizer.sanitize(listOf("Revocation data is missing for one or more certificate(s). $entries"))
			keyedIds(result) shouldContainExactly listOf(
				MessageKey.WARNING_REVOCATION_NOT_FOUND to listOf("C-AAAA1111"),
				MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN to listOf("C-BBBB2222"),
			)
			result.summaries[0] shouldContain "1 certificate"
			result.longTermMaterialMissing shouldBe true
		}
	}

	test("a compound status with a blank base message is split by object too, brackets in its details included") {
		val result = sanitizer.sanitize(listOf("[C-AAAA1111: $staleDetail; C-BBBB2222: $untrustedChainDetail]"))
		keyedIds(result) shouldContainExactly listOf(
			MessageKey.WARNING_REVOCATION_NOT_FOUND to listOf("C-AAAA1111"),
			MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN to listOf("C-BBBB2222"),
		)
	}

	test("an object of a compound status that no pattern matches is kept with the status's base message") {
		val raw = listOf(
			"Some unknown status. [C-AAAA1111: $absentDetail; C-BBBB2222: An unknown detail; it goes on]"
		)
		val result = sanitizer.sanitize(raw)
		result.categories shouldBe setOf(WarningCategory.REVOCATION_NOT_FOUND)
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("C-AAAA1111")
		result.summaries shouldHaveSize 2
		result.summaries[0] shouldContain "1 certificate"
		result.summaries[1] shouldBe "Some unknown status. [C-BBBB2222: An unknown detail; it goes on]"
		result.raw shouldContainExactly raw
	}

	test("a compound status none of whose objects match is kept whole, as one verbatim line") {
		val message = "Some unknown status. [C-AAAA1111: An unknown detail; C-BBBB2222: Another unknown detail]"
		val result = sanitizer.sanitize(listOf(message))
		result.categories.shouldBeEmpty()
		result.summaries shouldContainExactly listOf(message)
	}

	test("an untrusted chain is reported as such whichever revocation status names it") {
		listOf(
			"Revocation data is missing for one or more certificate(s).",
			"Revocation data is missing for one or more POE(s).",
			"Fresh revocation data is missing for one or more certificate(s).",
			"Error on signature augmentation : Fresh revocation data is missing for one or more certificate(s).",
		).forEach { base ->
			val result = sanitizer.sanitize(listOf("$base [C-AAAA1111: $untrustedChainDetail]"))
			keyedIds(result) shouldContainExactly listOf(
				MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN to listOf("C-AAAA1111"),
			)
			result.longTermMaterialMissing shouldBe false
			result.revocationNotRefreshed shouldBe false
		}
	}

	test("a fresh-revocation status for a certificate with no revocation data at all reports it as not found") {
		val result = sanitizer.sanitize(
			listOf("Fresh revocation data is missing for one or more certificate(s). [C-AAAA1111: $absentDetail]")
		)
		keyedIds(result) shouldContainExactly listOf(MessageKey.WARNING_REVOCATION_NOT_FOUND to listOf("C-AAAA1111"))
		result.longTermMaterialMissing shouldBe true
		result.revocationNotRefreshed shouldBe false
	}

	test("each detail of a fresh-revocation status lands in its own category") {
		val result = sanitizer.sanitize(
			listOf(
				"Fresh revocation data is missing for one or more certificate(s). " +
						"[C-AAAA1111: $staleDetail; C-BBBB2222: $untrustedChainDetail; C-CCCC3333: $absentDetail]"
			)
		)
		keyedIds(result) shouldContainExactly listOf(
			MessageKey.WARNING_REVOCATION_NOT_FOUND to listOf("C-CCCC3333"),
			MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN to listOf("C-BBBB2222"),
			MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME to listOf("C-AAAA1111"),
		)
		result.revocationNotRefreshed shouldBe true
	}

	test("each detail of a proof-of-existence status lands in its own category") {
		val result = sanitizer.sanitize(
			listOf(
				"Revocation data is missing for one or more POE(s). " +
						"[C-AAAA1111: $staleDetail; C-BBBB2222: $untrustedChainDetail; C-CCCC3333: $absentDetail]"
			)
		)
		keyedIds(result) shouldContainExactly listOf(
			MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN to listOf("C-BBBB2222"),
			MessageKey.WARNING_REVOCATION_POE_MISSING to listOf("C-CCCC3333"),
			MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME to listOf("C-AAAA1111"),
		)
	}

	test("a proof-of-existence detail DSS 6.5.2 does not produce is kept as DSS words it, not reported as stale") {
		val unknownEntry = "Revocation data is missing for one or more POE(s). [C-BBBB2222: Revocation data is pending!]"
		val result = sanitizer.sanitize(
			listOf(
				"Revocation data is missing for one or more POE(s). " +
						"[C-AAAA1111: $staleDetail; C-BBBB2222: Revocation data is pending!]"
			)
		)
		result.categories shouldBe setOf(WarningCategory.REVOCATION_POE_STALE)
		result.annotatedSummaries shouldHaveSize 2
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("C-AAAA1111")
		result.annotatedSummaries[1].summary.shouldBeInstanceOf<LocalizableText.Literal>().value shouldBe unknownEntry
	}

	test("a proof-of-existence detail that shares only the start of the stale one is not reported as stale") {
		val result = sanitizer.sanitize(
			listOf("Revocation data is missing for one or more POE(s). [C-CCCC3333: No revocation data found for the timestamp!]")
		)
		result.categories shouldBe setOf(WarningCategory.REVOCATION_NOT_FOUND)
		result.annotatedSummaries.single().affectedIds shouldContainExactly listOf("C-CCCC3333")
	}

	test("OCSP DSS Exception is classified as REVOCATION_NOT_FOUND") {
		val raw = listOf(
			"OCSP DSS Exception: Unable to retrieve OCSP response for certificate " +
					"with Id 'C-398F2F45F30C8052B4803A91EA4A37EB4361B67EB378FE75BDC462B3542D5A97' " +
					"from URL 'http://ocsp.cesnet-ca.cz/'. Reason : unknown tag 28 encountered"
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "CRL/OCSP"
		result.summaries[0] shouldContain "1 certificate"
	}
	
	test("Unable to retrieve OCSP response without prefix is classified as REVOCATION_NOT_FOUND") {
		sanitizer.classify(
			"Unable to retrieve OCSP response for certificate with Id 'C-ABCD1234' from URL 'http://example.com/'"
		)?.first shouldBe WarningCategory.REVOCATION_NOT_FOUND
	}
	
	test("a CRL that could not be retrieved, as DSS 6.5.2 words it, is classified as REVOCATION_NOT_FOUND") {
		sanitizer.classify(
			"CRL DSS Exception: Unable to retrieve CRL for certificate with Id 'C-4F2A9C' " +
					"from URL 'http://crl.example.com/ca.crl'. Reason : Read timed out"
		) shouldBe (WarningCategory.REVOCATION_NOT_FOUND to setOf("C-4F2A9C"))
	}

	test("a failed attempt at one of a certificate's CRL addresses, which names no certificate, is left unclassified") {
		sanitizer.classify(
			"Unable to retrieve CRL with URL 'http://crl.example.com/ca.crl' : Read timed out"
		).shouldBeNull()
	}

	test("a CRL that could not be retrieved means long-term material is missing, and is hidden when its category is suppressed") {
		val raw = listOf(
			"CRL DSS Exception: Unable to retrieve CRL for certificate with Id 'C-4F2A9C' " +
					"from URL 'http://crl.example.com/ca.crl'. Reason : Read timed out"
		)

		sanitizer.sanitize(raw).longTermMaterialMissing shouldBe true

		val signing = sanitizer.sanitize(raw, suppressedCategories = setOf(WarningCategory.REVOCATION_NOT_FOUND))
		signing.summaries.shouldBeEmpty()
		signing.categories shouldBe setOf(WarningCategory.REVOCATION_NOT_FOUND)
		signing.longTermMaterialMissing shouldBe false
	}

	test("a failed CRL and a failed OCSP retrieval group into one summary") {
		val raw = listOf(
			"CRL DSS Exception: Unable to retrieve CRL for certificate with Id 'C-AAAA1111' " +
					"from URL 'http://crl.example.com/ca.crl'. Reason : Read timed out",
			"OCSP DSS Exception: Unable to retrieve OCSP response for certificate with Id 'C-BBBB2222' " +
					"from URL 'http://ocsp.example.com/'. Reason : Connection refused",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "2 certificates"
		result.summaries[0] shouldContain "CRL/OCSP"
	}
	
	test("what a message says of a certificate the document holds revocation data for is left out, and stays raw") {
		val raw = listOf(
			"No revocation found for the certificate C-AAAA1111",
			"OCSP DSS Exception: Unable to retrieve OCSP response for certificate with Id 'C-AAAA1111' " +
					"from URL 'http://ocsp.example.com/'. Reason : Connection refused",
			"Revocation data is missing for one or more POE(s). " +
					"[C-AAAA1111: No revocation data found for certificate!]",
		)

		val result = sanitizer.sanitize(raw, embeddedFor = setOf("C-AAAA1111"))

		result.summaries.shouldBeEmpty()
		result.categories.shouldBeEmpty()
		result.longTermMaterialMissing shouldBe false
		result.raw shouldBe raw
	}

	context("a download that failed for a certificate the document holds revocation data for") {
		val failedOcsp = "OCSP DSS Exception: Unable to retrieve OCSP response for certificate with Id 'C-AAAA1111' " +
				"from URL 'http://ocsp.example.com/'. Reason : Connection refused"
		val failedCrl = "CRL DSS Exception: Unable to retrieve CRL for certificate with Id 'C-AAAA1111' " +
				"from URL 'http://crl.example.com/ca.crl'. Reason : Read timed out"
		val calledOld = "Fresh revocation data is missing for one or more certificate(s). " +
				"[C-AAAA1111: $undatedStaleDetail]"

		mapOf("OCSP" to failedOcsp, "CRL" to failedCrl).forEach { (kind, failure) ->
			test("counts when that data is old and the run obtained none, whatever DSS says of its age ($kind)") {
				val result = sanitizer.sanitize(
					listOf(failure), embeddedFor = setOf("C-AAAA1111"), staleFor = setOf("C-AAAA1111"),
				)

				result.annotatedSummaries.single().affectedIds shouldBe listOf("C-AAAA1111")
				result.longTermMaterialMissing shouldBe true
			}

			test("is left out when that data is old but the run obtained some ($kind)") {
				val result = sanitizer.sanitize(
					listOf(failure),
					embeddedFor = setOf("C-AAAA1111"), staleFor = setOf("C-AAAA1111"), obtainedFor = { it },
				)

				result.categories.shouldBeEmpty()
				result.longTermMaterialMissing shouldBe false
			}

			test("is left out when that data is not old, without asking what the run obtained ($kind)") {
				val result = sanitizer.sanitize(
					listOf(failure, calledOld),
					embeddedFor = setOf("C-AAAA1111"), obtainedFor = { error("asked for $it") },
				)

				result.categories shouldBe setOf(WarningCategory.FRESH_REVOCATION_MISSING)
				result.longTermMaterialMissing shouldBe false
			}
		}

		test("counts for the certificate of several alone whose data is old and that the run obtained none for") {
			val raw = listOf("C-AAAA1111", "C-BBBB2222", "C-CCCC3333", "C-DDDD4444").map { id ->
				failedCrl.replace("C-AAAA1111", id)
			}
			val asked = mutableListOf<Set<String>>()

			val result = sanitizer.sanitize(
				raw,
				embeddedFor = setOf("C-AAAA1111", "C-BBBB2222", "C-CCCC3333", "C-EEEE5555"),
				staleFor = setOf("C-AAAA1111", "C-BBBB2222", "C-DDDD4444", "C-EEEE5555"),
				obtainedFor = { certificates -> setOf("C-BBBB2222").also { asked += certificates } },
			)

			asked shouldBe listOf(setOf("C-AAAA1111", "C-BBBB2222"))
			result.annotatedSummaries.single().affectedIds shouldBe listOf("C-AAAA1111", "C-DDDD4444")
		}

		test("does not bring back that none was found for it") {
			val raw = listOf("No revocation found for the certificate C-AAAA1111", calledOld)

			val result = sanitizer.sanitize(
				raw, embeddedFor = setOf("C-AAAA1111"), staleFor = setOf("C-AAAA1111"),
			)

			result.categories shouldBe setOf(WarningCategory.FRESH_REVOCATION_MISSING)
			result.longTermMaterialMissing shouldBe false
		}
	}

	test("a certificate the document holds no revocation data for still counts beside one it holds some for") {
		val raw = listOf(
			"No revocation found for the certificate C-AAAA1111",
			"Revocation data is missing for one or more certificate(s). " +
					"[C-AAAA1111: No revocation data found for certificate!; " +
					"C-BBBB2222: No revocation data found for certificate!]",
		)

		val result = sanitizer.sanitize(raw, embeddedFor = setOf("C-AAAA1111"))

		result.annotatedSummaries.single().affectedIds shouldBe listOf("C-BBBB2222")
		result.longTermMaterialMissing shouldBe true
	}

	test("a message that names no certificate counts whatever revocation data the document holds") {
		val result = sanitizer.sanitize(listOf("No revocation data found"), embeddedFor = setOf("C-AAAA1111"))

		result.longTermMaterialMissing shouldBe true
	}

	test("revocation data the document holds takes back nothing but that none was found") {
		val raw = listOf(
			"Fresh revocation data is missing for one or more certificate(s). [C-AAAA1111: No revocation data " +
					"found after the best signature time [2026-12-24T19:53:23Z]!]",
			"The certificate 'C-AAAA1111' is not known to be not revoked!",
		)

		val result = sanitizer.sanitize(raw, embeddedFor = setOf("C-AAAA1111"))

		result.categories shouldBe
				setOf(WarningCategory.FRESH_REVOCATION_MISSING, WarningCategory.REVOCATION_STATUS_UNKNOWN)
	}

	context("a certificate of which DSS says that it is not known not to be revoked") {
		val unknown = listOf(
			"The certificate 'C-AAAA1111' is not known to be not revoked!",
			"The certificate 'C-AAAA1111' does not contain a valid revocation data information!",
		)

		test("does not count when all the data in the finished document says that it is not revoked") {
			val result = sanitizer.sanitize(unknown, notRevoked = setOf("C-AAAA1111"))

			result.summaries.shouldBeEmpty()
			result.categories.shouldBeEmpty()
			result.longTermMaterialMissing shouldBe false
			result.raw shouldBe unknown
		}

		test("counts beside one that the data in the document clears") {
			val raw = unknown + unknown.map { it.replace("C-AAAA1111", "C-BBBB2222") }

			val result = sanitizer.sanitize(raw, notRevoked = setOf("C-AAAA1111"))

			result.annotatedSummaries.single().affectedIds shouldBe listOf("C-BBBB2222")
			result.longTermMaterialMissing shouldBe true
		}

		test("is all that such data clears") {
			val raw = listOf(
				"Fresh revocation data is missing for one or more certificate(s). [C-AAAA1111: No revocation data " +
						"found after the best signature time [2026-12-24T19:53:23Z]!]",
				"No revocation found for the certificate C-AAAA1111",
			)

			val result = sanitizer.sanitize(raw, notRevoked = setOf("C-AAAA1111"))

			result.categories shouldBe
					setOf(WarningCategory.FRESH_REVOCATION_MISSING, WarningCategory.REVOCATION_NOT_FOUND)
		}
	}

	test("OCSP and standard revocation messages group into one summary") {
		val raw = listOf(
			"OCSP DSS Exception: Unable to retrieve OCSP response for certificate " +
					"with Id 'C-AAAA1111' from URL 'http://ocsp.example.com/'.",
			"No revocation found for the certificate C-BBBB2222",
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "2 certificates"
		result.summaries[0] shouldContain "CRL/OCSP"
	}
	
	test("TSP_FAILURE pattern matches PKIFailureInfo warning") {
		val raw = listOf(
			"TSP Failure info: PKIFailureInfo: 0x4"
		)
		val result = sanitizer.sanitize(raw)
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "timestamp server"
	}
	
	test("TSP_FAILURE classify returns correct category") {
		sanitizer.classify(
			"TSP Failure info: PKIFailureInfo: 0x4"
		)?.first shouldBe WarningCategory.TSP_FAILURE
		
		sanitizer.classify(
			"No timestamp token has been retrieved (TSP Status : ...)"
		)?.first shouldBe WarningCategory.TSP_FAILURE
	}
	
	test("FRESH_REVOCATION_MISSING is not revocation-related") {
		WarningCategory.FRESH_REVOCATION_MISSING.isRevocationRelated shouldBe false
	}
	
	test("sanitize with only FRESH_REVOCATION_MISSING has hasRevocationWarnings false") {
		val raw = listOf(
			"Fresh revocation data is missing for one or more certificate(s). [C-AAAA: $undatedStaleDetail]"
		)
		val result = sanitizer.sanitize(raw)
		result.hasRevocationWarnings shouldBe false
		result.summaries shouldHaveSize 1
		result.summaries[0] shouldContain "in the signing chain"
	}
	
	test("REVOCATION_NOT_FOUND is not revocation-related") {
		WarningCategory.REVOCATION_NOT_FOUND.isRevocationRelated shouldBe false
	}

	test("classify recognises revocation rejected for postdating the certificate") {
		sanitizer.classify(
			"The revocation 'R-1234ABCD' was not issued during the validity period of the certificate! " +
				"Certificate: C-ABCD1234"
		)?.first shouldBe WarningCategory.REVOCATION_AFTER_CERTIFICATE_EXPIRY
	}

	test("revocation-after-expiry summarises with its own key and the affected certificate") {
		val raw = listOf(
			"The revocation 'R-1234ABCD' was not issued during the validity period of the certificate! " +
				"Certificate: C-ABCD1234"
		)
		val result = sanitizer.sanitize(raw)
		val keyed = result.annotatedSummaries[0].summary.shouldBeInstanceOf<LocalizableText.Keyed>()
		keyed.key shouldBe MessageKey.WARNING_REVOCATION_AFTER_CERTIFICATE_EXPIRY
		keyed.args shouldContainExactly listOf("1 certificate")
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("C-ABCD1234")
	}

	test("classify recognises a certificate that names no revocation access point") {
		sanitizer.classify(accessPointMissing) shouldBe
			(WarningCategory.REVOCATION_ACCESS_POINT_MISSING to setOf("C-ABCD1234"))
	}

	test("a missing revocation access point summarises with its own key and the affected certificate") {
		val result = sanitizer.sanitize(listOf(accessPointMissing))
		val keyed = result.annotatedSummaries[0].summary.shouldBeInstanceOf<LocalizableText.Keyed>()
		keyed.key shouldBe MessageKey.WARNING_REVOCATION_ACCESS_POINT_MISSING
		keyed.args shouldContainExactly listOf("1 certificate")
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("C-ABCD1234")
	}

	test("a missing revocation access point is reported without blocking long-term material or prompting") {
		val result = sanitizer.sanitize(listOf(accessPointMissing), suppressedCategories = signingSuppressed)
		result.annotatedSummaries shouldHaveSize 1
		result.longTermMaterialMissing shouldBe false
		result.hasRevocationWarnings shouldBe false
	}

	test("a finding the caller established is summarised like the DSS message it stands for") {
		val result = sanitizer.sanitize(
			emptyList(),
			findings = mapOf(WarningCategory.REVOCATION_AFTER_CERTIFICATE_EXPIRY to setOf("C-ABCD1234")),
		)
		val keyed = result.annotatedSummaries.single().summary.shouldBeInstanceOf<LocalizableText.Keyed>()
		keyed.key shouldBe MessageKey.WARNING_REVOCATION_AFTER_CERTIFICATE_EXPIRY
		result.annotatedSummaries.single().affectedIds shouldContainExactly listOf("C-ABCD1234")
		result.longTermMaterialMissing shouldBe true
		result.raw.shouldBeEmpty()
	}

	test("a finding merges with the DSS message for the same category into one summary") {
		val result = sanitizer.sanitize(
			listOf(afterExpiry),
			findings = mapOf(WarningCategory.REVOCATION_AFTER_CERTIFICATE_EXPIRY to setOf("C-ABCD1234", "C-EEEE5678")),
		)
		result.annotatedSummaries.single().affectedIds shouldContainExactly listOf("C-ABCD1234", "C-EEEE5678")
		result.raw shouldContainExactly listOf(afterExpiry)
	}

	test("categories that leave the output below its target level block long-term material") {
		WarningCategory.REVOCATION_NOT_FOUND.blocksLongTermMaterial shouldBe true
		WarningCategory.REVOCATION_AFTER_CERTIFICATE_EXPIRY.blocksLongTermMaterial shouldBe true
		WarningCategory.REVOCATION_STATUS_UNKNOWN.blocksLongTermMaterial shouldBe true
		WarningCategory.REVOCATION_POE_MISSING.blocksLongTermMaterial shouldBe true
	}

	test("data that was embedded but does not yet cover its time does not block long-term material") {
		WarningCategory.REVOCATION_POE_STALE.blocksLongTermMaterial shouldBe false
		WarningCategory.FRESH_REVOCATION_MISSING.blocksLongTermMaterial shouldBe false
		WarningCategory.TSP_FAILURE.blocksLongTermMaterial shouldBe false
	}

	test("a certificate that names no revocation access point explains a cause and blocks nothing itself") {
		WarningCategory.REVOCATION_ACCESS_POINT_MISSING.blocksLongTermMaterial shouldBe false
		WarningCategory.REVOCATION_ACCESS_POINT_MISSING.isRevocationRelated shouldBe false
	}

	test("sanitize reports longTermMaterialMissing for revocation that postdates the certificate") {
		val raw = listOf(
			"The revocation 'R-1234ABCD' was not issued during the validity period of the certificate! " +
				"Certificate: C-ABCD1234"
		)
		sanitizer.sanitize(raw).longTermMaterialMissing shouldBe true
	}

	test("sanitize reports longTermMaterialMissing when revocation could not be retrieved") {
		val raw = listOf("Revocation data is missing for one or more certificate(s). [C-ABCD1234: detail]")
		sanitizer.sanitize(raw).longTermMaterialMissing shouldBe true
	}

	test("sanitize does not report longTermMaterialMissing for stale-but-present revocation data") {
		val raw = listOf(
			"Fresh revocation data is missing for one or more certificate(s). [C-AAAA: $undatedStaleDetail]"
		)
		sanitizer.sanitize(raw).longTermMaterialMissing shouldBe false
	}

	test("sanitize reports revocationNotRefreshed for stale-but-present revocation data") {
		val raw = listOf(
			"Fresh revocation data is missing for one or more certificate(s). [C-AAAA: $undatedStaleDetail]"
		)
		val result = sanitizer.sanitize(raw)
		result.revocationNotRefreshed shouldBe true
		result.longTermMaterialMissing shouldBe false
	}

	test("sanitize does not report revocationNotRefreshed when revocation could not be retrieved at all") {
		val raw = listOf("Revocation data is missing for one or more certificate(s). [C-ABCD1234: detail]")
		sanitizer.sanitize(raw).revocationNotRefreshed shouldBe false
	}

	test("a suppressed FRESH_REVOCATION_MISSING does not report revocationNotRefreshed") {
		val raw = listOf(
			"Fresh revocation data is missing for one or more certificate(s). [C-AAAA: $undatedStaleDetail]"
		)
		val result = sanitizer.sanitize(
			raw,
			suppressedCategories = setOf(WarningCategory.FRESH_REVOCATION_MISSING),
		)
		result.revocationNotRefreshed shouldBe false
	}

	test("a suppressed category does not report longTermMaterialMissing") {
		val raw = listOf("Revocation data is missing for one or more certificate(s). [C-ABCD1234: detail]")
		val result = sanitizer.sanitize(
			raw,
			suppressedCategories = setOf(WarningCategory.REVOCATION_NOT_FOUND),
		)
		result.longTermMaterialMissing shouldBe false
	}
	
	test("REVOCATION_STATUS_UNKNOWN is revocation-related") {
		WarningCategory.REVOCATION_STATUS_UNKNOWN.isRevocationRelated shouldBe true
	}
	
	test("sanitize with only REVOCATION_NOT_FOUND has hasRevocationWarnings false") {
		val raw = listOf("No revocation found for the certificate C-ABCD1234")
		val result = sanitizer.sanitize(raw)
		result.hasRevocationWarnings shouldBe false
	}
	
	test("annotatedSummaries carry sorted affectedIds for grouped category") {
		val raw = listOf(
			"No revocation found for the certificate C-BBBB",
			"No revocation found for the certificate C-AAAA",
		)
		val result = sanitizer.sanitize(raw)
		result.annotatedSummaries shouldHaveSize 1
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("C-AAAA", "C-BBBB")
		result.annotatedSummaries[0].summary.english() shouldContain "2 certificates"
	}
	
	test("annotatedSummaries for unmatched messages have empty affectedIds") {
		val raw = listOf("Some completely unknown DSS message")
		val result = sanitizer.sanitize(raw)
		result.annotatedSummaries shouldHaveSize 1
		result.annotatedSummaries[0].affectedIds.shouldBeEmpty()
		result.annotatedSummaries[0].summary.english() shouldBe "Some completely unknown DSS message"
	}
	
	test("annotatedSummaries carry timestamp IDs for TIMESTAMP_UNTRUSTED") {
		val raw = listOf(
			"POE extraction is skipped for untrusted timestamp : T-FFFF",
			"POE extraction is skipped for untrusted timestamp : T-AAAA",
		)
		val result = sanitizer.sanitize(raw)
		result.annotatedSummaries shouldHaveSize 1
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("T-AAAA", "T-FFFF")
	}
	
	test("affectedIds exclude placeholder entries for categories without extractable IDs") {
		val raw = listOf(
			"TSP Failure info: PKIFailureInfo: 0x4",
			"Unable to load the alternative name. Reason : Invalid sequence length!",
		)
		val result = sanitizer.sanitize(raw)
		result.annotatedSummaries shouldHaveSize 2
		result.annotatedSummaries[0].summary.english() shouldContain "malformed extensions"
		result.annotatedSummaries[0].affectedIds.shouldBeEmpty()
		result.annotatedSummaries[1].summary.english() shouldContain "timestamp server"
		result.annotatedSummaries[1].affectedIds.shouldBeEmpty()
	}

	test("every certificate of a compound message lands in affectedIds") {
		val raw = listOf(
			"Revocation data is missing for one or more certificate(s). " +
					"[C-AAAA: Revocation data is skipped for untrusted certificate chain!; " +
					"C-BBBB: Revocation data is skipped for untrusted certificate chain!]"
		)
		val result = sanitizer.sanitize(raw)
		result.annotatedSummaries shouldHaveSize 1
		result.annotatedSummaries[0].affectedIds shouldContainExactly listOf("C-AAAA", "C-BBBB")
		result.annotatedSummaries[0].summary.english() shouldContain "2 certificates"
	}
	
	test("certIdNames are propagated to annotatedSummaries idNames") {
		val raw = listOf(
			"No revocation found for the certificate C-AAAA",
			"No revocation found for the certificate C-BBBB",
		)
		val names = mapOf("C-AAAA" to "PostSignum Qualified CA 4", "C-BBBB" to "CESNET CA")
		val result = sanitizer.sanitize(raw, names)
		result.annotatedSummaries shouldHaveSize 1
		result.annotatedSummaries[0].idNames shouldBe mapOf(
			"C-AAAA" to "PostSignum Qualified CA 4",
			"C-BBBB" to "CESNET CA",
		)
	}
	
	test("idNames only include IDs present in affectedIds") {
		val raw = listOf("No revocation found for the certificate C-AAAA")
		val names = mapOf("C-AAAA" to "Known Cert", "C-ZZZZ" to "Other Cert")
		val result = sanitizer.sanitize(raw, names)
		result.annotatedSummaries shouldHaveSize 1
		result.annotatedSummaries[0].idNames shouldBe mapOf("C-AAAA" to "Known Cert")
	}
	
	test("idNames are empty when no certIdNames are provided") {
		val raw = listOf("No revocation found for the certificate C-AAAA")
		val result = sanitizer.sanitize(raw)
		result.annotatedSummaries shouldHaveSize 1
		result.annotatedSummaries[0].idNames shouldBe emptyMap()
	}
	
	test("suppressedCategories excludes matching categories from annotatedSummaries") {
		val raw = listOf(
			"No revocation found for the certificate C-AAAA",
			"Fresh revocation data is missing for one or more certificate(s). [C-BBBB: $undatedStaleDetail]",
			"Unable to load the alternative name",
		)
		val result = sanitizer.sanitize(
			raw,
			suppressedCategories = setOf(
				WarningCategory.REVOCATION_NOT_FOUND,
				WarningCategory.FRESH_REVOCATION_MISSING,
			),
		)
		result.annotatedSummaries shouldHaveSize 1
		result.annotatedSummaries[0].summary.english() shouldContain "malformed extensions"
	}
	
	test("suppressedCategories still records categories in the categories set") {
		val raw = listOf("No revocation found for the certificate C-AAAA")
		val result = sanitizer.sanitize(
			raw,
			suppressedCategories = setOf(WarningCategory.REVOCATION_NOT_FOUND),
		)
		result.annotatedSummaries.shouldBeEmpty()
		result.categories shouldBe setOf(WarningCategory.REVOCATION_NOT_FOUND)
		result.raw shouldHaveSize 1
	}
	
	test("suppressedCategories with empty set behaves like default") {
		val raw = listOf("No revocation found for the certificate C-AAAA")
		val result = sanitizer.sanitize(raw, suppressedCategories = emptySet())
		result.annotatedSummaries shouldHaveSize 1
		result.summaries[0] shouldContain "CRL/OCSP"
	}

	test("REVOCATION_POE_STALE is not revocation-related") {
		WarningCategory.REVOCATION_POE_STALE.isRevocationRelated shouldBe false
	}

	test("stale POE data is reported to the signer but raises no confirmation prompt") {
		val raw = listOf("Revocation data is missing for one or more POE(s). [C-660A98F1: $staleDetail]")
		val result = sanitizer.sanitize(raw, suppressedCategories = signingSuppressed)
		result.annotatedSummaries shouldHaveSize 1
		result.summaries[0] shouldContain "predates the signature timestamp"
		result.hasRevocationWarnings shouldBe false
	}

	test("genuinely absent POE revocation data is reported and raises the confirmation prompt") {
		val raw = listOf("Revocation data is missing for one or more POE(s). [C-AAAA1111: $absentDetail]")
		val result = sanitizer.sanitize(raw, suppressedCategories = signingSuppressed)
		result.annotatedSummaries shouldHaveSize 1
		result.summaries[0] shouldContain "proof-of-existence is missing"
		result.hasRevocationWarnings shouldBe true
	}

	test("a suppressed revocation category does not raise hasRevocationWarnings") {
		val raw = listOf("The certificate 'C-ABCD1234' is not known to be not revoked!")
		val result = sanitizer.sanitize(
			raw,
			suppressedCategories = setOf(WarningCategory.REVOCATION_STATUS_UNKNOWN),
		)
		result.annotatedSummaries.shouldBeEmpty()
		result.categories shouldBe setOf(WarningCategory.REVOCATION_STATUS_UNKNOWN)
		result.hasRevocationWarnings shouldBe false
	}

	test("revoked certificates are reported under their own category, with no prompt and no block") {
		val raw = listOf(
			"Error on signature creation : Revoked/Suspended certificate(s) detected. " +
				"[C-AAAA1111: Certificate is revoked/suspended!; C-BBBB2222: Certificate is revoked/suspended!]",
		)

		val result = sanitizer.sanitize(raw, suppressedCategories = signingSuppressed)

		keyedIds(result) shouldContainExactly listOf(
			MessageKey.WARNING_CERTIFICATE_REVOKED to listOf("C-AAAA1111", "C-BBBB2222"),
		)
		result.summaries.single() shouldContain "2 certificates"
		result.hasRevocationWarnings shouldBe false
		result.longTermMaterialMissing shouldBe false
		result.revocationNotRefreshed shouldBe false
	}

	test("a broken timestamp is reported under its own category, with no prompt and no block") {
		val raw = listOf(
			"Error on signature augmentation : Broken timestamp(s) detected. [T-AAAA1111: Signature is not intact!]",
		)

		val result = sanitizer.sanitize(raw)

		keyedIds(result) shouldContainExactly listOf(MessageKey.WARNING_TIMESTAMP_BROKEN to listOf("T-AAAA1111"))
		result.summaries.single() shouldContain "1 timestamp"
		result.hasRevocationWarnings shouldBe false
		result.longTermMaterialMissing shouldBe false
		result.revocationNotRefreshed shouldBe false
	}

	test("a revoked certificate is reported before every other category") {
		val raw = listOf(
			"No revocation found for the certificate C-CCCC3333",
			"Revocation data is missing for one or more POE(s). [C-DDDD4444: $absentDetail]",
			"Revoked/Suspended certificate(s) detected. [C-AAAA1111: Certificate is revoked/suspended!]",
		)

		val result = sanitizer.sanitize(raw)

		keyedIds(result).map { it.first } shouldContainExactly listOf(
			MessageKey.WARNING_CERTIFICATE_REVOKED,
			MessageKey.WARNING_REVOCATION_NOT_FOUND,
			MessageKey.WARNING_REVOCATION_POE_MISSING,
		)
	}

	test("a certificate whose issuer DSS did not find is named by its holder, once however often DSS says so") {
		val own = LocalizableText.of(MessageKey.SIGNING_ALGORITHM_EXPIRED, "RIPEMD160", "2014-08-01")
		val raw = listOf(
			"Issuer not found for certificate C-BBBB2222",
			"No revocation found for the certificate C-AAAA1111",
			"Issuer not found for certificate C-CCCC3333",
			"Issuer not found for certificate C-BBBB2222",
		)

		val result = sanitizer.sanitize(raw, mapOf("C-BBBB2222" to "Example Issuing CA"), ownWarnings = listOf(own))

		result.annotatedSummaries.drop(1) shouldContainExactly listOf(
			AnnotatedWarning(
				LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, "Example Issuing CA"),
				listOf("C-BBBB2222"),
				mapOf("C-BBBB2222" to "Example Issuing CA"),
			),
			AnnotatedWarning(
				LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, "C-CCCC3333"),
				listOf("C-CCCC3333"),
				mapOf("C-CCCC3333" to "C-CCCC3333"),
			),
			AnnotatedWarning(own),
		)
		result.summaries shouldContain "The certificate chain of \"Example Issuing CA\" is incomplete: " +
			"the certificate of its issuer was not found."
		result.raw.shouldContainExactly(listOf(own.english()) + raw)
	}

	test("a missing issuer is not reported beside an untrusted chain that names the same certificate, but told of") {
		val raw = listOf(
			"Issuer not found for certificate C-BBBB2222",
			"Revocation data is missing for one or more certificate(s). [C-BBBB2222: $untrustedChainDetail]",
		)

		val result =
			sanitizer.sanitize(raw, withoutIssuer = { mapOf("C-BBBB2222" to IssuerlessCertificate("Bob", true)) })

		keyedIds(result) shouldContainExactly
			listOf(MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN to listOf("C-BBBB2222"))
		result.withoutAuthority shouldBe mapOf("C-BBBB2222" to "Bob")
	}

	test("nobody is asked for the names of certificates without an issuer when there are none") {
		sanitizer.sanitize(
			listOf("No revocation found for the certificate C-AAAA1111"),
			withoutIssuer = { error("There is none to ask about.") },
		).withoutAuthority shouldBe emptyMap()
	}

	listOf(
		"Signature field with name 'Approval' does not contain a signature",
		"Signature field with name 'Two\nlines' does not contain a signature",
		"Cannot access the image metadata : Cannot read image metadata. MimeType or image name must be specified!. " +
			"Returns default info.",
		"No AIA certificates have been retrieved for a certificate with Id 'C-AAAA1111'",
	).forEach { line ->
		test("'${line.take(40)}', which nobody can do anything about, stays among the raw warnings") {
			val other = "Unable to retrieve AIA certificates with URL 'http://127.0.0.1/ca' : no answer"

			val result = sanitizer.sanitize(listOf(line, other))

			result.annotatedSummaries shouldContainExactly listOf(AnnotatedWarning(LocalizableText.Literal(other)))
			result.raw shouldContainExactly listOf(line, other)
		}
	}

	test("a sentence about skipped revocation checks holds whether or not an authority is trusted") {
		val summary = sanitizer
			.sanitize(listOf("External revocation check is skipped for untrusted certificate : C-AAAA1111"))
			.summaries.single()

		summary shouldBe "Revocation checks were skipped for 1 certificate whose chain ends at no trusted " +
			"certificate. Trust the certificate authority, directly or through a trusted list, to have them made."
	}

	test("of the certificates without an issuer, only those the caller names are reported") {
		val raw = listOf("C-AAAA1111", "C-BBBB2222").map { "Issuer not found for certificate $it" }

		val result = sanitizer.sanitize(raw, withoutIssuer = { mapOf("C-BBBB2222" to IssuerlessCertificate("Bob")) })

		result.annotatedSummaries.map { it.summary } shouldContainExactly
			listOf(LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, "Bob"))
		result.withoutAuthority shouldBe emptyMap()
	}

	test("a missing issuer is reported only for the certificates the summary is asked for") {
		val raw = listOf("C-AAAA1111", "C-BBBB2222").map { "Issuer not found for certificate $it" }

		val result = sanitizer.sanitize(raw, concerns = { it == "C-AAAA1111" })

		keyedIds(result) shouldContainExactly listOf(MessageKey.WARNING_ISSUER_NOT_FOUND to listOf("C-AAAA1111"))
	}

	test("a broken timestamp is reported after every revocation category and before the other timestamp ones") {
		val raw = listOf(
			"POE extraction is skipped for untrusted timestamp : T-FFFF",
			"Broken timestamp(s) detected. [T-AAAA1111: Signature is not intact!]",
			"Fresh revocation data is missing for one or more certificate(s). [C-BBBB2222: $staleDetail]",
		)

		val result = sanitizer.sanitize(raw)

		keyedIds(result) shouldContainExactly listOf(
			MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME to listOf("C-BBBB2222"),
			MessageKey.WARNING_TIMESTAMP_BROKEN to listOf("T-AAAA1111"),
			MessageKey.WARNING_TIMESTAMP_UNTRUSTED to listOf("T-FFFF"),
		)
	}
})

