package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.types.shouldBeInstanceOf

/**
 * Verifies that [DssSigningRepository] refuses a real document in which a signature's field lock allows no changes,
 * and signs one whose lock allows a signature, or whose field nobody has signed yet.
 */
class LockedDocumentSigningTest : FunSpec({

	val directory = tempdir()
	val set = LoopbackSigning(directory)
	val lab = RevocationLab { error("No trust store is needed.") }
	afterSpec {
		set.close()
		lab.close()
	}
	val first = set.signer("OmniSign Test First Signer", keySize = 2048)
	val second = set.signer("OmniSign Test Second Signer", keySize = 2048)

	/** What signing [document] as the second signer gives. */
	suspend fun signed(document: ByteArray) = set.signing(second, set.trusting(set.signerCa))
		.signDocument(set.parameters(second, SignatureLevel.PADES_BASELINE_B, document))

	/** [document] with its field signed by the first signer. */
	fun withLockInForce(document: ByteArray): ByteArray =
		lab.signed(first, document = document) { imageParameters.fieldParameters.fieldId = LOCKED_FIELD }

	listOf(true, false).forEach { typed ->
		test("a lock on another field that allows no changes refuses a new signature, its type stated or not: $typed") {
			val lock = fieldLock("Include", permission = 1, "Total", typed = typed)

			val error = signed(withLockInForce(lockedFieldPdf(lock))).shouldBeLeft()
				.shouldBeInstanceOf<SigningError.LockedDocument>()

			error.text shouldBe LocalizableText.of(MessageKey.SIGNING_PDF_LOCKED)
			error.text.english() shouldEndWith "Ask its author for a copy without this restriction"
			error.details.shouldNotBeNull() shouldContain "Lock dictionary"
		}
	}

	listOf(2, 3, null).forEach { permission ->
		test("a lock on another field with $permission as its permission lets a new signature through") {
			signed(withLockInForce(lockedFieldPdf(fieldLock("Include", permission, "Total")))).shouldBeRight()
		}
	}

	test("a lock that allows no changes does not count before its own field is signed") {
		signed(lockedFieldPdf(fieldLock("Include", permission = 1, "Total"))).shouldBeRight()
	}
})
