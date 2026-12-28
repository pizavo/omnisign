package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.TimestampBinary
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.aia.AIASource
import eu.europa.esig.dss.spi.x509.revocation.crl.CRLSource
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies which timestamps of a document count as [UntrustedTimestamp]s and what is said of them. Those that do not
 * verify are left out before, as in an extension ([TimestampHidingPdfObjectFactoryTest]).
 */
class UntrustedTimestampTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val strangers = lab.authority("Strange CA")
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)
	val strange = lab.certificate("Strange Server", strangers, timeStamping = true)
	val stranger = lab.certificate("Stranger Server", strangers, timeStamping = true)
	val signer = lab.certificate("A Signer", signers)
	val plain = PdfBoxNativeObjectFactory()

	/** The certificates about which a verifier was to download something. DSS would hide it if a source failed. */
	val asked = mutableListOf<CertificateToken>()

	/** The verifier of a configuration that trusts [trusted]. It downloads nothing, but notes what it was [asked]. */
	fun verifierOf(vararg trusted: TestPki.Leaf) = CommonCertificateVerifier().apply {
		setTrustedCertSources(
			CommonTrustedCertificateSource().apply {
				trusted.forEach { addCertificate(CertificateToken(it.certificate)) }
			},
		)
		aiaSource = AIASource { certificate -> emptySet<CertificateToken>().also { asked += certificate } }
		crlSource = CRLSource { certificate, _ -> null.also { asked += certificate } }
	}

	/** What is known of the servers in [pdf], read with [factory], for somebody who trusts [trusted]. */
	fun trustIn(
		pdf: ByteArray,
		vararg trusted: TestPki.Leaf,
		factory: IPdfObjFactory = TimestampHidingPdfObjectFactory(plain),
	): TimestampTrust = readTimestampTrust(pdf, verifierOf(*trusted), { emptySet() }, factory)

	/** The timestamps in [pdf] whose servers somebody who trusts [trusted] does not trust. */
	fun untrustedIn(
		pdf: ByteArray,
		vararg trusted: TestPki.Leaf,
		factory: IPdfObjFactory = TimestampHidingPdfObjectFactory(plain),
	) = trustIn(pdf, *trusted, factory = factory).untrusted

	/** The certificates of [leaves] as DSS holds them. */
	fun tokens(vararg leaves: TestPki.Leaf) = leaves.map { CertificateToken(it.certificate) }

	/** A document signed with a timestamp by [strange], and then with one by [server] and two by servers of nobody. */
	val document by lazy {
		listOf(strange to 4, server to 3, strange to 2, stranger to 1)
			.fold(lab.signed(signer, strange, age = 5)) { bytes, (tsa, age) -> lab.stamped(bytes, tsa, age) }
	}

	test("the document timestamps that lead to nothing trusted are found, and no signature's") {
		val found = untrustedIn(document, signers, servers)

		found.map { it.server } shouldBe listOf("Stranger Server", "Strange Server", "Strange Server")
		found.ids() shouldHaveSize 3
		found.first().certificates shouldBe tokens(stranger, strangers)
		found.map { it.isNewest } shouldBe listOf(true, false, false)
		untrustedIn(document, signers, servers, strangers).shouldBeEmpty()
		untrustedIn(lab.signed(signer, strange), signers).shouldBeEmpty()
	}

	/** The document timestamps in [pdf], the newest first. */
	fun timestampsIn(pdf: ByteArray) =
		PDFDocumentValidator(InMemoryDocument(pdf)).apply { setPdfObjFactory(plain) }
			.revisions.filterIsInstance<PdfDocTimestampRevision>().map { it.timestampToken }

	/** [signed] with another comment after its header, so that its signature does not verify. */
	fun changed(signed: ByteArray): ByteArray {
		val comment = signed.indexOf('\n'.code.toByte()) + 2
		return signed.copyOf().also { it[comment] = (it[comment] + 1).toByte() }
	}

	/** The issuer of [remote], which no document holds. */
	val issuing = lab.authority("Remote Issuing CA", strangers)
	val remote = lab.withoutIssuers(
		lab.certificate("Remote Server", issuing, timeStamping = true, issuerPath = "/remote.crt"),
	)
	val lists by lazy { listOf(signers, servers, strangers, issuing).map { lab.revocationList(it, age = 4) } }

	/** A server of [issuing] that is trusted no more than [remote], and comes with the certificates above it. */
	val chained = lab.certificate("Chained Server", issuing, timeStamping = true)

	/** [document] signed by [signer], whose signature brings the data about the strange servers. */
	fun signedWithData(document: ByteArray): ByteArray =
		pdfSignedAsPkcs7(signer, signers.certificate, document, attributes = listOf(revocationInfoArchival(lists[2])))

	test("one under a timestamp that counts does no harm while every signature has the data about its server") {
		val signed = lab.signed(signer, age = 6)
		val stamped = lab.stamped(signed, strange, age = 5)
		val withData = lab.withRevocationData(stamped, lists)
		val covered = lab.stamped(withData, server, age = 3)
		val copy = TimestampBinary(timestampsIn(covered).first().encoded)
		val underCopy = lab.timestamped(withData, TSPSource { _, _ -> copy })
		val others = lab.withRevocationData(lab.stamped(signed, server, age = 5), lists)
		val forger = server.copy(privateKey = strange.privateKey)
		val answer = lab.ocspResponse(strange, strangers, strangers, made = lab.day(-4), asOf = lab.day(-4))
		val underChained = lab.stamped(signed, chained, age = 5)
		val besideIssuer = lab.stamped(lab.signed(signer, stranger, age = 6), lab.withoutIssuers(strange), age = 5)
		val responder = lab.certificate("Strange Responder", strangers, ocspSigning = true, noCheck = false)
		val delegated = lab.ocspResponse(strange, strangers, responder, made = lab.day(-4), asOf = lab.day(-4))

		val documents = listOf(
			Triple("covered", covered, null),
			Triple(
				"covered before the data",
				lab.withRevocationData(lab.stamped(stamped, server, age = 4), lists),
				null,
			),
			Triple(
				"covered, with an OCSP answer about the server",
				lab.stamped(lab.withRevocationData(stamped, lists.take(2), listOf(answer)), server, age = 3),
				null,
			),
			Triple(
				"covered, with the data about each authority above the server",
				lab.stamped(lab.withRevocationData(underChained, lists), server, age = 3),
				null,
			),
			Triple(
				"covered, without its issuer, which came with a signature",
				lab.stamped(lab.withRevocationData(besideIssuer, lists), server, age = 3),
				null,
			),
			Triple("covered by one in doubt", lab.stamped(withData, remote, age = 3), null),
			Triple("covered, with the copy of a timestamp between", lab.stamped(underCopy, server, age = 2), null),
			Triple("covered, with another on top", lab.stamped(covered, stranger, age = 2), "Stranger Server"),
			Triple(
				"covered, but over no signature",
				lab.stamped(lab.signed(signer, document = lab.stamped(lab.blankPdf(), strange)), server, age = 0),
				null,
			),
			Triple(
				"covered, but over a signature that does not verify",
				lab.stamped(lab.stamped(changed(signed), strange, age = 5), server, age = 4),
				null,
			),
			Triple("not covered", withData, "Strange Server"),
			Triple("covered by strangers alone", lab.stamped(withData, strange, age = 3), "Strange Server"),
			Triple("covered by the copy of a timestamp", underCopy, "Strange Server"),
			Triple(
				"covered by one that names the trusted server without its key",
				lab.stampedByAnyone(withData, forger, lab.day(-3)),
				"Strange Server",
			),
			Triple(
				"covered, without the data",
				lab.stamped(lab.withRevocationData(stamped, lists.take(2)), server, age = 3),
				"Strange Server",
			),
			Triple(
				"covered, without the data about the authority above the server",
				lab.stamped(lab.withRevocationData(underChained, lists - lists[2]), server, age = 3),
				"Chained Server",
			),
			Triple(
				"covered, without the data about the responder that answered about the server",
				lab.stamped(lab.withRevocationData(stamped, lists.take(2), listOf(delegated)), server, age = 3),
				"Strange Server",
			),
			Triple("on top, with the data", lab.stamped(others, strange, age = 3), "Strange Server"),
		) + mapOf(
			"covered, with the data in the one signature" to Pair(signedWithData(lab.blankPdf()), null),
			"covered, with the data in the first signature alone" to
				Pair(lab.signed(signer, age = 6, document = signedWithData(lab.blankPdf())), "Strange Server"),
			"covered, with the data in the second signature alone" to Pair(signedWithData(signed), "Strange Server"),
		).map { (name, case) ->
			val uncovered = lab.stamped(case.first, strange, age = 5)
			Triple(name, lab.stamped(uncovered, server, age = 4, alone = true), case.second)
		}

		documents.map { (name, pdf) -> name to untrustedIn(pdf, signers, servers).map { it.server }.toSet() } shouldBe
			documents.map { (name, _, harmful) -> name to setOfNotNull(harmful) }
	}

	test("nothing is downloaded to find out whether the document has that data") {
		val withData = lab.withRevocationData(lab.stamped(lab.signed(signer, age = 6), remote, age = 5), lists)
		val given = tokens(issuing, strangers).toSet()
		asked.clear()

		val trust = readTimestampTrust(
			lab.stamped(withData, server, age = 3), verifierOf(signers, servers), { given }, plain,
		)

		trust.untrusted.map { it.server } shouldBe listOf("Remote Server")
		asked.shouldBeEmpty()
	}

	test("a server is found out through a certificate that only a signature or its timestamp holds") {
		val between = lab.authority("Issuing CA", servers)
		val alone = lab.withoutIssuers(lab.certificate("Lone Server", between, timeStamping = true))
		val beside = lab.certificate("Beside Server", between, timeStamping = true)
		val within = lab.certificate("B Within", between)

		untrustedIn(lab.stamped(lab.signed(signer), alone), servers).map { it.server } shouldBe listOf("Lone Server")
		listOf(lab.signed(signer, beside), lab.signed(within)).forEach {
			untrustedIn(lab.stamped(it, alone), servers).shouldBeEmpty()
		}
	}

	test("the document is read with the PDF object factory that is given") {
		val some = untrustedIn(document, signers, servers).filter { it.server == "Strange Server" }.ids()
		val factory = TimestampHidingPdfObjectFactory(plain, some)

		untrustedIn(document, signers, servers, factory = factory).map { it.server } shouldBe listOf("Stranger Server")
	}

	test("none of them is the newest when a server that somebody trusts made a newer one") {
		untrustedIn(lab.stamped(document, server, age = 0), signers, servers).map { it.isNewest } shouldBe
			listOf(false, false, false)
	}

	test("a timestamp that claims to cover more than the document holds is none of them, and hides no newest one") {
		val claiming = lab.stamped(lab.signed(signer), stranger, age = 2).withClaimedLength(more = 1_000_000)

		untrustedIn(claiming, signers, servers).shouldBeEmpty()
		untrustedIn(lab.stamped(claiming, strange, age = 1), signers, servers).map { it.server to it.isNewest }
			.shouldBe(listOf("Strange Server" to true))
	}

	test("only what the original lacks counts as added to it, whatever length a timestamp in it claims") {
		val original = lab.stamped(lab.signed(signer), stranger, age = 2).withClaimedLength(more = 100)
		val extended = lab.stamped(original, strange, age = 1)

		val found = untrustedIn(extended, signers, servers, factory = plain)

		found.map { it.server }.toSet() shouldBe setOf("Stranger Server", "Strange Server")
		found.addedTo(original, plain).map { it.server } shouldBe listOf("Strange Server")
		found.addedTo(extended, plain).shouldBeEmpty()
	}

	test("only the certificates that came with a timestamp are told apart as brought by it") {
		val bare = lab.withoutIssuers(strange)
		val beside = lab.stamped(lab.stamped(lab.signed(signer), stranger, age = 2), bare, age = 1)

		val (newest, older) = untrustedIn(beside, signers, servers)

		newest.certificates to newest.brought shouldBe (tokens(strange, strangers) to tokens(strange))
		older.certificates to older.brought shouldBe (tokens(stranger, strangers) to tokens(stranger, strangers))
	}

	test("a timestamp is by the authority of a server with the same certificate or an issuer in common") {
		val (crossed, crossedToo) = listOf(servers, signers).map { lab.copiesBy(it, strangers).single() }
		val twin = lab.authority("Strange CA")
		val copy = lab.certificate("Strange Server", twin, timeStamping = true)

		/** Whether a timestamp with [certificates] is by the authority of a server known by [known]. */
		fun isSame(certificates: List<CertificateToken>, known: List<CertificateToken>): Boolean =
			UntrustedTimestamp("T-1", "Server", certificates, certificates, isNewest = true).isByAuthorityOf(known)

		listOf(
			tokens(strange) to tokens(strange),
			tokens(strange, strangers) to tokens(stranger, strangers),
			tokens(strange, strangers) to tokens(stranger),
			tokens(strange) to tokens(stranger, strangers),
			tokens(crossed) to tokens(crossedToo),
		).map { (certificates, known) -> isSame(certificates, known) } shouldBe List(5) { true }
		listOf(
			tokens(strange) to tokens(stranger),
			tokens(strange, strangers) to tokens(server, servers),
			tokens(copy, twin) to tokens(strange, strangers),
			tokens(strange) to emptyList(),
		).map { (certificates, known) -> isSame(certificates, known) } shouldBe List(4) { false }
	}

	test("who trusts the servers is settled unless an issuer is missing that has an address, or nothing is trusted") {
		/** The untrusted servers in [pdf] for who trusts [trusted], and whether it is known of all who trusts them. */
		fun found(pdf: ByteArray, vararg trusted: TestPki.Leaf): Pair<List<String>, Boolean> =
			trustIn(pdf, *trusted).let { trust -> trust.untrusted.map { it.server } to trust.isSettled }

		val all = listOf("Stranger Server", "Strange Server", "Strange Server")
		found(document, signers, servers) shouldBe (all to true)
		found(document, servers, strangers) shouldBe (emptyList<String>() to true)
		found(lab.stamped(lab.signed(signer), strange, age = 0), signers, servers) shouldBe
			(listOf("Strange Server") to true)
		found(lab.stamped(document, remote, age = 0), signers, servers) shouldBe (all to false)
		found(document) shouldBe (emptyList<String>() to false)
		found(lab.signed(signer, strange)) shouldBe (emptyList<String>() to true)
	}

	test("nothing is known of a document that cannot be read, so all its timestamps count") {
		trustIn("no document".encodeToByteArray(), signers) shouldBe TimestampTrust.UNKNOWN
		TimestampTrust.UNKNOWN.passedOverWith(emptySet()).shouldBeEmpty()
	}

	test("a signature needs the timestamps that alone are from before its certificate expired") {
		val expired = lab.certificate("E Expired", signers, until = lab.day(-3))
		val valid = lab.signed(signer, age = 6)

		/** The signers in [pdf] who need the untrusted timestamps in it, and how many are passed over for that. */
		fun inNeedIn(pdf: ByteArray): Pair<Int, Int> = trustIn(pdf, signers, servers)
			.let { it.signaturesInNeedOf(it.untrusted.ids()).size to it.passedOverWith(emptySet()).size }

		inNeedIn(lab.stamped(lab.signed(expired, age = 6, document = valid), strange, age = 5)) shouldBe (1 to 0)
		inNeedIn(lab.stamped(lab.stamped(lab.signed(expired, age = 6), strange, age = 5), stranger, age = 4)) shouldBe
			(1 to 0)
		listOf(
			lab.stamped(valid, strange, age = 5),
			lab.stamped(lab.signed(expired, server, age = 6), strange, age = 5),
			lab.stamped(lab.stamped(lab.signed(expired, age = 6), server, age = 5), strange, age = 4),
			lab.stamped(lab.signed(expired, age = 6), strange, age = 2),
			lab.signed(expired, age = 6, document = lab.stamped(valid, strange, age = 5)),
		).map { inNeedIn(it) } shouldBe List(5) { 0 to 1 }
	}

	test("timestamps that a signature needs lack only a seal, and stay in sight, with the data about their servers") {
		val expired = lab.certificate("E Expired", signers, until = lab.day(-3))
		val other = lab.certificate("Other Server", lab.authority("Other CA"), timeStamping = true)
		val (needing, valid) = listOf(expired, signer)
			.map { lab.stamped(lab.signed(it, age = 6), strange, age = 5) }
		val withData = lab.withRevocationData(needing, lists)
		val (above, below, belowBroken) = listOf(
			signedWithData(lab.signed(expired, age = 6)),
			lab.signed(expired, age = 6, document = signedWithData(lab.blankPdf())),
			lab.signed(expired, age = 6, document = signedWithData(lab.blankPdf()).withoutCertificates()),
		).map { lab.stamped(it, strange, age = 5) }

		listOf(
			withData, lab.stamped(withData, stranger, age = 4), above, below,
			needing, belowBroken, lab.withRevocationData(needing, lists.take(2)), lab.stamped(withData, other, age = 4),
			lab.stamped(withData, server, age = 2), lab.withRevocationData(valid, lists),
		).map { trustIn(it, signers, servers) }.map { trust ->
			trust.lackOnlySeal to trust.passedOverWith(lost = trust.signaturesInNeedOf(trust.untrusted.ids())).size
		} shouldBe List(4) { true to 0 } + listOf(1, 1, 1, 2, 0, 1).map { false to it }
	}

	test("a signature that does not verify needs no timestamp") {
		val expired = lab.certificate("E Expired", signers, until = lab.day(-3))
		val signed = lab.signed(expired, age = 6)

		listOf(signed, changed(signed)).map { lab.stamped(it, strange, age = 5) }
			.map { trustIn(it, signers).passedOverWith(emptySet()).size } shouldBe listOf(0, 1)
	}

	test("each server is named once") {
		untrustedIn(document, signers, servers).warnings() shouldBe
			listOf("Stranger Server", "Strange Server")
				.map { LocalizableText.of(MessageKey.WARNING_TIMESTAMP_PASSED_OVER, it) }
	}

	test("a warning that only counts timestamps says nothing new when all it counts were named as added") {
		val found = untrustedIn(document, signers, servers)
		val counted = LocalizableText.of(MessageKey.WARNING_TIMESTAMP_UNTRUSTED, "3 timestamps")
		val named = found.warningsOfAdded().map { AnnotatedWarning(it) }

		found.warningsOfAdded() shouldBe listOf("Stranger Server", "Strange Server")
			.map { LocalizableText.of(MessageKey.WARNING_TIMESTAMP_SERVER_UNTRUSTED, it) }
		val counting = listOf(found.ids(), found.ids() + "T-other", emptySet())
			.map { AnnotatedWarning(counted, it.toList()) }
		(counting + named).map(found::saysMoreThan) shouldBe listOf(true, false, false, false, false)
		emptyList<UntrustedTimestamp>().saysMoreThan(AnnotatedWarning(counted, found.ids().toList())) shouldBe false
	}

	test("only the hidden timestamps are missing from what DSS sees of the document") {
		val untrusted = untrustedIn(document, signers, servers)

		/** What DSS sees of the document: its revisions, the servers of its timestamps and its signatures. */
		fun seen(hidden: Set<String>) =
			PDFDocumentValidator(InMemoryDocument(document))
				.apply { setPdfObjFactory(TimestampHidingPdfObjectFactory(plain, hidden)) }
				.let { validator ->
					val stamps = validator.revisions.filterIsInstance<PdfDocTimestampRevision>()
					Triple(
						validator.revisions.size,
						stamps.map {
							it.timestampToken.candidatesForSigningCertificate.theBestCandidate.certificateToken
						},
						validator.signatures.size,
					)
				}

		val (revisions, stamps, signatures) = seen(emptySet())
		stamps.toSet() shouldBe tokens(strange, server, stranger).toSet()
		seen(untrusted.ids()) shouldBe Triple(revisions - 3, tokens(server), signatures)
		seen(setOf(untrusted.first().id)).let { (left, others) -> left to others.toSet() } shouldBe
			(revisions - 1 to tokens(strange, server).toSet())
	}
})
