package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_B
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

/**
 * Verifies which reason [withLevelShortfall] gives for a level that was not reached, and which of the warnings it
 * takes the place of: with a missing issuer, what the others say of the same certificates and nothing else.
 */
class LevelShortfallTest : FunSpec({

	/** The warning that the issuer of the certificate [id] of [holder] was not found. */
	fun issuerNotFound(id: String, holder: String) = AnnotatedWarning(
		LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, holder), listOf(id), mapOf(id to holder),
	)

	/** The warning that the chains of the certificates [ids] are untrusted, as the sanitizer gives it. */
	fun untrusted(vararg ids: String, names: Map<String, String> = emptyMap()) = AnnotatedWarning(
		DssWarningSanitizer.WarningCategory.REVOCATION_UNTRUSTED_CHAIN.toSummary(ids.toSet()), ids.toList(), names,
	)

	/** The message that the issuers of the certificates of [holders] are missing. */
	fun issuerMissing(holders: String) = LocalizableText.of(
		MessageKey.WARNING_LEVEL_ISSUER_MISSING, holders, PADES_BASELINE_T.name, PADES_BASELINE_LT.name,
	)

	val other = AnnotatedWarning(LocalizableText.Literal("Something else"), listOf("C-AAAA"))

	test("a missing issuer takes the place of what else is said of its certificate") {
		val warnings = SanitizedWarnings(
			listOf(untrusted("C-AAAA"), issuerNotFound("C-AAAA", "Alice"), other), listOf("raw"),
			withoutAuthority = mapOf("C-AAAA" to "Alice"),
		)

		val result = warnings.withLevelShortfall(PADES_BASELINE_T, PADES_BASELINE_LT)

		result.annotatedSummaries shouldContainExactly listOf(
			AnnotatedWarning(issuerMissing("Alice"), listOf("C-AAAA"), mapOf("C-AAAA" to "Alice")), other,
		)
		result.raw shouldContainExactly listOf(issuerMissing("Alice").english(), "raw")
	}

	test("the certificates with an issuer stay in the warnings about chains and issuers") {
		val warnings = SanitizedWarnings(
			listOf(
				untrusted("C-AAAA", "C-BBBB", "C-CCCC", names = mapOf("C-AAAA" to "Alice", "C-CCCC" to "Carol")),
				issuerNotFound("C-DDDD", "Some CA"),
			),
			emptyList(),
			withoutAuthority = mapOf("C-AAAA" to "Alice"),
		)

		warnings.withLevelShortfall(PADES_BASELINE_T, PADES_BASELINE_LT).annotatedSummaries.drop(1) shouldContainExactly
			listOf(
				untrusted("C-BBBB", "C-CCCC", names = mapOf("C-CCCC" to "Carol")), issuerNotFound("C-DDDD", "Some CA"),
			)
	}

	test("several certificates without an issuer are named in one message, each holder once") {
		val warnings = SanitizedWarnings(
			emptyList(), emptyList(),
			withoutAuthority = mapOf("C-CCCC" to "Carol", "C-AAAA" to "Alice", "C-BBBB" to "Carol"),
		)

		val shortfall = warnings.withLevelShortfall(PADES_BASELINE_T, PADES_BASELINE_LT).annotatedSummaries.single()

		shortfall.summary shouldBe issuerMissing("Carol, Alice")
		shortfall.affectedIds shouldContainExactly listOf("C-AAAA", "C-BBBB", "C-CCCC")
	}

	test("an untrusted chain is the reason when every certificate has its issuer, and its warning goes") {
		val warnings =
			SanitizedWarnings(listOf(untrusted("C-AAAA"), issuerNotFound("C-BBBB", "Some CA"), other), emptyList())

		val result = warnings.withLevelShortfall(PADES_BASELINE_T, PADES_BASELINE_LT).annotatedSummaries

		(result.first().summary as LocalizableText.Keyed).key shouldBe MessageKey.WARNING_LEVEL_CHAIN_UNTRUSTED
		result.first().affectedIds shouldContainExactly listOf("C-AAAA")
		result.drop(1) shouldContainExactly listOf(issuerNotFound("C-BBBB", "Some CA"), other)
	}

	test("a level that is short of a timestamp, or not known, has nothing to do with an issuer") {
		val warnings = SanitizedWarnings(
			listOf(untrusted("C-AAAA"), issuerNotFound("C-AAAA", "Alice")), emptyList(),
			withoutAuthority = mapOf("C-AAAA" to "Alice"),
		)

		listOf(
			PADES_BASELINE_B to MessageKey.WARNING_LEVEL_TIMESTAMP_MISSING,
			PADES_BASELINE_LT to MessageKey.WARNING_LEVEL_TIMESTAMP_MISSING,
			null to MessageKey.WARNING_LEVEL_UNCONFIRMED,
		).forEach { (reached, key) ->
			val result = warnings.withLevelShortfall(reached, PADES_BASELINE_LTA).annotatedSummaries

			(result.first().summary as LocalizableText.Keyed).key shouldBe key
			result.drop(1) shouldContainExactly warnings.annotatedSummaries
		}
	}
})
