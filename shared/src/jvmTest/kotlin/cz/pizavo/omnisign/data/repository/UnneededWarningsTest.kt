package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.parameters.VisibleSignatureParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.inspectors.forAtLeastOne
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that signing shows no line of DSS that nobody can do anything about, on a document and with a certificate
 * for which DSS writes them all, and that they are still among the raw warnings. An upgrade of DSS that words one of
 * them in another way fails here.
 */
class UnneededWarningsTest : FunSpec({

	timeout = 5.minutes.inWholeMilliseconds

	test("an empty signature field, an image and an address without an issuer are told of in the raw warnings only") {
		val directory = tempdir()
		LoopbackSigning(directory).use { set ->
			RevocationLab { error("No trust store is needed.") }.use { lab ->
				val root = lab.authority("OmniSign Test Root CA")
				val signer =
					lab.withoutIssuers(lab.certificate("OmniSign Test Signer", root, issuerPath = "/no-issuer"))
				val logo = File(directory, "logo.png")
					.also { ImageIO.write(BufferedImage(20, 10, BufferedImage.TYPE_INT_RGB), "png", it) }
				val parameters =
					set.parameters(signer, SignatureLevel.PADES_BASELINE_LT, lockedFieldPdf(lock = null)).copy(
						visibleSignature = VisibleSignatureParameters(
							x = 50f, y = 40f, width = 100f, height = 50f, imagePath = logo.path,
						),
					)

				val result = set.signing(signer, set.trusting(set.timestampCa)).signDocument(parameters).shouldBeRight()

				result.annotatedWarnings.map { it.summary }.filterIsInstance<LocalizableText.Literal>()
					.filterNot { it.value.startsWith("Unable to retrieve AIA certificates with URL") }.shouldBeEmpty()
				listOf(
					"Signature field with name '$LOCKED_FIELD' does not contain a signature",
					"Cannot access the image metadata",
					"No AIA certificates have been retrieved",
				).forAll { line -> result.rawWarnings.forAtLeastOne { it shouldContain line } }
			}
		}
	}
})
