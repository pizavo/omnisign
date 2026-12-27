package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.service.FileRenewalCheckCache
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LT
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_LTA
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel.PADES_BASELINE_T
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.RenewFileStatus.Status
import cz.pizavo.omnisign.domain.model.result.RenewalCheckCacheEntry
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication.TOTAL_PASSED
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.Indication
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.x509.aia.AIASource
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.spyk
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a document timestamp whose server nobody trusts neither helps nor harms: a renewal and an extension
 * bring the sound signatures of the document to B-LTA as if it were not there, and leave it in the file as it is. Where
 * it does no harm, as in a document that was archived with it, they go by the document as it is.
 *
 * Every run starts from the files that the one before left, as those of a scheduled renewal do, and the timestamp
 * server counts what it is asked for ([LabRenewal]). Whether a signature is protected is up to DSS's own validator, at
 * a time when the certificates of its signer and of the server that timestamped it have expired, so that only an
 * archive timestamp over the revocation data still proves it. [UntrustedTimestampServerTest] is about the timestamps by
 * the configured server, and [NeededTimestampTest] about signatures that cannot do without such a timestamp.
 */
class UntrustedDocumentTimestampTest : FunSpec({

	timeout = 6.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val others = lab.authority("Other Timestamp CA")
	val strangers = lab.authority("Strange CA")
	val trusted = arrayOf(signers to ANY, servers to ANY, others to ANY)
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)
	val other = lab.certificate("Other Timestamp Server", others, timeStamping = true)
	val signing = lab.certificate("Signature Timestamp Server", servers, timeStamping = true, until = lab.day(60))
	val ending = lab.certificate("Ending Timestamp Server", servers, timeStamping = true, until = lab.day(20))
	val strange = lab.certificate("Strange Timestamp Server", strangers, timeStamping = true)
	val brief = lab.certificate("Brief Strange Server", strangers, timeStamping = true, until = lab.day(6))
	val first = lab.certificate("A First", signers, until = lab.day(40))
	val second = lab.certificate("B Second", signers, until = lab.day(40))
	val renewal = LabRenewal(lab, { tempdir() }, *trusted)
	val trusting = LabRenewal(lab, { tempdir() }, *trusted, strangers to ANY)
	val published = lab.published.toMap()
	val resolved = ResolvedConfig.resolve(
		GlobalConfig(validation = ValidationConfig(useEuLotl = false, checkRevocation = false)), null, null,
	).shouldBeRight()

	beforeTest {
		lab.published.clear()
		lab.published.putAll(published)
	}

	val timestamped by lazy { lab.signed(first, signing, age = 5) }
	val withData by lazy {
		lab.withRevocationData(timestamped, listOf(signers, servers).map { lab.revocationList(it, age = 1) })
	}
	val archived by lazy { lab.stamped(withData, server, age = 1) }

	/** What the documents say of [tsa], which made a timestamp in them that was passed over. */
	fun passedOver(tsa: TestPki.Leaf): LocalizableText = LocalizableText.of(
		MessageKey.WARNING_TIMESTAMP_PASSED_OVER,
		tsa.certificate.subjectX500Principal.name.removePrefix("CN="),
	)

	/** What an extension said in this app's own words of the timestamps it passed over. */
	fun ArchivingResult.saidOfTimestamps(): List<LocalizableText> = annotatedWarnings.map { it.summary }
		.filter { (it as? LocalizableText.Keyed)?.key == MessageKey.WARNING_TIMESTAMP_PASSED_OVER }

	/** Whether [document] is [original] with something added at its end, so that all of the original is still in it. */
	fun extends(document: ByteArray, original: ByteArray): Boolean =
		document.size > original.size && document.copyOf(original.size).contentEquals(original)

	/**
	 * What DSS's own validator makes of the signatures in [document] 100 days from now, by the names of their signers:
	 * the verdict and the level. It trusts what [renewal] trusts, and has nothing but the document to go by. Of the
	 * certificates in it, only the one of [server] is still valid then.
	 */
	fun later(document: ByteArray): Map<String, Pair<Indication, String>> =
		lab.verdictsAt(lab.day(100), document, trusted.map { (authority) -> authority })

	/** A document with the timestamp of a server that nobody trusts, and what brings its signatures up. */
	data class Case(
		val name: String,
		val reason: RenewalReason,
		val asks: Int,
		val signedBy: List<String>,
		val document: () -> ByteArray,
	)

	listOf(
		Case("a signature at B-T below it", RenewalReason.BELOW_LT, 1, listOf("A First")) {
			lab.stamped(timestamped, strange, age = 3)
		},
		Case("a signature without a timestamp below it", RenewalReason.BELOW_LT, 2, listOf("A First")) {
			lab.stamped(lab.signed(first), strange, age = 0)
		},
		Case("an archive timestamp below it that is due", RenewalReason.TIMESTAMP_EXPIRING, 1, listOf("A First")) {
			lab.stamped(lab.stamped(withData, ending, age = 1), strange, age = 0)
		},
		Case("revocation data below it that nothing seals", RenewalReason.LT_NOT_SEALED, 1, listOf("A First")) {
			lab.stamped(withData, strange, age = 0)
		},
		Case("an archived signature below, a new one above", RenewalReason.BELOW_LT, 1, listOf("A First", "B Second")) {
			lab.signed(second, signing, document = lab.stamped(archived, strange, age = 0))
		},
		Case("a signature at B-T below, another above", RenewalReason.BELOW_LT, 1, listOf("A First", "B Second")) {
			lab.signed(second, signing, age = 1, document = lab.stamped(timestamped, strange, age = 3))
		},
	).forEach { case ->
		test("one renewal brings the document up, and the next ones leave it alone: ${case.name}") {
			val document = case.document()
			renewal.of(document, server) {
				later(document).values.all { (verdict) -> verdict == Indication.TOTAL_PASSED } shouldBe false
				assess().let { listOf(it.need, it.reason) } shouldBe listOf(RenewalNeed.NEEDED, case.reason)
				lab.requests.clear()

				val runs = List(3) { renew() }

				val rows = runs.map { (result, _) -> result.files.single() }
				withClue(rows) {
					rows.map { it.status } shouldBe listOf(Status.RENEWED, Status.SKIPPED, Status.SKIPPED)
					rows.map { row -> row.warnings.count { it == passedOver(strange).english() } } shouldBe
						listOf(1, 0, 0)
				}
				runs.map { (_, asked) -> asked } shouldBe listOf(case.asks, 0, 0)
				runs.map { (result, _) -> result.newlyLostSignatures } shouldBe listOf(0, 0, 0)
				lab.requests.toList() shouldNotContain lab.listPath(strangers)
				extends(file.readBytes(), document) shouldBe true
				later(file.readBytes()).mapValues { (_, found) -> found.first } shouldBe
					case.signedBy.associateWith { Indication.TOTAL_PASSED }
			}
		}

		test("an extension by hand reaches its level, too: ${case.name}") {
			val document = case.document()
			renewal.of(document, server) {
				val (extended, asked) = extend()

				val result = extended.shouldBeRight()
				result.achievedLevel shouldBe PADES_BASELINE_LTA
				result.fallsShortOf(PADES_BASELINE_LTA) shouldBe false
				asked shouldBe case.asks
				result.saidOfTimestamps() shouldBe listOf(passedOver(strange))
				extends(result.outputBytes, document) shouldBe true
				later(result.outputBytes).mapValues { (_, found) -> found.first } shouldBe
					case.signedBy.associateWith { Indication.TOTAL_PASSED }
			}
		}
	}

	test("a signature that has no baseline level is archived and then left alone, too") {
		val document = lab.stamped(pdfSignedAsPkcs7(first, signers.certificate, lab.blankPdf()), strange, age = 0)
		renewal.of(document, server) {
			extend().first.shouldBeRight().revocationDataMissing shouldBe false

			val runs = List(3) { renew() }

			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
				listOf(Status.RENEWED to 2, Status.SKIPPED to 0, Status.SKIPPED to 0)
			later(file.readBytes()).getValue("A First").first shouldBe Indication.TOTAL_PASSED
		}
	}

	test("the data about its server that one signature brings does not stand in for the data another one lacks") {
		val between = lab.authority("Strange Signer CA", strangers)
		val partner = lab.certificate("P Partner", between, until = lab.day(40))
		val signed = pdfSignedAsPkcs7(
			partner, between.certificate, lab.blankPdf(),
			attributes = listOf(revocationInfoArchival(lab.revocationList(strangers, age = 1))),
		)
		val document = lab.stamped(lab.signed(first, signing, age = 5, document = signed), strange, age = 3)
		renewal.of(document, server) {
			val runs = List(3) { renew() }

			withClue(runs) {
				runs.map { (result, asked) -> Triple(result.files.single().status, asked, result.newlyLostSignatures) }
					.shouldBe(
						listOf(
							Triple(Status.RENEWED, 2, 1), Triple(Status.SKIPPED, 0, 0), Triple(Status.SKIPPED, 0, 0),
						),
					)
			}
			later(file.readBytes()).getValue("A First").first shouldBe Indication.TOTAL_PASSED
			inspect().level shouldBe PADES_BASELINE_LTA
		}
	}

	test("validation counts the timestamp and names a lower level for what it covers, which the warning announces") {
		renewal.of(lab.signed(second, server, document = lab.stamped(archived, strange, age = 0)), server) {
			val warning = extend().first.shouldBeRight().saidOfTimestamps().single().english()
			renew().second shouldBe 1

			val document = file.readBytes()
			later(document) shouldBe mapOf(
				"A First" to (Indication.TOTAL_PASSED to "PAdES_BASELINE_T"),
				"B Second" to (Indication.TOTAL_PASSED to "PAdES_BASELINE_LTA"),
			)
			lab.validate(document, *trusted, online = false).signatures
				.map { Triple(it.signedBy, it.indication, it.signatureLevel) } shouldContainExactlyInAnyOrder listOf(
				Triple("A First", TOTAL_PASSED, "PAdES-BASELINE-T"),
				Triple("B Second", TOTAL_PASSED, "PAdES-BASELINE-LTA"),
			)
			warning shouldContain "a timestamp by Strange Timestamp Server"
			warning shouldContain "may therefore name a lower level for the signatures it covers"
		}
	}

	test("an archived document that is not due stays as it is, however soon such a timestamp on it ends") {
		listOf(strange, brief).forEach { tsa ->
			val document = lab.stamped(archived, tsa, age = 0)
			renewal.of(document, server) {
				val runs = List(3) { renew() }

				runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
					List(3) { Status.SKIPPED to 0 }
				file.readBytes() shouldBe document
			}
		}
	}

	/**
	 * A document that [tsa] archived with a timestamp by [strange] in it and with the data about both servers. Its
	 * signature has no timestamp of its own, so its level hangs on what the one by [tsa] covers.
	 */
	fun archivedAbove(tsa: TestPki.Leaf): ByteArray {
		val lists = listOf(signers, servers, strangers).map { lab.revocationList(it, age = 2) }
		val stamped = lab.stamped(lab.signed(first, age = 5), strange, age = 4)
		return lab.stamped(lab.withRevocationData(stamped, lists), tsa, age = 1)
	}

	test("a document that was archived with such a timestamp in it stays as it is while nothing is due") {
		val document = archivedAbove(server)
		renewal.of(document, server) {
			val runs = List(2) { renew() }

			withClue(runs) {
				runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
					List(2) { Status.SKIPPED to 0 }
			}
			file.readBytes() shouldBe document
			inspect().level shouldBe PADES_BASELINE_LTA
			extend().first.shouldBeRight().saidOfTimestamps().shouldBeEmpty()
		}
	}

	mapOf(
		"as it is" to Pair(1) { archivedAbove(ending) },
		"with a new signature above it" to Pair(2) { lab.signed(second, document = archivedAbove(ending)) },
	).forEach { (name, case) ->
		test("a document that was archived with such a timestamp in it is renewed as any other once it is due: $name") {
			val (asks, document) = case
			renewal.of(document(), server) {
				assess().reason shouldBe RenewalReason.TIMESTAMP_EXPIRING

				val runs = List(2) { renew() }

				withClue(runs) {
					runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
						listOf(Status.RENEWED to asks, Status.SKIPPED to 0)
				}
				runs.first().first.files.single().warnings shouldNotContain passedOver(strange).english()
				later(file.readBytes()).values.map { (verdict) -> verdict }.toSet() shouldBe
					setOf(Indication.TOTAL_PASSED)
			}
		}
	}

	test("a timestamp whose server is trusted is waited for while its revocation data cannot be had") {
		val document = lab.stamped(timestamped, other, age = 3)
		renewal.of(document, server) {
			lab.published.remove(lab.listPath(others))
			val runs = List(2) { renew() }

			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe List(2) { Status.ERROR to 0 }
			runs.last().first.files.single().message.shouldNotBeNull() shouldContain
				"The revocation data that the signature of A First needs"
			extend().first.shouldBeRight().saidOfTimestamps().shouldBeEmpty()

			lab.published[lab.listPath(others)] = published.getValue(lab.listPath(others))
			val (result, asked) = renew()

			result.files.single().let { it.status to it.warnings } shouldBe (Status.RENEWED to emptyList())
			asked shouldBe 1
		}
	}

	test("no timestamp is passed over while a trusted list could not be loaded") {
		val absent = File(tempdir(), "absent.xml").toURI().toString()
		renewal.of(lab.stamped(timestamped, strange, age = 3), server, trustedList = absent) {
			val (result, asked) = renew()

			result.files.single().status to asked shouldBe (Status.ERROR to 0)
			extend().first.shouldBeRight().let {
				it.achievedLevel shouldBe PADES_BASELINE_T
				it.saidOfTimestamps().shouldBeEmpty()
			}
		}
		val due = lab.stamped(lab.stamped(withData, ending, age = 1), strange, age = 0)
		renewal.of(due, server, trustedList = absent) {
			val (result, asked) = renew()

			result.files.single().status to asked shouldBe (Status.SKIPPED to 0)
		}
	}

	mapOf(
		"a signature at B-T below it" to Pair(Status.ERROR) { timestamped },
		"an archive timestamp below it that is due" to Pair(Status.SKIPPED) { lab.stamped(withData, ending, age = 1) },
	).forEach { (name, case) ->
		test("a timestamp is passed over once an issuer missing above it can be downloaded, and not before: $name") {
			val (before, document) = case
			val between = lab.authority("Strange Issuing CA", strangers)
			val remote = lab.withoutIssuers(
				lab.certificate("Remote Server", between, timeStamping = true, issuerPath = "/remote.crt"),
			)
			renewal.of(lab.stamped(document(), remote, age = 0), server) {
				val waiting = List(2) { renew() }
				waiting.map { (result, asked) -> result.files.single().status to asked } shouldBe
					List(2) { before to 0 }

				lab.published["/remote.crt"] = between.certificate.encoded
				val runs = List(2) { renew() }

				runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
					listOf(Status.RENEWED to 1, Status.SKIPPED to 0)
				runs.first().first.files.single().warnings shouldContain passedOver(remote).english()
				later(file.readBytes()).getValue("A First").first shouldBe Indication.TOTAL_PASSED
			}
		}
	}

	test("a timestamp is passed over when the address of its issuer is dead but the document holds the issuer") {
		val between = lab.authority("Gone Issuing CA", strangers)
		val gone = lab.certificate("Gone Server", between, timeStamping = true, issuerPath = "/gone.crt")
		val document = lab.stamped(lab.stamped(timestamped, gone, age = 4), lab.withoutIssuers(gone), age = 3)
		renewal.of(document, server) {
			val runs = List(2) { renew() }

			runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
				listOf(Status.RENEWED to 1, Status.SKIPPED to 0)
			later(file.readBytes()).getValue("A First").first shouldBe Indication.TOTAL_PASSED
		}
	}

	test("the issuers of strange servers are not taken from what DSS may download for the signatures") {
		val between = lab.authority("Remote Issuing CA", strangers)
		val remote = lab.withoutIssuers(
			lab.certificate("Remote Server", between, timeStamping = true, issuerPath = "/issuer.crt"),
		)
		lab.published["/issuer.crt"] = between.certificate.encoded
		val asked = mutableListOf<CertificateToken>()
		val services = spyk(lab.factory) {
			every { buildSearchAiaSource(any()) } returns AIASource {
				asked += it
				emptySet()
			}
		}
		val document = lab.stamped(withData, remote, age = 0)
		val file = File(tempdir(), "remote.pdf").apply { writeBytes(document) }

		/** Check that [operation] had the search ask for the issuer of the server. */
		suspend fun shouldSearch(operation: suspend (DssArchivingRepository) -> Unit) {
			asked.clear()
			operation(lab.archiving(*trusted, services = services))
			asked.toSet() shouldBe setOf(CertificateToken(remote.certificate))
		}

		shouldSearch {
			it.needsArchivalRenewal(file.absolutePath, resolvedConfig = resolved).shouldBeRight().need shouldBe
				RenewalNeed.NOT_NEEDED
		}
		shouldSearch {
			it.getDocumentTimestampInfo(document, resolved).shouldBeRight().level shouldBe PADES_BASELINE_LTA
		}
		LocalTestTsa.start(server.p12, lab.password).use { tsa ->
			val stamping = ResolvedConfig.resolve(
				GlobalConfig(
					validation = ValidationConfig(useEuLotl = false),
					timestampServer = TimestampServerConfig(url = tsa.url),
				),
				null, null,
			).shouldBeRight()
			shouldSearch {
				it.extendDocument(ArchivingParameters(document, "remote.pdf", PADES_BASELINE_LTA, stamping))
					.shouldBeRight().saidOfTimestamps().shouldBeEmpty()
			}
		}
	}

	test("the timestamp counts again for the next run once its server is trusted") {
		renewal.of(lab.stamped(timestamped, strange, age = 3), server) {
			renew().second shouldBe 1

			trusting.of(file.readBytes(), server) {
				val runs = List(2) { renew() }

				runs.map { (result, asked) -> result.files.single().status to asked } shouldBe
					listOf(Status.RENEWED to 1, Status.SKIPPED to 0)
				runs.first().first.files.single().warnings shouldNotContain passedOver(strange).english()
				lab.validate(file.readBytes(), *trusted, strangers to ANY, online = false).signatures.single()
					.let { it.indication to it.signatureLevel } shouldBe (TOTAL_PASSED to "PAdES-BASELINE-LTA")
			}
		}
	}

	test("a verdict on a document with such a timestamp is not kept for the runs after its server is trusted") {
		val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())
		val sealed = File(tempdir(), "sealed.pdf").apply { writeBytes(archived) }
		val stamped = File(tempdir(), "stamped.pdf").apply { writeBytes(lab.stamped(archived, brief, age = 0)) }

		listOf(sealed, stamped).forEach {
			lab.archiving(*trusted, cache = cache).needsArchivalRenewal(it.absolutePath, resolvedConfig = resolved)
				.shouldBeRight().need shouldBe RenewalNeed.NOT_NEEDED
		}

		cache.get(sealed.absolutePath).shouldNotBeNull().untrustedTimestampsPassedOver shouldBe true
		cache.get(stamped.absolutePath).shouldBeNull()
		lab.archiving(*trusted, strangers to ANY, cache = cache)
			.needsArchivalRenewal(stamped.absolutePath, resolvedConfig = resolved).shouldBeRight()
			.need shouldBe RenewalNeed.NEEDED
	}

	test("a verdict on a document with a document timestamp is not kept while nothing is trusted") {
		val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())
		val due = lab.stamped(lab.stamped(withData, ending, age = 1), strange, age = 0)
		val file = File(tempdir(), "due.pdf").apply { writeBytes(due) }

		listOf(emptyArray(), trusted).map { anchors ->
			lab.archiving(*anchors, cache = cache).needsArchivalRenewal(file.absolutePath, resolvedConfig = resolved)
				.shouldBeRight().need
		} shouldBe listOf(RenewalNeed.NOT_NEEDED, RenewalNeed.NEEDED)
	}

	test("a verdict from a version that counted such timestamps is judged again") {
		val cache = FileRenewalCheckCache(File(tempdir(), "cache.json").toPath())
		val due = File(tempdir(), "due.pdf").apply { writeBytes(archived) }
		val repository = lab.archiving(*trusted, cache = cache)
		repository.needsArchivalRenewal(due.absolutePath, resolvedConfig = resolved).shouldBeRight()
		val kept = cache.get(due.absolutePath).shouldNotBeNull()
		due.writeBytes(lab.stamped(lab.stamped(withData, ending, age = 1), strange, age = 0))
		val current = kept.copy(sizeBytes = due.length(), lastModifiedMillis = due.lastModified())

		/** What the check finds when a run left [entry]. */
		suspend fun checkedWith(entry: RenewalCheckCacheEntry): RenewalNeed {
			cache.put(due.absolutePath, entry)
			return repository.needsArchivalRenewal(due.absolutePath, resolvedConfig = resolved).shouldBeRight().need
		}

		checkedWith(current) shouldBe RenewalNeed.NOT_NEEDED
		checkedWith(current.copy(untrustedTimestampsPassedOver = false)) shouldBe RenewalNeed.NEEDED
	}

	test("a signature with a timestamp of its own by such a server stays as it was") {
		val own = lab.signed(first, strange, age = 5)
		renewal.of(lab.stamped(own, strange, age = 3), server) {
			val (result, asked) = renew()

			val row = result.files.single()
			row.status to asked shouldBe (Status.ERROR to 0)
			row.message.shouldNotBeNull() shouldContain "The signature of A First cannot be archived"
		}
	}

	test("an extension to B-T is not refused for long-term data that the timestamp alone hides") {
		renewal.of(lab.signed(second, document = lab.stamped(archived, strange, age = 0)), server) {
			val (result, asked) = extend(PADES_BASELINE_T)

			asked shouldBe 1
			result.shouldBeRight().let { it.achievedLevel to it.saidOfTimestamps() } shouldBe
				(PADES_BASELINE_T to listOf(passedOver(strange)))
		}
	}

	test("the dialog of an extension is told of the document as the extension will read it") {
		val repository = lab.archiving(*trusted)

		repository.getDocumentTimestampInfo(lab.stamped(withData, strange, age = 0), resolved).shouldBeRight()
			.let { listOf(it.level, it.containsLtData, it.hasDocumentTimestamp) } shouldBe
			listOf(PADES_BASELINE_LT, true, true)
		repository.getDocumentTimestampInfo(archived, resolved).shouldBeRight().level shouldBe PADES_BASELINE_LTA
	}
})
