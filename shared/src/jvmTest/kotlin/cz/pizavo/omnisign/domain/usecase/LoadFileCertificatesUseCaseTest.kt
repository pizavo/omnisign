package cz.pizavo.omnisign.domain.usecase

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.SigningRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import kotlin.time.Instant

/**
 * Verifies that [LoadFileCertificatesUseCase] hands on only the PKCS#12 file's certificates that can
 * sign, in signing order, as discovery does, and passes on the repository's error.
 */
class LoadFileCertificatesUseCaseTest : FunSpec({

	val signingRepository: SigningRepository = mockk()
	val useCase = LoadFileCertificatesUseCase(signingRepository)
	val file = "/tmp/cert.p12"

	/** A certificate in the file with [keyUsages], issued by [issuer] and valid until [validTo]. */
	fun cert(
		alias: String,
		keyUsages: List<String>,
		issuer: String = "CN=CA",
		validTo: String = "2027-01-01T00:00:00Z",
	) = AvailableCertificateInfo(
		alias = alias,
		subjectDN = "CN=$alias",
		issuerDN = issuer,
		validFrom = Instant.parse("2024-01-01T00:00:00Z"),
		validTo = Instant.parse(validTo),
		tokenType = "FILE",
		keyUsages = keyUsages,
	)

	test("a file offers only its certificates that can sign, the best first") {
		coEvery { signingRepository.loadCertificatesFromFile(file) } returns listOf(
			cert("encryption", listOf("keyEncipherment"), validTo = "2030-01-01T00:00:00Z"),
			cert("older-signing", listOf("digitalSignature", "keyEncipherment")),
			cert("self-signed", emptyList(), issuer = "CN=self-signed"),
			cert("newer-signing", listOf("nonRepudiation"), validTo = "2029-01-01T00:00:00Z"),
		).right()

		useCase(file).shouldBeRight().map { it.alias } shouldBe listOf("newer-signing", "older-signing")
	}

	test("a file with no certificate that can sign offers none") {
		coEvery { signingRepository.loadCertificatesFromFile(file) } returns
			listOf(cert("encryption", listOf("keyEncipherment", "dataEncipherment"))).right()

		useCase(file).shouldBeRight().shouldBeEmpty()
	}

	test("the repository's error is passed on") {
		val error = SigningError.TokenAccessError(text = LocalizableText.Literal("Wrong password"))
		coEvery { signingRepository.loadCertificatesFromFile(file) } returns error.left()

		useCase(file).shouldBeLeft() shouldBe error
	}
})
