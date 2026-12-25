package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.alert.exception.AlertException
import eu.europa.esig.dss.alert.status.MessageStatus
import eu.europa.esig.dss.spi.signature.AdvancedSignature
import eu.europa.esig.dss.spi.validation.status.SignatureStatus
import eu.europa.esig.dss.spi.x509.evidencerecord.EvidenceRecord
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk

/**
 * Verifies that [EmbeddedEvidenceRecordAlert] stops an extension for a signature that an embedded evidence
 * record preserves, as DSS does by default, but not for one that merely has a higher level already.
 */
class EmbeddedEvidenceRecordAlertTest : FunSpec({

	/** A signature called [id] with [records] evidence records embedded in it. */
	fun signature(id: String, records: List<EvidenceRecord>?): AdvancedSignature = mockk {
		every { this@mockk.id } returns id
		every { embeddedEvidenceRecords } returns records
	}

	/** DSS's complaint that [signatures] cannot be extended. */
	fun complaintAbout(vararg signatures: AdvancedSignature) = SignatureStatus().apply {
		message = "Error on signature augmentation"
		signatures.forEach { addRelatedTokenAndErrorMessage(it, "It cannot be extended.") }
	}

	test("a signature without an evidence record does not stop the extension") {
		shouldNotThrowAny {
			EmbeddedEvidenceRecordAlert()
				.alert(complaintAbout(signature("S-1", emptyList()), signature("S-2", null)))
		}
	}

	test("one signature with an evidence record stops the extension, and is named") {
		shouldThrow<AlertException> {
			EmbeddedEvidenceRecordAlert()
				.alert(complaintAbout(signature("S-1", emptyList()), signature("S-2", listOf(mockk()))))
		}.message shouldContain "S-2: It cannot be extended."
	}

	test("a complaint that names no signature stops the extension, as it does in DSS") {
		shouldThrow<AlertException> {
			EmbeddedEvidenceRecordAlert().alert(MessageStatus().apply { message = "Something else is wrong" })
		}.message shouldContain "Something else is wrong"
	}
})
