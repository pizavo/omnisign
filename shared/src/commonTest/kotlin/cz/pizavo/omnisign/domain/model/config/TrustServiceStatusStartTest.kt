package cz.pizavo.omnisign.domain.model.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/**
 * Verifies that a service of a trusted list draft keeps the start of its status from the first list compiled
 * with it on, whatever file its certificate is in, and that another status, type or certificate starts anew,
 * as does a start that nobody can read or that is still to come.
 */
class TrustServiceStatusStartTest : FunSpec({

	val january = Instant.parse("2026-01-10T08:30:15.750Z")
	val june = Instant.parse("2026-06-20T10:00:00Z")
	val service = TrustServiceDraft(
		name = "Internal CA",
		typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/CA/QC",
		status = "granted",
		certificatePath = "/certs/ca.pem",
	)
	val start = TrustServiceStatusStart(service.typeIdentifier, "sha256-ca", "granted", "2026-01-10T08:30:15Z")
	val sinceJanuary = service.copy(statusStart = start)

	fun draftOf(vararg services: TrustServiceDraft) = CustomTrustedListDraft(
		name = "internal",
		trustServiceProviders = services.map {
			TrustServiceProviderDraft(name = "TSP of ${it.name}", services = listOf(it))
		},
	)

	/** What the certificate in the file at [path] identifies its service by, made up from the file's name. */
	fun identityOf(path: String) = "sha256-" + path.substringAfterLast('/').removeSuffix(".pem")

	test("a service without a start gets the given moment, in whole seconds, for what it is and the status it has") {
		draftOf(service).withStatusStarts(january, ::identityOf) shouldBe draftOf(sinceJanuary)
	}

	test("a start stays when the draft is compiled again, while a service added since gets its own") {
		val added = service.copy(name = "Internal TSA", certificatePath = "/certs/tsa.pem")

		draftOf(sinceJanuary, added).withStatusStarts(june, ::identityOf) shouldBe draftOf(
			sinceJanuary,
			added.copy(statusStart = start.copy(identity = "sha256-tsa", since = "2026-06-20T10:00:00Z")),
		)
	}

	test("a start stays when its certificate moves to another file, and not when another takes its place") {
		val moved = sinceJanuary.copy(certificatePath = "/moved/ca.pem")

		draftOf(moved).withStatusStarts(june, ::identityOf) shouldBe draftOf(moved)
		draftOf(sinceJanuary).withStatusStarts(june) { "sha256-new" } shouldBe draftOf(
			service.copy(statusStart = start.copy(identity = "sha256-new", since = "2026-06-20T10:00:00Z")),
		)
	}

	mapOf(
		"of another status" to start.copy(status = "withdrawn"),
		"of a service of another type" to start.copy(typeIdentifier = "http://uri.etsi.org/TrstSvc/Svctype/TSA/QTST"),
		"of a service with another certificate" to start.copy(identity = "sha256-other"),
		"without a readable date" to start.copy(since = "January"),
		"still to come" to start.copy(since = "2099-01-01T00:00:00Z"),
	).forEach { (kind, kept) ->
		test("a start $kind counts as none, and the status starts anew") {
			draftOf(service.copy(statusStart = kept)).withStatusStarts(june, ::identityOf) shouldBe
				draftOf(service.copy(statusStart = start.copy(since = "2026-06-20T10:00:00Z")))
		}
	}

	test("a start stays when the clock has not moved on since") {
		draftOf(sinceJanuary).withStatusStarts(january, ::identityOf) shouldBe draftOf(sinceJanuary)
	}

	test("a draft's service saved without a start reads as one that has none, and one with a start as it was saved") {
		val saved = Json.encodeToString(sinceJanuary)
		val older = """{"name":"Internal CA","typeIdentifier":"http://uri.etsi.org/TrstSvc/Svctype/CA/QC",""" +
			""""status":"granted","certificatePath":"/certs/ca.pem"}"""

		Json.decodeFromString<TrustServiceDraft>(saved) shouldBe sinceJanuary
		Json.decodeFromString<TrustServiceDraft>(older) shouldBe service
	}
})
