package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.CertificationPermission
import eu.europa.esig.dss.enumerations.PdfLockAction
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.SignatureFieldParameters
import eu.europa.esig.dss.pades.exception.ProtectedDocumentException
import eu.europa.esig.dss.pades.validation.PdfSignatureDictionary
import eu.europa.esig.dss.pades.validation.PdfSignatureField
import eu.europa.esig.dss.pdf.PdfDocumentReader
import eu.europa.esig.dss.pdf.SigFieldPermissions
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxDocumentReader
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldNotBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.apache.pdfbox.cos.COSDictionary

/**
 * Verifies [SignatureRestrictionChecker] raises a [SignatureRestrictionException] with DSS's reason for each
 * restriction DSS checks before signing — a certification that permits no changes, an earlier signature's FieldMDP
 * dictionary, and the Lock dictionary of an earlier signature's field — and for a lock that allows no changes
 * whatever fields it names, passes a document none of them restricts, and leaves the refusal by an encrypted
 * document's permissions to DSS's own [ProtectedDocumentException].
 */
class SignatureRestrictionCheckerTest : FunSpec({

	val checker = SignatureRestrictionChecker()
	val newField = SignatureFieldParameters()

	/** A reader of an unencrypted PDF whose certification allows [certification], holding [signatures]. */
	fun reader(
		certification: CertificationPermission? = null,
		signatures: List<PdfSignatureDictionary> = emptyList(),
	): PdfDocumentReader = mockk {
		every { certificationPermission } returns certification
		every { isUsageRightsSignaturePresent } returns false
		every { extractSigDictionaries() } returns signatures
	}

	/** An earlier signature whose FieldMDP dictionary is [fieldMdp] and whose field's Lock dictionary is [lock]. */
	fun signature(fieldMdp: SigFieldPermissions? = null, lock: COSDictionary? = null): PdfSignatureDictionary {
		val document = autoClose(PdfBoxDocumentReader(InMemoryDocument(lockedFieldPdf(lock))))
		val form = document.catalogDictionary.getAsDict("AcroForm")
		return mockk {
			every { fieldMDP } returns fieldMdp
			every { signatureFields } returns listOf(PdfSignatureField(form.getAsArray("Fields").getAsDict(0)))
		}
	}

	/** Field permissions that lock every field. */
	fun lockingEveryField() = SigFieldPermissions().apply { action = PdfLockAction.ALL }

	test("a certification that permits no changes refuses the signature as a restriction, with DSS's reason and no cause") {
		val refusal = shouldThrow<SignatureRestrictionException> {
			checker.checkSignatureRestrictionDictionaries(reader(CertificationPermission.NO_CHANGE_PERMITTED), newField)
		}

		refusal.message.shouldNotBeNull() shouldContain "DocMDP dictionary does not permit a new signature creation"
		refusal.cause.shouldBeNull()
	}

	test("an earlier signature's FieldMDP dictionary that locks every field refuses the signature as a restriction") {
		shouldThrow<SignatureRestrictionException> {
			checker.checkSignatureRestrictionDictionaries(
				reader(signatures = listOf(signature(fieldMdp = lockingEveryField()))),
				newField,
			)
		}.message.shouldNotBeNull() shouldContain "FieldMDP dictionary"
	}

	test("the Lock dictionary of an earlier signature's field refuses the signature as a restriction") {
		shouldThrow<SignatureRestrictionException> {
			checker.checkSignatureRestrictionDictionaries(
				reader(signatures = listOf(signature(lock = fieldLock("All", permission = 2)))),
				newField,
			)
		}.message.shouldNotBeNull() shouldContain "Lock dictionary"
	}

	listOf(
		"names other fields" to fieldLock("Include", permission = 1, "Total"),
		"names no field" to fieldLock("Include", permission = 1),
		"does not state its type" to fieldLock("Include", permission = 1, "Total", typed = false),
	).forEach { (lock, dictionary) ->
		test("a lock that $lock and allows no changes refuses the signature as a restriction") {
			val refusal = shouldThrow<SignatureRestrictionException> {
				checker.checkSignatureRestrictionDictionaries(
					reader(signatures = listOf(signature(), signature(lock = dictionary))),
					newField,
				)
			}

			refusal.message.shouldNotBeNull() shouldContain "Lock dictionary does not permit a new signature creation"
			refusal.cause.shouldBeNull()
		}
	}

	listOf(2, 3, null).forEach { permission ->
		test("a lock that names other fields, with $permission as its permission, passes") {
			shouldNotThrowAny {
				checker.checkSignatureRestrictionDictionaries(
					reader(signatures = listOf(signature(lock = fieldLock("Include", permission, "Total")))),
					newField,
				)
			}
		}
	}

	test("a document whose certification allows form filling and signing, and which nothing locks, passes") {
		shouldNotThrowAny {
			checker.checkSignatureRestrictionDictionaries(
				reader(CertificationPermission.MINIMAL_CHANGES_PERMITTED, listOf(signature())),
				newField,
			)
		}
	}

	test("an encrypted document whose permissions refuse a new field is refused with DSS's own exception") {
		val encrypted = mockk<PdfDocumentReader> {
			every { isEncrypted } returns true
			every { isOpenWithOwnerAccess } returns false
			every { canCreateSignatureField() } returns false
		}

		shouldThrow<ProtectedDocumentException> { checker.checkDocumentPermissions(encrypted, newField) }
			.shouldNotBeInstanceOf<SignatureRestrictionException>()
	}
})
