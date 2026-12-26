package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.alert.exception.AlertException
import eu.europa.esig.dss.pdf.AnnotationBox
import eu.europa.esig.dss.pdf.PdfDocumentReader
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.mockk.every
import io.mockk.mockk

/**
 * Verifies that [RoundingPositionChecker] lets an error in rounding pass at each edge of the page, and still refuses a
 * visible signature that reaches past one.
 */
class RoundingPositionCheckerTest : FunSpec({

	val reader = mockk<PdfDocumentReader> {
		every { getPageBox(1) } returns AnnotationBox(0f, 0f, 400f, 600f)
		every { getPdfAnnotations(1) } returns emptyList()
	}

	/** Boxes in the middle of the page but for one side each, which lies [beyond] the edge there. */
	fun boxesPastAnEdge(beyond: Float): List<AnnotationBox> = listOf(
		AnnotationBox(-beyond, 100f, 200f, 200f),
		AnnotationBox(100f, -beyond, 200f, 200f),
		AnnotationBox(100f, 100f, 400f + beyond, 200f),
		AnnotationBox(100f, 100f, 200f, 600f + beyond),
	)

	test("a box that rounding puts a hair beyond an edge is accepted") {
		boxesPastAnEdge(0.001f).forEach { box ->
			withClue(box) {
				shouldNotThrowAny { RoundingPositionChecker().assertSignatureFieldPositionValid(reader, box, 1) }
			}
		}
	}

	test("a box that reaches past an edge is refused") {
		boxesPastAnEdge(0.1f).forEach { box ->
			withClue(box) {
				shouldThrow<AlertException> {
					RoundingPositionChecker().assertSignatureFieldPositionValid(reader, box, 1)
				}
			}
		}
	}
})
