package cz.pizavo.omnisign.domain.model.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies that [literalRenewalGlob] puts each character a renewal glob reads as a wildcard in a class of its own and
 * leaves every other character as it is, that [firstRenewalGlobWildcard] passes over those classes to the first
 * other wildcard, and that [renewalGlobLiteralPath] reads them back as the characters they stand for.
 */
class RenewalGlobLiteralsTest : FunSpec({

	test("puts each wildcard character of a path in a class of its own and leaves the rest as it is") {
		literalRenewalGlob("C:/Docs/Faktura [2024-01] {draft}.pdf") shouldBe "C:/Docs/Faktura [[]2024-01] [{]draft}.pdf"
		literalRenewalGlob("/srv/a*b?c.pdf") shouldBe "/srv/a[*]b[?]c.pdf"
		literalRenewalGlob("C:\\Docs\\report (1), final.pdf") shouldBe "C:\\Docs\\report (1), final.pdf"
	}

	test("finds no wildcard in a path written as a glob, and the first wildcard after such a path") {
		firstRenewalGlobWildcard(literalRenewalGlob("/srv/[*?{x}].pdf")) shouldBe -1
		firstRenewalGlobWildcard("/srv/report.pdf") shouldBe -1
		firstRenewalGlobWildcard("/srv/[[]2026]/**/*.pdf") shouldBe 14
		firstRenewalGlobWildcard("/srv/report-[12].pdf") shouldBe 12
		firstRenewalGlobWildcard("/srv/[[]*.pdf") shouldBe 8
	}

	test("reads a class of more than one character, of another character, or one left open, as a wildcard") {
		firstRenewalGlobWildcard("/srv/[[a].pdf") shouldBe 5
		firstRenewalGlobWildcard("/srv/a[") shouldBe 6
		firstRenewalGlobWildcard("/srv/a[[") shouldBe 6
		firstRenewalGlobWildcard("/srv/a[[]") shouldBe -1
		firstRenewalGlobWildcard("/srv/report[1].pdf") shouldBe 11
	}

	test("reads the classes back as the characters they stand for") {
		val path = "/srv/Contracts [2026] {x}/a*b?[[].pdf"
		renewalGlobLiteralPath(literalRenewalGlob(path)) shouldBe path
		renewalGlobLiteralPath("/srv/[[]2026]/") shouldBe "/srv/[2026]/"
		renewalGlobLiteralPath("/srv/report.pdf") shouldBe "/srv/report.pdf"
		renewalGlobLiteralPath("/srv/report[1].pdf") shouldBe "/srv/report[1].pdf"
	}
})
