package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pades.validation.PdfSignatureDictionary
import eu.europa.esig.dss.pades.validation.PdfSignatureField
import eu.europa.esig.dss.pades.validation.dss.PdfCompositeDssDictionary
import eu.europa.esig.dss.pdf.PdfDict
import eu.europa.esig.dss.pdf.PdfDocDssRevision
import eu.europa.esig.dss.pdf.PdfDssDict
import eu.europa.esig.dss.pdf.PdfSignatureRevision
import io.kotest.core.spec.style.FunSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk

/**
 * Verifies which fields get another name so that DSS tells the signatures of a document apart, and that nothing else of
 * a revision changes with them.
 */
class RenamedSignatureFieldTest : FunSpec({

	/** A revision with a signature of this [value] in fields with these [names]. */
	fun signature(value: Int?, vararg names: String?, covers: Boolean = true): PdfSignatureRevision {
		val dictionary = mockk<PdfSignatureDictionary> {
			every { cms } returns mockk {
				every { signerInfos.signers } returns listOfNotNull(
					value?.let { mockk { every { signature } returns byteArrayOf(1, it.toByte()) } },
				)
			}
		}
		val fields = names.map { name ->
			PdfSignatureField(mockk<PdfDict>(relaxed = true) {
				every { getStringValue("T") } returns name
				every { getAsDict(any()) } returns null
			})
		}
		return PdfSignatureRevision(
			dictionary, mockk<PdfCompositeDssDictionary>(), mockk<PdfDssDict>(), fields,
			InMemoryDocument(byteArrayOf(1)), InMemoryDocument(byteArrayOf(2)), covers,
		)
	}

	/** The names of the fields of each of these revisions. */
	fun List<PdfRevision>.names(): List<List<String?>> = map { revision -> revision.fields.map { it.fieldName } }

	test("a copy gets a name of its own, and the latest signature of a name keeps it") {
		listOf(signature(7, "A"), signature(8, "B"), signature(7, "A"), signature(7, "A"), signature(8, "B"))
			.withCopiesRenamed().names()
			.shouldContainExactly(listOf("A"), listOf("B"), listOf("A (2)"), listOf("A (3)"), listOf("B (4)"))
	}

	test("revisions of which no two are alike to DSS stay as they are") {
		val revisions = listOf(
			signature(7, "A"), signature(8, "A"), signature(7, "B"), signature(null, "C"), mockk<PdfDocDssRevision>(),
		)

		revisions.withCopiesRenamed().zip(revisions).forAll { (now, before) -> now shouldBeSameInstanceAs before }
		emptyList<PdfRevision>().withCopiesRenamed().shouldBeEmpty()
	}

	test("no copy gets a name that another field has already") {
		listOf(signature(7, "A"), signature(7, "A"), signature(7, "A (3)"), signature(7, "A (2)"), signature(7, "A"))
			.withCopiesRenamed().names()
			.shouldContainExactly(listOf("A"), listOf("A (4)"), listOf("A (3)"), listOf("A (2)"), listOf("A (5)"))
	}

	test("the names of all fields of a signature count together, as they do in the identifier") {
		listOf(signature(7, "AB"), signature(7, "A", "B"), signature(7, "A (2)B")).withCopiesRenamed().names()
			.shouldContainExactly(listOf("AB"), listOf("A (3)", "B"), listOf("A (2)B"))
	}

	test("copies in fields without a name are told apart too, and so are those without a signature") {
		listOf(signature(7, null), signature(7, null)).withCopiesRenamed().names()
			.shouldContainExactly(listOf(null), listOf("null (2)"))
		listOf(signature(null, "A"), signature(null, "A")).withCopiesRenamed().names()
			.shouldContainExactly(listOf("A"), listOf("A (2)"))
	}

	test("a copy keeps all it holds apart from the name of its field") {
		listOf(true, false).forAll { covers ->
			val copy = signature(7, "A", covers = covers)

			val renamed = listOf(signature(7, "A"), copy).withCopiesRenamed().last() as PdfSignatureRevision

			renamed.pdfSigDictInfo shouldBeSameInstanceAs copy.pdfSigDictInfo
			renamed.compositeDssDictionary shouldBeSameInstanceAs copy.compositeDssDictionary
			renamed.dssDictionary shouldBeSameInstanceAs copy.dssDictionary
			renamed.signedData shouldBeSameInstanceAs copy.signedData
			renamed.previousRevision shouldBeSameInstanceAs copy.previousRevision
			renamed.areAllOriginalBytesCovered() shouldBe covers
			renamed.fields.single().dictionary shouldBeSameInstanceAs copy.fields.single().dictionary
		}
	}
})
