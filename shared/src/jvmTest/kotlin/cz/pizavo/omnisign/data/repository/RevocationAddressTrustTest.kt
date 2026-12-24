package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.LoopbackPki.Address
import cz.pizavo.omnisign.data.repository.LoopbackPki.Member
import cz.pizavo.omnisign.data.repository.LoopbackPki.Purpose
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.e2e.LocalTestTsa
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.SignatureLevel as DssSignatureLevel
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.spi.DSSRevocationUtils
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OCSPSource
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OCSPToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies which certificates' revocation addresses OmniSign asks when it validates, signs and extends
 * documents, with the verifiers [DssServiceFactory] builds and every address on one loopback server.
 *
 * A chain can reach the trusted root through an ordinary certificate, which is no authority and vouches for
 * nothing. The report rejects such a chain, and the addresses named below that certificate must not be asked.
 * A trusted root's own authorities, which
 * only the document holds, must keep their revocation data, on an internal address too: those tests run
 * with the server's setting that keeps issuer downloads away from such addresses.
 */
class RevocationAddressTrustTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }

	val everyRevocation = setOf(Address.CRL, Address.OCSP)
	val everyAddress = everyRevocation + Address.ISSUER

	val root = pki.root("root")
	val trustingRoot = FileTrustStore(tempdir().toPath())
	beforeSpec {
		trustingRoot.add(TrustScope.Global, root.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
	}

	val authority = pki.issue("authority", root, Purpose.AUTHORITY, everyRevocation)
	val signer = pki.issue("signer", authority, addresses = everyRevocation)
	val timestamps = pki.issue("timestamps", authority, Purpose.TIMESTAMPS, everyRevocation)
	val ordinary = pki.issue("ordinary", authority, addresses = everyAddress)
	val forgedAuthority = pki.issue("forged-authority", ordinary, Purpose.AUTHORITY, everyAddress)
	val honest = setOf(root, authority).map { it.name }

	val tsa = LocalTestTsa.start(timestamps.p12(), LoopbackPki.PASSWORD)
	afterSpec { tsa.close() }

	/** The operations under test, whose issuer downloads may reach the loopback server when [issuersToo]. */
	fun operations(
		issuersToo: Boolean = false,
		trustStore: FileTrustStore = trustingRoot,
		timestampServer: String = tsa.url,
	) = DocumentOperations(
		DssServiceFactory(
			mockk<CredentialStore>(relaxed = true),
			aiaFetchPolicy = AiaFetchPolicy(allowPrivateAddresses = issuersToo),
		),
		trustStore,
		tempdir(),
		timestampServer,
	)

	/** The revocation addresses asked so far that a certificate without a proven issuer names. */
	fun forgedAddressesAsked(): List<String> = pki.requests
		.filterNot { it.startsWith("/issuer/") }
		.filterNot { it.substringAfterLast('/') in honest }

	/** The address [kind] of each certificate from [signer] up to the root, which names none itself. */
	fun addressesOf(signer: Member, kind: String): List<String> =
		signer.chain.mapNotNull { member -> member.issuer?.let { "/$kind/${it.name}" } }

	/**
	 * A PDF at B-LT whose signature by [signer] carries an OCSP response signed by [responder], made by
	 * DSS with a source that hands it that response and told to take it as it is, as a document's maker can.
	 */
	fun pdfWithOcspResponseOf(responder: Member): ByteArray {
		val verifier = CommonCertificateVerifier().apply {
			setTrustedCertSources(CommonTrustedCertificateSource().apply { addCertificate(root.token) })
			setAdjunctCertSources(
				CommonCertificateSource().apply { responder.chain.forEach { addCertificate(it.token) } }
			)
			ocspSource = OCSPSource { certificate, issuer ->
				if (certificate.certificate != signer.certificate) return@OCSPSource null
				val id = DSSRevocationUtils.getOCSPCertificateID(certificate, issuer, DigestAlgorithm.SHA1)
				val response = pki.ocspResponse(id, responder)
				OCSPToken(response, response.responses.single(), certificate, issuer)
			}
			alertOnMissingRevocationData = null
			alertOnNoRevocationAfterBestSignatureTime = null
			alertOnUncoveredPOE = null
			isRevocationFallback = true
		}
		return pki.signedPdf(
			signer, timestamps = timestamps, level = DssSignatureLevel.PAdES_BASELINE_LT, verifier = verifier,
		)
	}

	beforeTest { pki.forgetRequests() }

	val forgedDocuments = mapOf(
		"the signer, right below an ordinary certificate" to {
			pki.signedPdf(pki.issue("forged-1", ordinary, addresses = everyRevocation), timestamps = timestamps)
		},
		"the signer, below a forged authority that says it is one" to {
			pki.signedPdf(pki.issue("forged-2", forgedAuthority, addresses = everyRevocation), timestamps = timestamps)
		},
		"a timestamp's certificate, right below an ordinary certificate" to {
			pki.signedPdf(signer, timestamps = pki.issue("forged-3", ordinary, Purpose.TIMESTAMPS, everyRevocation))
		},
		"a timestamp's certificate, below a forged authority" to {
			val forged = pki.issue("forged-4", forgedAuthority, Purpose.TIMESTAMPS, everyRevocation)
			pki.signedPdf(signer, timestamps = forged)
		},
		"an OCSP responder's certificate, right below an ordinary certificate" to {
			pdfWithOcspResponseOf(pki.issue("forged-5", ordinary, Purpose.OCSP_RESPONSES, everyRevocation))
		},
		"an OCSP responder's certificate, below a forged authority" to {
			pdfWithOcspResponseOf(pki.issue("forged-6", forgedAuthority, Purpose.OCSP_RESPONSES, everyRevocation))
		},
	)

	forgedDocuments.forEach { (forged, document) ->
		test("a validation asks no address that a forged certificate names: $forged")
			.config(timeout = 60.seconds, blockingTest = true) {
				val report = operations().validate(document()).shouldBeRight()

				forgedAddressesAsked().shouldBeEmpty()
				pki.requests shouldContain "/ocsp/authority"
				if (forged.startsWith("the signer")) {
					report.signatures.single().indication shouldNotBe ValidationIndication.TOTAL_PASSED
				}
			}

		test("an extension asks no address that a forged certificate names: $forged")
			.config(timeout = 60.seconds, blockingTest = true) {
				operations().extend(document())

				forgedAddressesAsked().shouldBeEmpty()
				pki.requests shouldContain "/ocsp/authority"
			}

		test("another signature asks no address that a forged certificate names: $forged")
			.config(timeout = 60.seconds, blockingTest = true) {
				operations().sign(signer, document())

				forgedAddressesAsked().shouldBeEmpty()
				pki.requests shouldContain "/ocsp/authority"
			}
	}

	test("a forged authority downloaded from the address its certificate names proves nothing either")
		.config(timeout = 60.seconds, blockingTest = true) {
			val forged = pki.issue("forged-7", forgedAuthority, addresses = everyAddress)
			val document = pki.signedPdf(forged, included = listOf(forged))
			val withAuthority = pki.signedPdf(signer, document = document)

			operations(issuersToo = true).validate(withAuthority).shouldBeRight()

			pki.requests shouldContainAll listOf("/issuer/forged-authority", "/issuer/ordinary", "/ocsp/authority")
			forgedAddressesAsked().shouldBeEmpty()
		}

	mapOf(Address.CRL to "crl", Address.OCSP to "ocsp").forEach { (address, kind) ->
		val first = pki.issue("$kind-first", root, Purpose.AUTHORITY, setOf(address))
		val second = pki.issue("$kind-second", first, Purpose.AUTHORITY, setOf(address))
		val timestampSigner = pki.issue("$kind-timestamps", first, Purpose.TIMESTAMPS, setOf(address))
		val ownTsa = LocalTestTsa.start(timestampSigner.p12(), LoopbackPki.PASSWORD)
		afterSpec { ownTsa.close() }

		mapOf(
			"three" to pki.issue("$kind-signer-3", first, addresses = setOf(address)),
			"four" to pki.issue("$kind-signer-4", second, addresses = setOf(address)),
		).forEach { (length, member) ->
			test("a validation gets the $kind data of a chain of $length whose authorities only the document holds")
				.config(timeout = 60.seconds, blockingTest = true) {
					val document = pki.signedPdf(member, timestamps = timestampSigner)

					val report = operations().validate(document).shouldBeRight()

					pki.requests.distinct() shouldContainExactlyInAnyOrder addressesOf(member, kind)
					val signature = report.signatures.single()
					withClue("${signature.subIndication}: ${signature.errors}") {
						signature.indication shouldBe ValidationIndication.TOTAL_PASSED
					}
				}

			test("an extension gets the $kind data of a chain of $length whose authorities only the document holds")
				.config(timeout = 60.seconds, blockingTest = true) {
					val document = pki.signedPdf(member, timestamps = timestampSigner)

					val extended = operations().extend(document).shouldBeRight()

					pki.requests.distinct() shouldContainExactlyInAnyOrder addressesOf(member, kind)
					extended.achievedLevel shouldBe SignatureLevel.PADES_BASELINE_LT
					extended.revocationDataMissing shouldBe false
				}

			test("a signature gets the $kind data of a chain of $length whose authorities only the key store holds")
				.config(timeout = 60.seconds, blockingTest = true) {
					val signed = operations(timestampServer = ownTsa.url).sign(member).shouldBeRight()

					pki.requests.distinct() shouldContainExactlyInAnyOrder addressesOf(member, kind)
					signed.signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LT.name
				}
		}
	}

	test("a validation gets the revocation list of an OCSP responder that a proven authority named")
		.config(timeout = 60.seconds, blockingTest = true) {
			val delegating = pki.issue("delegating", root, Purpose.AUTHORITY, setOf(Address.CRL))
			val responder = pki.issue("responder", delegating, Purpose.OCSP_RESPONSES, setOf(Address.CRL))
			pki.delegateOcsp(delegating, responder)
			val member = pki.issue("delegating-signer", delegating, addresses = setOf(Address.OCSP))

			operations().validate(pki.signedPdf(member)).shouldBeRight()

			pki.requests.distinct() shouldContainExactlyInAnyOrder
				listOf("/ocsp/delegating", "/crl/delegating", "/crl/root")
		}

	test("an authority that does not say it is one gets its revocation data once it is trusted itself")
		.config(timeout = 60.seconds, blockingTest = true) {
			val unmarked = pki.issue("unmarked", root, Purpose.AUTHORITY, everyRevocation, statesAuthority = null)
			val member = pki.issue("unmarked-signer", unmarked, addresses = everyRevocation)
			val document = pki.signedPdf(member)

			operations().validate(document).shouldBeRight()
			pki.requests.filter { it.endsWith("/unmarked") }.shouldBeEmpty()

			val trustingBoth = FileTrustStore(tempdir().toPath())
			listOf(root, unmarked).forEach {
				trustingBoth.add(TrustScope.Global, it.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
			}
			operations(trustStore = trustingBoth).validate(document).shouldBeRight()
			pki.requests shouldContain "/ocsp/unmarked"
		}

	test("the forged OCSP response is in the document the tests above use")
		.config(timeout = 60.seconds, blockingTest = true) {
			val responder = pki.issue("forged-8", ordinary, Purpose.OCSP_RESPONSES, everyRevocation)

			val validator = PDFDocumentValidator(InMemoryDocument(pdfWithOcspResponseOf(responder)))
				.apply { setCertificateVerifier(CommonCertificateVerifier(true)) }

			validator.dssDictionaries.sumOf { it.ocsPs.size } shouldBeGreaterThan 0
			validator.signatures.single().certificateSource.certificates shouldContain
				CertificateToken(ordinary.certificate)
		}
})
