package cz.pizavo.omnisign.data.repository

import com.sun.net.httpserver.HttpExchange
import cz.pizavo.omnisign.data.repository.LoopbackPki.Address
import cz.pizavo.omnisign.data.repository.LoopbackPki.Member
import cz.pizavo.omnisign.data.repository.LoopbackPki.Purpose
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.e2e.LocalTestTsa
import eu.europa.esig.dss.model.x509.CertificateToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Verifies how much revocation data OmniSign fetches for one document, with the verifiers [DssServiceFactory]
 * builds and every address on one loopback server, and that the user learns when a limit left some of it out.
 */
class RevocationDownloadsTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }

	val root = pki.root("root")
	val trustStore = FileTrustStore(tempdir().toPath())
	beforeSpec {
		trustStore.add(TrustScope.Global, root.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
	}

	val timestamps = pki.issue("timestamps", root, Purpose.TIMESTAMPS, setOf(Address.CRL))
	val tsa = LocalTestTsa.start(timestamps.p12(), LoopbackPki.PASSWORD)
	afterSpec { tsa.close() }

	/** The operations under test, for which these limits hold. */
	fun operations(
		maxTime: Duration = 10.minutes,
		maxRequests: Int = 1_000,
		maxBytes: Long = 10_000_000,
		timeoutMillis: Int = 5_000,
	) = DocumentOperations(
		DssServiceFactory(
			mockk<CredentialStore>(relaxed = true),
			revocationDownloadLimits = RevocationDownloadLimits(maxTime, maxRequests, maxBytes),
		),
		trustStore,
		tempdir(),
		tsa.url,
		timeoutMillis,
	)

	/**
	 * [SIGNERS] signers below a new authority named [name], whose certificates name only the address [kind]. The
	 * revocation data of the authority itself and of [timestamps] is on the list of [root], which every operation
	 * needs besides.
	 */
	fun signersOf(name: String, kind: Address): List<Member> {
		val authority = pki.issue(name, root, Purpose.AUTHORITY, setOf(Address.CRL))
		return (1..SIGNERS).map { pki.issue("$name-$it", authority, addresses = setOf(kind)) }
	}

	/** A PDF that each of [signers] has signed. */
	fun signedBy(signers: List<Member>): ByteArray =
		signers.fold(LoopbackPki.unsignedPdf()) { document, signer ->
			pki.signedPdf(signer, timestamps = timestamps, document = document)
		}

	/** Answer with [body], as a server that knows its length. */
	fun HttpExchange.answer(body: ByteArray) {
		sendResponseHeaders(200, body.size.toLong())
		responseBody.write(body)
	}

	/** The requests for the revocation data of the signers, which is not on the list of [root]. */
	fun requestsForSigners(): List<String> = pki.requests.filterNot { it == "/crl/root" }

	val limited: LocalizableText = LocalizableText.of(MessageKey.WARNING_REVOCATION_DOWNLOADS_LIMITED)

	beforeTest { pki.forgetRequests() }

	test("a list serves every signature of a document, and the report has no note about limits")
		.config(timeout = LIMIT, blockingTest = true) {
			val document = signedBy(signersOf("shared-list", Address.CRL))

			val report = operations().validate(document).shouldBeRight()

			pki.requests shouldContainExactlyInAnyOrder listOf("/crl/shared-list", "/crl/root")
			report.signatures.map { it.indication } shouldContainExactly
				List(SIGNERS) { ValidationIndication.TOTAL_PASSED }
			report.notices shouldNotContain limited
		}

	test("a list that DSS rejects is downloaded once, however many certificates name it")
		.config(timeout = LIMIT, blockingTest = true) {
			val document = signedBy(signersOf("wrong-list", Address.CRL))
			pki.answerWith("/crl/wrong-list") { it.answer("no revocation list".encodeToByteArray()) }

			operations().validate(document).shouldBeRight()

			requestsForSigners() shouldContainExactly listOf("/crl/wrong-list")
		}

	test("an address that fails is asked twice, however many certificates name it")
		.config(timeout = LIMIT, blockingTest = true) {
			val document = signedBy(signersOf("missing-list", Address.CRL))
			pki.answerWith("/crl/missing-list") { it.sendResponseHeaders(404, -1) }

			operations().validate(document).shouldBeRight()

			requestsForSigners() shouldContainExactly listOf("/crl/missing-list", "/crl/missing-list")
		}

	test("a server that lets two requests time out is not asked for the other certificates")
		.config(timeout = LIMIT, blockingTest = true) {
			val document = signedBy(signersOf("slow-responder", Address.OCSP))
			pki.answerWith("/ocsp/slow-responder") { Thread.sleep(1_500) }

			val report = operations(timeoutMillis = 1_000).validate(document).shouldBeRight()

			requestsForSigners() shouldContainExactly listOf("/ocsp/slow-responder", "/ocsp/slow-responder")
			report.notices shouldNotContain limited
		}

	test("a validation sends no more requests than the limit, and the report says that some data was left out")
		.config(timeout = LIMIT, blockingTest = true) {
			val document = signedBy(signersOf("validated", Address.OCSP))

			val report = operations(maxRequests = 3).validate(document).shouldBeRight()

			pki.requests shouldHaveSize 3
			report.notices shouldContain limited
			report.signatures.count { it.indication == ValidationIndication.TOTAL_PASSED } shouldBeLessThan SIGNERS
		}

	test("an extension sends no more requests than the limit, and its result says that some data was left out")
		.config(timeout = LIMIT, blockingTest = true) {
			val document = signedBy(signersOf("extended", Address.OCSP))

			val extended = operations(maxRequests = 3).extend(document).shouldBeRight()

			pki.requests shouldHaveSize 3
			extended.annotatedWarnings.map { it.summary } shouldContain limited
			extended.revocationDataMissing shouldBe true

			pki.forgetRequests()
			val complete = operations().extend(document).shouldBeRight()
			requestsForSigners() shouldHaveSize SIGNERS
			complete.annotatedWarnings.map { it.summary } shouldNotContain limited
			complete.revocationDataMissing shouldBe false
		}

	test("a signature sends no more requests than the limit, and its result says that some data was left out")
		.config(timeout = LIMIT, blockingTest = true) {
			val signers = signersOf("signing", Address.OCSP)
			val document = signedBy(signers.drop(1))

			val signed = operations(maxRequests = 1).sign(signers.first(), document).shouldBeRight()

			pki.requests shouldHaveSize 1
			signed.annotatedWarnings.map { it.summary } shouldContain limited
		}

	test("a signature gets revocation data that is newer than its timestamp")
		.config(timeout = LIMIT, blockingTest = true) {
			val signer = signersOf("fresh", Address.OCSP).first()

			val signed = operations().sign(signer).shouldBeRight()

			requestsForSigners() shouldContainExactly listOf("/ocsp/fresh", "/ocsp/fresh")
			signed.annotatedWarnings.map { it.summary } shouldNotContain limited
			signed.annotatedWarnings.flatMap { it.affectedIds } shouldNotContain
				CertificateToken(signer.certificate).dssIdAsString
		}

	test("a list that breaks the size is given up on without its rest")
		.config(timeout = LIMIT, blockingTest = true) {
			val document = signedBy(signersOf("huge-list", Address.CRL))
			val sent = AtomicInteger()
			pki.answerWith("/crl/huge-list") { exchange ->
				exchange.sendResponseHeaders(200, 0)
				repeat(HUGE_LIST_CHUNKS) {
					exchange.responseBody.write(ByteArray(CHUNK_BYTES))
					sent.incrementAndGet()
				}
			}

			operations(maxBytes = 100_000).validate(document).shouldBeRight().notices shouldContain limited

			requestsForSigners() shouldHaveSize 1
			sent.get() shouldBeLessThan HUGE_LIST_CHUNKS
		}

	test("a list that comes a byte at a time is given up on once the time is over")
		.config(timeout = LIMIT, blockingTest = true) {
			val document = signedBy(signersOf("dripping-list", Address.CRL))
			pki.answerWith("/crl/dripping-list") { exchange ->
				exchange.sendResponseHeaders(200, 0)
				repeat((DRIPPING / DRIP).toInt()) {
					exchange.responseBody.write(0)
					exchange.responseBody.flush()
					Thread.sleep(DRIP.inWholeMilliseconds)
				}
			}

			val waited = measureTime {
				operations(maxTime = 1.seconds).validate(document).shouldBeRight().notices shouldContain limited
			}

			waited shouldBeLessThan SOON
			requestsForSigners() shouldHaveSize 1
		}

	test("a refusal that comes a byte at a time is given up on once the time is over, too")
		.config(timeout = LIMIT, blockingTest = true) {
			val document = signedBy(signersOf("dripping-refusal", Address.OCSP))
			pki.answerWith("/ocsp/dripping-refusal") { exchange ->
				exchange.sendResponseHeaders(404, 100_000)
				repeat((DRIPPING / DRIP).toInt()) {
					exchange.responseBody.write(0)
					exchange.responseBody.flush()
					Thread.sleep(DRIP.inWholeMilliseconds)
				}
			}

			val waited = measureTime {
				operations(maxTime = 1.seconds).validate(document).shouldBeRight().notices shouldContain limited
			}

			waited shouldBeLessThan SOON
			requestsForSigners() shouldHaveSize 1
		}
}) {
	private companion object {
		/** The number of signatures in a document under test. */
		const val SIGNERS = 5

		/** The size of each write of a huge answer. */
		const val CHUNK_BYTES = 64 * 1024

		/** The writes of a huge answer, far more than the buffers between server and client hold: 20 MiB. */
		const val HUGE_LIST_CHUNKS = 320

		/** The limit on a whole test. */
		val LIMIT = 60.seconds

		/** The time between two bytes of an answer that comes a byte at a time. */
		val DRIP = 50.milliseconds

		/** How long such an answer goes on, so that it ends even if nothing gives up on it. */
		val DRIPPING = 30.seconds

		/** More than a validation that gives up on an answer takes, and less than one that waits for its end. */
		val SOON = 20.seconds
	}
}
