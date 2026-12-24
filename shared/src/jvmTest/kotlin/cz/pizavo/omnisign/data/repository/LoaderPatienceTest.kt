package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.LoopbackPki.Address
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.error.TimestampFailureKind
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.service.http.commons.CommonsDataLoader
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import org.apache.hc.client5.http.utils.DateUtils
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.measureTime
import kotlin.time.toJavaInstant

/**
 * Verifies that no answer of a server holds up an operation: how long a [ProxyAuthDataLoader] pauses before it
 * sends a request a second time, how many redirects it follows, and what a user learns when a timestamp server
 * has no time for the request.
 *
 * Every address is on a loopback server. The limits on time are far above what a passing test needs, and far
 * below what the server asks for.
 */
class LoaderPatienceTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }

	val root = pki.root("root")
	val signer = pki.issue("signer", root, addresses = setOf(Address.OCSP, Address.CRL))
	val trustStore = FileTrustStore(tempdir().toPath())
	beforeSpec {
		trustStore.add(TrustScope.Global, root.certificate.encoded, TrustedCertificateType.ANY).shouldBeRight()
	}

	val factory = DssServiceFactory(mockk<CredentialStore>(relaxed = true))
	val operations =
		DocumentOperations(factory, trustStore, tempdir(), "${pki.url}/timestamps", LONG_TIMEOUT_MILLIS)

	/** A loader as [DssServiceFactory] sets them up, that waits [timeoutMillis] for an answer. */
	fun loader(timeoutMillis: Int = LONG_TIMEOUT_MILLIS): CommonsDataLoader =
		ProxyAuthDataLoader().apply { DssServiceFactory.applyTimeout(this, timeoutMillis) }

	/** Answer [path] with [status], asking for the pause [retryAfter] unless it is `null`. */
	fun busyAt(path: String, retryAfter: String?, status: Int = 503) = pki.answerWith(path) { exchange ->
		retryAfter?.let { exchange.responseHeaders.add("Retry-After", it) }
		exchange.sendResponseHeaders(status, -1)
	}

	/** Answer the first request for [path] with a `503` that asks for the pause [retryAfter], and the next with `ok`. */
	fun busyOnceAt(path: String, retryAfter: String?) {
		val requests = AtomicInteger()
		pki.answerWith(path) { exchange ->
			if (requests.incrementAndGet() == 1) {
				retryAfter?.let { exchange.responseHeaders.add("Retry-After", it) }
				exchange.sendResponseHeaders(503, -1)
			} else {
				val body = "ok".encodeToByteArray()
				exchange.sendResponseHeaders(200, body.size.toLong())
				exchange.responseBody.write(body)
			}
		}
	}

	beforeTest { pki.forgetRequests() }

	test("a server that asks for a long pause, or names a distant date, is not asked a second time")
		.config(timeout = LIMIT, blockingTest = true) {
			val pauses = listOf("6", "3600", "${Long.MAX_VALUE}", "Fri, 01 Jan 2100 12:00:00 GMT")
			pauses.forEachIndexed { index, retryAfter ->
				withClue(retryAfter) {
					listOf(429, 503).forEach { status ->
						busyAt("/busy/$index/$status", retryAfter, status)
						val waited = measureTime {
							shouldThrow<DSSExternalResourceException> { loader().get("${pki.url}/busy/$index/$status") }
								.message shouldContain "HTTP status code : $status"
						}
						waited shouldBeLessThan AT_ONCE
						pki.requests.count { it == "/busy/$index/$status" } shouldBe 1
					}
				}
			}
		}

	test("a request that is posted is not sent a second time either after a long pause")
		.config(timeout = LIMIT, blockingTest = true) {
			busyAt("/busy/post", "3600")

			measureTime {
				shouldThrow<DSSExternalResourceException> { loader().post("${pki.url}/busy/post", byteArrayOf(1)) }
			} shouldBeLessThan AT_ONCE

			pki.requests shouldContainExactly listOf("/busy/post")
		}

	test("a server that asks for a short pause, or for none, is asked a second time after it")
		.config(timeout = LIMIT, blockingTest = true) {
			mapOf("2" to 2.seconds, null to 1.seconds, "0" to 1.seconds).forEach { (retryAfter, pause) ->
				withClue(retryAfter) {
					busyOnceAt("/busy/once/$retryAfter", retryAfter)

					measureTime {
						loader().get("${pki.url}/busy/once/$retryAfter").decodeToString() shouldBe "ok"
					} shouldBeGreaterThanOrEqualTo pause
				}
			}
		}

	test("a loader makes no pause that is longer than its own timeout")
		.config(timeout = LIMIT, blockingTest = true) {
			busyOnceAt("/busy/impatient", "3")

			measureTime {
				shouldThrow<DSSExternalResourceException> {
					loader(timeoutMillis = 2_000).get("${pki.url}/busy/impatient")
				}
			} shouldBeLessThan AT_ONCE

			pki.requests shouldContainExactly listOf("/busy/impatient")
		}

	test("interrupting the thread of an operation ends the pause at once")
		.config(timeout = LIMIT, blockingTest = true) {
			busyAt("/busy/cancelled", "5")
			val interrupted = CompletableFuture<Boolean>()
			val caller = thread(isDaemon = true) {
				runCatching { loader().get("${pki.url}/busy/cancelled") }
				interrupted.complete(Thread.currentThread().isInterrupted)
			}
			while (caller.state != Thread.State.TIMED_WAITING || pki.requests.isEmpty()) Thread.sleep(10)

			measureTime {
				caller.interrupt()
				interrupted.get(LIMIT.inWholeSeconds, TimeUnit.SECONDS) shouldBe true
			} shouldBeLessThan AT_ONCE
			pki.requests shouldContainExactly listOf("/busy/cancelled")
		}

	test("a loader follows five redirects and no more")
		.config(timeout = LIMIT, blockingTest = true) {
			(1..6).forEach { left ->
				pki.answerWith("/moved/$left") { exchange ->
					exchange.responseHeaders.add("Location", if (left == 1) "/there" else "/moved/${left - 1}")
					exchange.sendResponseHeaders(302, -1)
				}
			}
			pki.answerWith("/there") { exchange ->
				exchange.sendResponseHeaders(200, 2)
				exchange.responseBody.write("ok".encodeToByteArray())
			}

			loader().get("${pki.url}/moved/5").decodeToString() shouldBe "ok"

			pki.forgetRequests()
			shouldThrow<DSSExternalResourceException> { loader().get("${pki.url}/moved/6") }
			pki.requests shouldHaveSize 6
		}

	test("the loader of the timestamps, and those of the revocation data, do not wait for a busy server")
		.config(timeout = LIMIT, blockingTest = true) {
			val anchors = listOf(DataLoaderTimeoutTest.trustAnchor(root.token))
			val verifier = factory.buildValidationCertificateVerifier(operations.config, anchors).verifier
			val timestamps = factory.buildTspSource(
				TimestampServerConfig(url = "${pki.url}/timestamps", timeout = LONG_TIMEOUT_MILLIS)
			)
			listOf("/timestamps", "/ocsp/root", "/crl/root").forEach { busyAt(it, "3600") }

			measureTime {
				runCatching { timestamps.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32)) }
				runCatching { verifier.ocspSource.getRevocationToken(signer.token, root.token) }
				runCatching { verifier.crlSource.getRevocationToken(signer.token, root.token) }
			} shouldBeLessThan AT_ONCE

			pki.requests shouldContainExactly listOf("/timestamps", "/ocsp/root", "/crl/root")
		}

	test("a signature that needs a timestamp says that the server is busy, and until when")
		.config(timeout = LIMIT, blockingTest = true) {
			val until = Instant.fromEpochSeconds((Clock.System.now() + 2.days).epochSeconds)
			busyAt("/timestamps", httpDate(until))

			val error = operations.sign(signer, level = SignatureLevel.PADES_BASELINE_T).shouldBeLeft()

			error.shouldBeInstanceOf<SigningError.TimestampError>()
			error.text shouldBe
				LocalizableText.of(MessageKey.TIMESTAMP_SERVER_BUSY_UNTIL, "${pki.url}/timestamps", "$until")
		}

	test("an extension that needs a timestamp says that the server is busy, which stops a renewal run")
		.config(timeout = LIMIT, blockingTest = true) {
			busyAt("/timestamps", retryAfter = null, status = 429)

			val error = operations.extend(pki.signedPdf(signer)).shouldBeLeft()

			error.shouldBeInstanceOf<ArchivingError.TimestampFailed>()
			error.kind shouldBe TimestampFailureKind.BUSY
			error.text shouldBe LocalizableText.of(MessageKey.TIMESTAMP_SERVER_BUSY, "${pki.url}/timestamps")
		}
}) {
	companion object {
		/** The timeout of a loader whose timeout is not under test, in milliseconds. */
		private const val LONG_TIMEOUT_MILLIS = 20_000

		/** The limit on a whole test. */
		private val LIMIT = 60.seconds

		/** More than an answer without a pause takes, and less than the shortest pause that must not be made. */
		private val AT_ONCE = 2.5.seconds

		/** [time] as an HTTP header writes a date. */
		private fun httpDate(time: Instant): String = DateUtils.formatStandardDate(time.toJavaInstant())
	}
}
