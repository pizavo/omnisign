package cz.pizavo.omnisign.data.pdf

import eu.europa.esig.dss.pdf.PdfSimpleObject
import eu.europa.esig.dss.pdf.modifications.ObjectModification
import eu.europa.esig.dss.pdf.modifications.PdfModificationDetection
import eu.europa.esig.dss.pdf.modifications.PdfObjectModifications
import eu.europa.esig.dss.pdf.modifications.PdfObjectTree
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

/** Verifies how much the changes count for that DSS keeps for its reports. */
class KeptChangesTest : FunSpec({

	/** A change of the object that [keys] lead to. */
	fun change(vararg keys: String): ObjectModification {
		val path = PdfObjectTree().apply { keys.forEach(::addKey) }
		return ObjectModification.modify(path, PdfSimpleObject("a"), PdfSimpleObject("b"))
	}

	/** What changed when [fill] tells of it. */
	fun changes(fill: PdfModificationDetection.() -> Unit) = changesOfPages(0).apply(fill)

	test("every page that is named counts, for each reason it is named") {
		val pages = changesOfPages(3).pageDifferences

		pages.map { it.page } shouldContainExactly listOf(1, 2, 3)
		mapOf<String, PdfModificationDetection.() -> Unit>(
			"overlaps" to { annotationOverlaps = pages },
			"pages" to { pageDifferences = pages },
			"looks" to { visualDifferences = pages },
		).forEach { (what, fill) -> withClue(what) { changes(fill).keptSize() shouldBe 3 * 256 } }
		changes { annotationOverlaps = pages; pageDifferences = pages; visualDifferences = pages }
			.keptSize() shouldBe 9 * 256
	}

	test("every object that was changed counts with the path to it") {
		val path = "/Catalog /Pages".length

		mapOf<String, PdfObjectModifications.(ObjectModification) -> Unit>(
			"additions of a signature" to { addSecureChange(it) },
			"filled fields" to { addFormFillInAndSignatureCreationChange(it) },
			"annotations" to { addAnnotCreationChange(it) },
			"others" to { addUndefinedChange(it) },
		).forEach { (what, add) ->
			withClue(what) {
				changes { objectModifications.add(change("Catalog", "Pages")) }.keptSize() shouldBe 256 + 4 * path
			}
		}
	}

	test("a document of which only pages changed has no other change") {
		changesOfPages(1).run {
			areModificationsDetected() shouldBe true
			annotationOverlaps.shouldBeEmpty()
			visualDifferences.shouldBeEmpty()
			objectModifications.isEmpty shouldBe true
		}
		changesOfPages(0).run {
			areModificationsDetected() shouldBe false
			keptSize() shouldBe 0
		}
	}
})
