package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.ObjectsTooLargeException
import cz.pizavo.omnisign.data.pdf.UnpackingBudget
import cz.pizavo.omnisign.data.pdf.UnpackingLimits
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.model.InMemoryDocument
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that an extension says when a program may take the field of its timestamp for a change that a signature
 * forbids: when that signature locks the fields the document does not have yet, in its field's lock or by itself, and
 * is older than the timestamp.
 */
class FieldLockWarningTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	val directory = tempdir()
	val set = LoopbackSigning(directory)
	val lab = RevocationLab { File(directory, "trust-${System.nanoTime()}").apply { mkdirs() } }
	afterSpec {
		set.close()
		lab.close()
	}
	val signer = set.signer("OmniSign Test Signer", keySize = 2048)
	val config = ResolvedConfig.resolve(set.global(), null, null).shouldBeRight()
	val warning = LocalizableText.of(MessageKey.WARNING_TIMESTAMP_FIELD_LOCKED)

	/** [document] with its field, which has a lock, signed. */
	fun withLockInForce(document: ByteArray): ByteArray =
		lab.signed(signer, document = document) { imageParameters.fieldParameters.fieldId = LOCKED_FIELD }

	/** What extending [document] to [level] gives. */
	suspend fun extended(document: ByteArray, level: SignatureLevel) =
		set.archiving(set.trusting(set.signerCa, set.timestampCa))
			.extendDocument(ArchivingParameters(document, "contract.pdf", level, config)).shouldBeRight()

	/** [document] with every [old] in it that is not packed replaced by [new], which is as long. */
	fun replaced(document: ByteArray, old: String, new: String): ByteArray =
		document.toString(Charsets.ISO_8859_1).replace(old, new).toByteArray(Charsets.ISO_8859_1)

	val everyField = fieldLock("All", permission = null)
	val allButOne = fieldLock("Exclude", permission = null, "Remarks")

	listOf("all fields" to everyField, "all fields but one" to allButOne).forEach { (locked, lock) ->
		listOf(
			SignatureLevel.PADES_BASELINE_T, SignatureLevel.PADES_BASELINE_LT, SignatureLevel.PADES_BASELINE_LTA,
		).forEach { level ->
			test("extending a document with a signature that locks $locked to ${level.name} warns once") {
				extended(withLockInForce(lockedFieldPdf(lock)), level).annotatedWarnings
					.count { it.summary == warning } shouldBe 1
			}
		}
	}

	test("a lock on named fields and a field without a lock give no warning") {
		listOf(fieldLock("Include", permission = 1, "Remarks"), null).forEach { lock ->
			extended(withLockInForce(lockedFieldPdf(lock)), SignatureLevel.PADES_BASELINE_LTA).annotatedWarnings
				.count { it.summary == warning } shouldBe 0
		}
	}

	test("the lock of the field counts without the signature's own word, and the other way round") {
		val extended =
			extended(withLockInForce(lockedFieldPdf(everyField)), SignatureLevel.PADES_BASELINE_T).outputBytes
		val withoutLock = replaced(extended, "/Lock", "/Lokk")
		val withoutOwnWord = replaced(extended, "/FieldMDP", "/FieldXXX")

		fieldLockWarning(InMemoryDocument(withoutLock)) shouldBe warning
		fieldLockWarning(InMemoryDocument(withoutOwnWord)) shouldBe warning
		fieldLockWarning(InMemoryDocument(replaced(withoutLock, "/FieldMDP", "/FieldXXX"))).shouldBeNull()
	}

	test("a document whose objects take too much memory is refused before it is opened") {
		val document = InMemoryDocument(withLockInForce(lockedFieldPdf(everyField)))
		val budget = UnpackingBudget(UnpackingLimits(stream = 100_000, together = 100_000, objects = 10))

		shouldThrow<ObjectsTooLargeException> { budget.during { fieldLockWarning(document) } }
	}

	test("a timestamp that is older than the lock is no reason to warn, and one that follows it is") {
		val stamped = extended(
			lab.signed(signer, document = lockedFieldPdf(everyField)), SignatureLevel.PADES_BASELINE_T,
		).outputBytes
		val locked = withLockInForce(stamped)

		fieldLockWarning(InMemoryDocument(stamped)).shouldBeNull()
		fieldLockWarning(InMemoryDocument(locked)).shouldBeNull()
		fieldLockWarning(InMemoryDocument(extended(locked, SignatureLevel.PADES_BASELINE_T).outputBytes)) shouldBe
			warning
	}
})
