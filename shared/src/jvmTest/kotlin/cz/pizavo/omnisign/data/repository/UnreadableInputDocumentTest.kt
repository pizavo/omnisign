package cz.pizavo.omnisign.data.repository

import arrow.core.Either
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.repository.TrustStore
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import io.mockk.coEvery
import io.mockk.mockk
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.ProtectionPolicy
import org.apache.pdfbox.pdmodel.encryption.PublicKeyProtectionPolicy
import org.apache.pdfbox.pdmodel.encryption.PublicKeyRecipient
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that signing, extending and inspecting a document that PDFBox cannot open give one answer: that the
 * document is damaged, or that it is encrypted, be it with a password or for a certificate. An I/O error that
 * a sound document meets stays a failure of the operation.
 */
class UnreadableInputDocumentTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	val scene = autoClose(LoopbackSigning(tempdir()))
	val signer = scene.signer("OmniSign Test Signer")
	val config = ResolvedConfig.resolve(scene.global(), null, null).shouldBeRight()

	/** What signing [document] with the anchors of [trustStore] gives. */
	suspend fun sign(document: ByteArray, trustStore: TrustStore): Either<OperationError, Any> =
		scene.signing(signer, trustStore)
			.signDocument(scene.parameters(signer, SignatureLevel.PADES_BASELINE_B, document, config))

	/** What extending [document] with the anchors of [trustStore] gives. */
	suspend fun extend(document: ByteArray, trustStore: TrustStore): Either<OperationError, Any> =
		scene.archiving(trustStore).extendDocument(
			ArchivingParameters(
				inputBytes = document,
				inputName = "contract.pdf",
				targetLevel = SignatureLevel.PADES_BASELINE_T,
				resolvedConfig = config,
			),
		)

	/** What inspecting [document] for the timestamp dialog with the anchors of [trustStore] gives. */
	suspend fun inspect(document: ByteArray, trustStore: TrustStore): Either<OperationError, Any> =
		scene.archiving(trustStore).getDocumentTimestampInfo(document, config)

	/** A one-page PDF encrypted under [policy]. */
	fun encrypted(policy: ProtectionPolicy): ByteArray = PDDocument().use { document ->
		document.addPage(PDPage())
		document.protect(policy.apply { encryptionKeyLength = 128 })
		ByteArrayOutputStream().also { document.save(it) }.toByteArray()
	}

	val cutShort = scene.plainPdf().decodeToString().substringBefore("2 0 obj").encodeToByteArray()
	val forPassword = encrypted(StandardProtectionPolicy("owner", "user", AccessPermission()))
	val forCertificate = encrypted(
		PublicKeyProtectionPolicy().apply {
			addRecipient(
				PublicKeyRecipient().apply {
					x509 = signer.certificate
					permission = AccessPermission()
				},
			)
		},
	)

	val operations = mapOf<String, suspend (ByteArray, TrustStore) -> Either<OperationError, Any>>(
		"signing" to ::sign,
		"extending" to ::extend,
		"inspecting" to ::inspect,
	)

	operations.forEach { (name, operation) ->
		test("$name a PDF cut short reports it as damaged, with the parser's reason") {
			val error = operation(cutShort, scene.trusting()).shouldBeLeft()

			val expected = if (error is SigningError) {
				SigningError.malformedDocument(error.details, error.cause)
			} else {
				ArchivingError.malformedPdf(error.details, error.cause)
			}
			error shouldBe expected
			error.details.shouldNotBeNull().shouldNotBeBlank()
		}

		mapOf("with a password" to forPassword, "for a certificate" to forCertificate).forEach { (how, document) ->
			test("$name a PDF encrypted $how reports it as encrypted") {
				val error = operation(document, scene.trusting()).shouldBeLeft()

				error shouldBe if (error is SigningError) {
					SigningError.pdfEncrypted(error.details, error.cause)
				} else {
					ArchivingError.pdfEncrypted(error.details, error.cause)
				}
			}
		}
	}

	test("a sound PDF is not blamed for an I/O error of the machine") {
		val fault = IOException("No space left on device")
		val failing = mockk<TrustStore> {
			coEvery { list(any()) } throws fault
			coEvery { resolve(any()) } throws fault
			coEvery { resolveReadable(any()) } throws fault
		}
		val document = scene.plainPdf()

		sign(document, failing).shouldBeLeft() shouldBe
			SigningError.signingFailed(details = fault.message, cause = fault)
		extend(document, failing).shouldBeLeft() shouldBe
			ArchivingError.extensionFailed(details = fault.message, cause = fault)
		inspect(document, failing).shouldBeLeft() shouldBe
			ArchivingError.timestampInspectFailed(details = fault.message, cause = fault)
	}
})
