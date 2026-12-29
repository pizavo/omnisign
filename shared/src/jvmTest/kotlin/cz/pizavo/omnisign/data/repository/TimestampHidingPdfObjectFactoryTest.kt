package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.DSSException
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.TimestampBinary
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.PDFSignatureService
import eu.europa.esig.dss.pdf.PdfDocDssRevision
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import eu.europa.esig.dss.pdf.PdfSignatureRevision
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.x509.SignerIdentifier
import eu.europa.esig.dss.spi.x509.tsp.TSPSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.ocsp.BasicOCSPResponse
import org.bouncycastle.asn1.ocsp.OCSPResponse
import org.bouncycastle.asn1.ocsp.ResponseBytes
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.cert.X509Certificate
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies what DSS sees of a document through a [TimestampHidingPdfObjectFactory]: no document timestamp that does not
 * verify, and below the newest of the others only the validation data that was in the document when that was made. And
 * none that did not verify does after an extension of what it makes of the document
 * ([TimestampHidingPdfObjectFactory.readyToExtend]).
 */
class TimestampHidingPdfObjectFactoryTest : FunSpec({

	timeout = 2.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val signer = lab.certificate("A Signer", signers)
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)
	val lists = listOf(signers, servers).map { lab.revocationList(it, age = 1) }
	val plain = PdfBoxNativeObjectFactory()
	val signed by lazy { lab.signed(signer, age = 5) }

	/** [document] with a timestamp by [server] and nothing else. */
	fun stamped(document: ByteArray): ByteArray =
		lab.timestamped(document, lab.timestampsBy(server, lab.day(-2)), alone = true)

	/** [document] with the revocation [lists] and all certificates that are in it. */
	fun withData(document: ByteArray, lists: List<ByteArray>): ByteArray =
		lab.withViewerData(document, *lists.toTypedArray())

	/** What DSS sees in [document] through [factory], the newest first. */
	fun seen(document: ByteArray, factory: IPdfObjFactory): List<PdfRevision> =
		factory.newPAdESSignatureService().getRevisions(InMemoryDocument(document), null)

	/** What these revisions are, the validation data with the number of the revocation lists in it. */
	fun List<PdfRevision>.told(): List<String> = map {
		when (it) {
			is PdfDocDssRevision -> "${it.dssDictionary.crLs.size} lists"
			is PdfDocTimestampRevision -> "timestamp"
			else -> "signature"
		}
	}

	/** The DSS identifiers of the timestamps among these revisions. */
	fun List<PdfRevision>.timestampIds(): List<String> =
		filterIsInstance<PdfDocTimestampRevision>().map { it.timestampToken.dssIdAsString }

	lab.brokenTimestamps(server).forEach { (name, add) ->
		test("a timestamp that does not verify is not seen, and told apart from those that do: $name") {
			val broken = add(signed)
			val ids = seen(broken, plain).timestampIds()

			listOf(broken to listOf("signature"), stamped(broken) to listOf("timestamp", "signature"))
				.forAll { (document, left) ->
					val factory = TimestampHidingPdfObjectFactory(plain)
					seen(document, factory).told() shouldBe left
					factory.broken shouldBe ids.toSet()
				}
		}
	}

	test("a timestamp that verifies is seen") {
		val factory = TimestampHidingPdfObjectFactory(plain)

		seen(stamped(signed), factory).told() shouldBe listOf("timestamp", "signature")
		factory.broken.shouldBeEmpty()
	}

	val other = lab.certificate("Other Server", servers, timeStamping = true)

	/** [document] with a timestamp by [other], which brought its certificate. */
	fun stampedByOther(document: ByteArray): ByteArray =
		lab.timestamped(document, lab.timestampsBy(other, lab.day(-3)), alone = true)

	/** [document] with a timestamp by [server] that came without its certificate. */
	fun certless(document: ByteArray): ByteArray =
		lab.timestamped(document, lab.timestampsBy(server, lab.day(-1)), alone = true).withoutCertificates()

	/** The certificate that DSS takes for that of the server that made the newest timestamp among these revisions. */
	fun List<PdfRevision>.server(): X509Certificate? = filterIsInstance<PdfDocTimestampRevision>().first()
		.timestampToken.candidatesForSigningCertificate.theBestCandidate?.certificateToken?.certificate

	mapOf<String, () -> ByteArray>(
		"a signature" to { signed.withAnotherCertificate(server.certificate) },
		"the timestamp of a signature" to { lab.signed(signer, server, age = 5) },
		"a timestamp in what a signature signs" to { lab.signedAfterTimestamp(signer, server, age = 5) },
		"another timestamp" to { stamped(signed) },
		"a timestamp on a document without a signature" to { stamped(lab.blankPdf()) },
		"the validation data" to { signed.withValidationData("Certs", server.certificate.encoded) },
		"the validation data of one signature" to
			{ signed.withValidationData("Cert", server.certificate.encoded, signature = "A1".repeat(20)) },
		"an OCSP answer" to { signed.withValidationData("OCSPs", lab.ocspResponse(signer, signers, server)) },
		"an OCSP answer in the timestamp of a signature" to {
			lab.signed(signer, other, age = 5).withOcspAnswerInTimestamp(lab.ocspResponse(signer, signers, server))
		},
		"an OCSP answer in another timestamp" to
			{ stampedByOther(lab.blankPdf()).withOcspAnswer(lab.ocspResponse(signer, signers, server)) },
		"an OCSP answer above the timestamp of a document without a signature" to
			{ stampedByOther(lab.blankPdf()).withValidationData("OCSPs", lab.ocspResponse(signer, signers, server)) },
	).forEach { (name, holding) ->
		test("a timestamp without a certificate is seen when one it names did sign it, and only then: in $name") {
			val document = holding()
			val genuine = TimestampHidingPdfObjectFactory(plain)
			seen(certless(document), genuine).server() shouldBe server.certificate
			(genuine.broken + genuine.unattributed).shouldBeEmpty()

			val misnamed = lab.withMisnamedTimestamp(document, server)
			val factory = TimestampHidingPdfObjectFactory(plain)
			seen(misnamed, factory).told() shouldBe seen(document, plain).told()
			factory.broken shouldBe setOf(seen(misnamed, plain).timestampIds().first())
			factory.unattributed.shouldBeEmpty()
		}
	}

	/**
	 * What becomes of the only timestamp of [document] when these certificates are [trusted]: whether it is seen,
	 * whether nobody can judge it, and which certificate DSS takes for that of its server.
	 */
	fun judged(document: ByteArray, vararg trusted: TestPki.Leaf): Triple<Boolean, Boolean, X509Certificate?> {
		val factory = TimestampHidingPdfObjectFactory(plain) { trusted.map { CertificateToken(it.certificate) } }
		val isSeen = "timestamp" in seen(document, factory).told()
		factory.broken shouldHaveSize if (isSeen) 0 else 1
		factory.broken shouldContainAll factory.unattributed
		return Triple(
			isSeen, factory.unattributed.isNotEmpty(), if (isSeen) seen(document, factory).server() else null,
		)
	}
	val broken = Triple(false, false, null)
	val unattributed = Triple(false, true, null)

	/** A certificate that somebody else wrote with the name and the number of that of [server], for this [key]. */
	fun copied(key: KeyPair): TestPki.Leaf = lab.certificate(
		"Timestamp Server", lab.authority("Timestamp CA"), timeStamping = true, key = key,
		serialNumber = server.certificate.serialNumber,
	)

	test("the certificate a timestamp names can be one that the configuration trusts") {
		judged(certless(signed), signers, server) shouldBe Triple(true, false, server.certificate)
		judged(lab.withMisnamedTimestamp(signed, server), signers, server) shouldBe broken
	}

	test("a timestamp counts by the certificate of its server beside a copy with another key, in whichever order") {
		val copy = copied(lab.newKey())

		judged(certless(signed), copy, server) shouldBe Triple(true, false, server.certificate)
		judged(certless(signed), server, copy) shouldBe Triple(true, false, server.certificate)
	}

	test("a timestamp counts by the certificate that its server states beside a copy with the same key") {
		val copy = copied(lab.keyOf(server))

		judged(certless(signed), copy, server) shouldBe Triple(true, false, server.certificate)
		judged(certless(signed), server, copy) shouldBe Triple(true, false, server.certificate)
		listOf(arrayOf(copy), arrayOf(copy, copied(lab.newKey())), arrayOf(copied(lab.newKey()), copy)).forAll {
			judged(certless(signed), *it) shouldBe Triple(true, false, copy.certificate)
		}
	}

	test("nobody can judge a timestamp while no certificate with the digest that it states is known") {
		val copy = copied(lab.newKey())
		val misnamed = lab.withMisnamedTimestamp(signed, server)

		listOf(certless(signed), misnamed).forAll {
			judged(it, signers, other) shouldBe unattributed
			judged(it, copy) shouldBe unattributed
		}
		judged(stamped(signed).withoutCertificates().withAnotherCertificate(copy.certificate)) shouldBe unattributed
		listOf(arrayOf(copy, server), arrayOf(server, copy)).forAll { judged(misnamed, *it) shouldBe broken }
	}

	test("one that was made for other data does not verify, whoever made it") {
		val madeForOther = lab.brokenTimestamps(server).getValue("made for something else")(signed)

		judged(madeForOther.withoutCertificates()) shouldBe broken
	}

	test("a certificate that came into the document after a timestamp does not make it count, unless it is trusted") {
		listOf(
			certless(signed).withValidationData("Certs", server.certificate.encoded),
			stampedByOther(certless(signed).withValidationData("Certs", server.certificate.encoded)),
			lab.timestamped(certless(signed), lab.timestampsBy(server, lab.day(0)), alone = true),
		).forAll { document ->
			val ids = seen(document, plain).timestampIds()
			val factory = TimestampHidingPdfObjectFactory(plain)

			seen(document, factory).timestampIds() shouldBe ids.dropLast(1)
			factory.unattributed shouldBe setOf(ids.last())
			seen(document, TimestampHidingPdfObjectFactory(plain) { setOf(CertificateToken(server.certificate)) })
				.timestampIds() shouldBe ids
		}
	}

	test("one that is to be hidden is not seen either, but not told of as one that does not verify") {
		val document = stamped(stamped(signed))
		val (newer, older) = seen(document, plain).timestampIds()

		listOf(newer to older, older to newer).forAll { (hidden, left) ->
			val factory = TimestampHidingPdfObjectFactory(plain, setOf(hidden))
			seen(document, factory).timestampIds() shouldBe listOf(left)
			factory.broken.shouldBeEmpty()
		}
	}

	test("those of all documents that were read with it are told of") {
		val factory = TimestampHidingPdfObjectFactory(plain)
		val documents = lab.brokenTimestamps(server).values.take(2).map { it(signed) } + signed

		documents.forEach { seen(it, factory) }

		factory.broken shouldBe documents.flatMap { seen(it, plain).timestampIds() }.toSet()
	}

	/** [document] with a timestamp on it that is none, as it holds the signature of [signed]. */
	fun withoutTimestamp(document: ByteArray): ByteArray {
		val signature = (seen(signed, plain).single() as PdfSignatureRevision).cms.derEncoded
		return lab.timestamped(document, TSPSource { _, _ -> TimestampBinary(signature) }, alone = true)
	}

	mapOf<String, Pair<List<String>, (ByteArray) -> ByteArray>>(
		"a timestamp" to Pair(emptyList(), ::stamped),
		"a signature" to Pair(listOf("signature")) { lab.signed(signer, document = it) },
		"something that DSS cannot read" to Pair(emptyList(), ::withoutTimestamp),
	).forEach { (name, case) ->
		val (left, sealed) = case

		/** [document] with something on it that claims to cover all that ever comes after it. */
		fun add(document: ByteArray): ByteArray = sealed(document).withClaimedLength(more = 1_000_000)

		test("data that came after a timestamp does not stand below it for what claims to cover it: $name") {
			listOf(signed to listOf("signature"), stamped(signed) to listOf("timestamp", "signature"))
				.forAll { (claimed, below) ->
					val document = withData(stamped(add(claimed)), lists)

					seen(document, plain).told().dropWhile { it != "timestamp" } shouldContain "2 lists"
					seen(document, TimestampHidingPdfObjectFactory(plain)).told() shouldBe
						listOf("2 lists", "timestamp") + left + below
				}
		}

		test("data that a timestamp covers stays below it, and what came later does not: $name") {
			val document = withData(stamped(add(withData(signed, lists.take(1)))), lists)

			seen(document, plain).told().dropWhile { it != "timestamp" } shouldContain "2 lists"
			seen(document, TimestampHidingPdfObjectFactory(plain)).told().distinct() shouldBe
				listOf("2 lists", "timestamp", "1 lists", "signature")
		}
	}

	test("nor does it when the claim ends within that data") {
		val claiming = stamped(signed)
		val covered = stamped(claiming)
		val documents = (covered.size..withData(covered, lists).size step 200).map { end ->
			withData(stamped(claiming.withClaimedLength(more = end - claiming.size)), lists)
		}

		documents.map { seen(it, plain).told() }.toSet() shouldBe setOf(
			listOf("2 lists", "timestamp", "timestamp", "signature"),
			listOf("2 lists", "timestamp", "timestamp", "2 lists", "signature"),
		)
		documents.forAll { document ->
			seen(document, TimestampHidingPdfObjectFactory(plain)).told() shouldBe
				listOf("2 lists", "timestamp", "signature")
		}
	}

	/**
	 * [plain] with services that read what [instead] makes of each document, and add the password they get for it to
	 * [passwords].
	 */
	fun replacing(
		passwords: MutableList<String?> = mutableListOf(),
		instead: (DSSDocument) -> DSSDocument,
	): IPdfObjFactory = object : IPdfObjFactory by plain {
		override fun newPAdESSignatureService(): PDFSignatureService {
			val service = plain.newPAdESSignatureService()
			return object : PDFSignatureService by service {
				override fun getRevisions(document: DSSDocument, pwd: CharArray?): List<PdfRevision> {
					passwords += pwd?.concatToString()
					return service.getRevisions(instead(document), pwd)
				}
			}
		}
	}

	/** [plain] with services that hand each document they are to read to [read] first, with its password as above. */
	fun reading(passwords: MutableList<String?> = mutableListOf(), read: (DSSDocument) -> Unit): IPdfObjFactory =
		replacing(passwords) { it.also(read) }

	test("a document without such claims is seen as it is, and only read again with data above and below a timestamp") {
		val held = withData(signed, lists.take(1))
		val renewed = withData(stamped(held), lists)

		listOf(
			signed to 1, stamped(signed) to 1, held to 1, stamped(held) to 1,
			withData(stamped(signed), lists) to 1, renewed to 2, stamped(renewed) to 1,
		).forEach { (document, times) ->
			var reads = 0
			val left = seen(document, TimestampHidingPdfObjectFactory(reading { reads++ })).told()

			withClue(left) {
				left shouldBe seen(document, plain).told()
				reads shouldBe times
			}
		}
	}

	test("the data stays where DSS puts it when the document cannot be read as it was") {
		val claiming = stamped(signed).withClaimedLength(more = 1_000_000)
		val document = withData(stamped(claiming), lists)
		var reads = 0
		val factory = TimestampHidingPdfObjectFactory(
			reading { if (reads++ == 1) throw DSSException("The document is not accessible") },
		)

		seen(document, factory).told() shouldBe listOf("2 lists", "timestamp", "2 lists", "signature")
		reads shouldBe 2
	}

	test("a timestamp whose certificate is missing does not count when the document cannot be read as it was") {
		val document = certless(signed.withValidationData("Certs", server.certificate.encoded))
		var reads = 0
		val factory = TimestampHidingPdfObjectFactory(
			reading { if (reads++ == 1) throw DSSException("The document is not accessible") },
		)

		seen(document, factory).told() shouldNotContain "timestamp"
		factory.unattributed shouldBe seen(document, plain).timestampIds().toSet()
	}

	/** This OCSP [answer] with [certificate], whatever that is, in place of the certificates in it. */
	fun withAnswerCertificate(answer: ByteArray, certificate: ASN1Encodable): ByteArray {
		val response = OCSPResponse.getInstance(answer)
		val basic = BasicOCSPResponse.getInstance(response.responseBytes.response.octets)
		val changed = BasicOCSPResponse(
			basic.tbsResponseData, basic.signatureAlgorithm, basic.signature, DERSequence(certificate),
		)
		return OCSPResponse(
			response.responseStatus, ResponseBytes(response.responseBytes.responseType, DEROctetString(changed)),
		).encoded
	}

	/** A certificate for a key of an algorithm that nobody knows. */
	val odd by lazy {
		X509v3CertificateBuilder(
			X500Name("CN=Odd CA"), BigInteger.TEN, lab.day(-10), lab.day(100), X500Name("CN=Odd"),
			SubjectPublicKeyInfo(AlgorithmIdentifier(ASN1ObjectIdentifier("1.2.3.4.5.6")), byteArrayOf(1, 2, 3)),
		).build(JcaContentSignerBuilder("SHA256withRSA").build(signers.privateKey)).toASN1Structure()
	}

	mapOf<String, () -> ASN1Encodable>("something else" to { ASN1Integer(1) }, "a strange certificate" to { odd })
		.forEach { (name, unusable) ->
			test("an OCSP answer with $name for a certificate counts for none, and the other answers do") {
				val answer = withAnswerCertificate(lab.ocspResponse(signer, signers, signers), unusable())
				val holding = certless(signed).withOcspAnswer(answer)

				listOf(
					certless(holding) to emptyList<String>(),
					certless(stampedByOther(holding).withOcspAnswer(lab.ocspResponse(signer, signers, server))) to
						listOf("timestamp", "timestamp"),
				).forAll { (document, left) ->
					val factory = TimestampHidingPdfObjectFactory(plain)

					seen(document, factory).told() shouldBe left + "signature"
					factory.unattributed shouldBe factory.broken
				}
			}
		}

	test("the certificates in a document are looked for only when one of a timestamp may say that it does not count") {
		val madeForOther = lab.brokenTimestamps(server).values.first()(signed)
		listOf(
			stamped(signed) to (1 to 0), madeForOther.withoutCertificates() to (1 to 0), certless(signed) to (2 to 1),
		).forAll { (document, expected) ->
			var reads = 0
			var asked = 0
			val factory = TimestampHidingPdfObjectFactory(reading { reads++ }) {
				emptySet<CertificateToken>().also { asked++ }
			}
			seen(document, factory)

			reads to asked shouldBe expected
		}
	}

	test("the certificates in a document are looked for with the password that it was opened with") {
		val passwords = mutableListOf<String?>()

		TimestampHidingPdfObjectFactory(reading(passwords) {}).newPAdESSignatureService()
			.getRevisions(InMemoryDocument(certless(signed)), "secret".toCharArray())

		passwords shouldBe listOf("secret", "secret")
	}

	test("a search among many certificates ends once the document has taken too long") {
		val revision = seen(certless(signed), plain).filterIsInstance<PdfDocTimestampRevision>().single()
		val certificates = List(1_000) { CertificateToken(signers.certificate) }
		val source = ServerCertificateSource(revision.timestampToken) { certificates }

		source.getBySignerIdentifier(SignerIdentifier()).shouldBeEmpty()
		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run {
				source.getBySignerIdentifier(SignerIdentifier())
			}
		}
	}

	/** What [TimestampHidingPdfObjectFactory.readyToExtend] makes of [document]. */
	fun ready(document: ByteArray): ByteArray =
		TimestampHidingPdfObjectFactory(plain).also { seen(document, it) }.readyToExtend(document)

	test("a document is extended as it is when a timestamp in it only lacks a certificate or names another one") {
		listOf(certless(signed), lab.withMisnamedTimestamp(stamped(signed), server)).forAll { ready(it) shouldBe it }
	}

	mapOf(
		"a space" to " ", "a tab" to "\t", "a carriage return" to "\r", "a line feed" to "\n", "a line break" to "\r\n",
	).forEach { (name, next) ->
		test("a timestamp made for the document and $name does not verify once the document is extended") {
			val document = lab.withEarlyTimestamp(signed, server, next)
			val foreseen = document + next.encodeToByteArray()
			seen(foreseen, TimestampHidingPdfObjectFactory(plain)).told() shouldBe listOf("timestamp", "signature")

			repeat(20) {
				val extended = ready(document) + next.encodeToByteArray()

				extended.copyOf(document.size) shouldBe document
				extended.drop(document.size).forAll { it.toInt().toChar() shouldBeIn " \t\r\n".toList() }
				seen(extended, TimestampHidingPdfObjectFactory(plain)).told() shouldBe listOf("signature")
			}
		}
	}

	test("an extension tries each blank once, and ends with an error when a timestamp verifies with every one") {
		val document = lab.withEarlyTimestamp(signed, server, " ")
		val tried = mutableListOf<ByteArray>()
		val factory = TimestampHidingPdfObjectFactory(
			replacing { read ->
				check(tried.size < 100) { "Nothing ends the search for blanks" }
				val bytes = read.openStream().use { it.readBytes() }
				if (bytes.size == document.size) return@replacing read
				tried += bytes
				InMemoryDocument(document + ' '.code.toByte())
			},
		)
		seen(document, factory).told() shouldBe listOf("signature")

		shouldThrow<DSSException> { factory.readyToExtend(document) }

		tried.map { it[document.size].toInt().toChar() } shouldContainExactlyInAnyOrder " \t\r\n".toList()
	}

	test("nobody can foresee what comes after a document with a timestamp that does not verify") {
		val document = lab.brokenTimestamps(server).values.first()(signed)

		List(10) { ready(document).toHexString() }.toSet() shouldHaveSize 10
	}

	test("a document whose timestamps verify is extended as it is, also when they are hidden") {
		val document = stamped(signed)
		val hidden = seen(document, plain).timestampIds().toSet()

		listOf(signed to emptySet(), document to emptySet(), document to hidden).forEach { (read, hides) ->
			val factory = TimestampHidingPdfObjectFactory(plain, hides).also { seen(read, it) }

			factory.readyToExtend(read) shouldBeSameInstanceAs read
		}
	}
})
