package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.CertificationPermission
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that [DssSigningRepository] refuses a real document that allows no new signature, before anything is spent
 * on it and in the words of DSS, and signs one whose certification, lock or permissions allow a signature, or whose
 * locked field nobody has signed yet.
 */
class LockedDocumentSigningTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	/** The password with which an encrypted document lets its owner do anything with it. */
	val owner = "owner"

	val directory = tempdir()
	val set = LoopbackSigning(directory)
	val lab = RevocationLab { error("No trust store is needed.") }
	afterSpec {
		set.close()
		lab.close()
	}
	val first = set.signer("OmniSign Test First Signer", keySize = 2048)
	val second = set.signer("OmniSign Test Second Signer", keySize = 2048)
	val config = ResolvedConfig.resolve(set.global(), null, null).shouldBeRight()

	/** What signing [document] at [level] as the second signer gives, with a [look] if any and the key of [alias]. */
	suspend fun signed(
		document: ByteArray,
		level: SignatureLevel = SignatureLevel.PADES_BASELINE_B,
		look: VisibleSignatureParameters? = null,
		alias: String? = null,
	) = set.signing(second, set.trusting(set.signerCa, set.timestampCa)).signDocument(
		set.parameters(second, level, document, config)
			.let { it.copy(visibleSignature = look, certificateAlias = alias ?: it.certificateAlias) },
	)

	/** [document] with its field signed by [signer]. */
	fun withLockInForce(document: ByteArray, signer: TestPki.Leaf = first): ByteArray =
		lab.signed(signer, document = document) { imageParameters.fieldParameters.fieldId = LOCKED_FIELD }

	/** A document whose first signature certifies it with [permission]. */
	fun certified(permission: CertificationPermission): ByteArray = lab.signed(first) { this.permission = permission }

	/** An encrypted document that opens with [password] and may be changed then if it is [changeable]. */
	fun encrypted(password: String, changeable: Boolean): ByteArray = PDDocument().use { document ->
		document.addPage(PDPage())
		val access = AccessPermission().apply { setCanModify(changeable) }
		document.protect(StandardProtectionPolicy(owner, password, access).apply { encryptionKeyLength = 128 })
		ByteArrayOutputStream().also { document.save(it) }.toByteArray()
	}

	/** Check that [operation] opens no token and asks for no timestamp. */
	suspend fun spendingNothing(operation: suspend () -> Unit) {
		val before = set.tokensOpened.get() to set.tsa.requestedDigests.size
		operation()
		set.tokensOpened.get() to set.tsa.requestedDigests.size shouldBe before
	}

	/** What DSS says when it is asked to prepare a signature of [document]. */
	fun wordsOfDss(document: ByteArray): String? = shouldThrow<DSSException> {
		set.factory.buildPdfObjectFactory().newPAdESSignatureService()
			.messageDigest(InMemoryDocument(document), PAdESSignatureParameters())
	}.message

	val locking = withLockInForce(lockedFieldPdf(fieldLock("Include", permission = 1, "Total")))
	val unchangeable = encrypted(password = "", changeable = false)

	mapOf(
		"a certification that allows no changes" to certified(CertificationPermission.NO_CHANGE_PERMITTED),
		"a lock on every field" to withLockInForce(lockedFieldPdf(fieldLock("All", permission = 2))),
		"a lock on another field that allows no changes" to locking,
		"permissions that allow no changes" to unchangeable,
		"a password" to encrypted(password = "user", changeable = true),
	).forEach { (name, document) ->
		/** Check that signing the document at [level], with a [look] if any, ends with the error for DSS's refusal. */
		suspend fun shouldBeRefused(level: SignatureLevel, look: VisibleSignatureParameters? = null) {
			val error = signed(document, level, look).shouldBeLeft()

			error.details.shouldNotBeNull() shouldBe wordsOfDss(document)
			error shouldBe if ("/Encrypt" in document.toString(Charsets.ISO_8859_1)) {
				SigningError.pdfEncrypted(error.details, error.cause)
			} else {
				SigningError.pdfLocked(error.details, error.cause)
			}
		}

		test("a document with $name is refused in the words of DSS, with no token opened and no timestamp asked for") {
			spendingNothing { SignatureLevel.entries.forAll { shouldBeRefused(it) } }
		}

		test("a document with $name is refused for that and not for a visible signature on a page it does not have") {
			shouldBeRefused(
				SignatureLevel.PADES_BASELINE_B,
				VisibleSignatureParameters(page = 9, x = 0f, y = 0f, width = 10f, height = 10f),
			)
		}
	}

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

	test("a lock is named rather than the expired certificate of the signature that set it, which a setting allows") {
		val expired = set.signer("OmniSign Test Expired Signer", keySize = 2048, validForDays = -1)
		val document = withLockInForce(lockedFieldPdf(fieldLock("All", permission = 1)), expired)

		signed(document, SignatureLevel.PADES_BASELINE_LT).shouldBeLeft()
			.shouldBeInstanceOf<SigningError.LockedDocument>()
	}

	listOf(2, 3, null).forEach { permission ->
		test("a lock on another field with $permission as its permission lets a new signature through") {
			signed(withLockInForce(lockedFieldPdf(fieldLock("Include", permission, "Total")))).shouldBeRight()
		}
	}

	test("a lock that allows no changes does not count before its own field is signed") {
		signed(lockedFieldPdf(fieldLock("Include", permission = 1, "Total"))).shouldBeRight()
	}

	test("a certification or an encryption that allows a new signature lets it through") {
		signed(certified(CertificationPermission.MINIMAL_CHANGES_PERMITTED)).shouldBeRight()
		signed(encrypted(password = "", changeable = true)).shouldBeRight()
	}

	test("only a document that may forbid a signature is read once more before the key is looked up") {
		listOf(
			set.plainPdf() to 0,
			lockedFieldPdf(lock = null) to 0,
			certified(CertificationPermission.MINIMAL_CHANGES_PERMITTED) to 1,
		).forAll { (document, readings) ->
			mockkStatic(Loader::class)
			try {
				signed(document, alias = "no such key").shouldBeLeft()

				verify(exactly = readings) { Loader.loadPDF(any<ByteArray>(), any(), any(), any(), any()) }
			} finally {
				unmockkStatic(Loader::class)
			}
		}
	}

	test("an extension is stopped by the permissions of a document only, before it asks for a timestamp") {
		val trust = set.trusting(set.signerCa, set.timestampCa)
		val signedByOwner = lab.signed(first, document = unchangeable) { passwordProtection = owner.toCharArray() }

		/** What extending [document] to [level] gives. */
		suspend fun extended(document: ByteArray, level: SignatureLevel) =
			set.archiving(trust).extendDocument(ArchivingParameters(document, "contract.pdf", level, config))

		spendingNothing {
			SignatureLevel.entries.drop(1).forAll { level ->
				extended(signedByOwner, level).shouldBeLeft().shouldBeInstanceOf<ArchivingError.EncryptedDocument>()
					.details shouldBe wordsOfDss(signedByOwner)
			}
		}
		extended(locking, SignatureLevel.PADES_BASELINE_T).shouldBeRight()
	}
})
