package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.cades.CAdESUtils
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Encoding
import org.bouncycastle.asn1.ASN1GeneralizedTime
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.BEROctetString
import org.bouncycastle.asn1.BERSequence
import org.bouncycastle.asn1.BERSet
import org.bouncycastle.asn1.BERTaggedObject
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.DERTaggedObject
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.asn1.DLSequence
import org.bouncycastle.asn1.esf.CrlOcspRef
import org.bouncycastle.asn1.esf.OcspIdentifier
import org.bouncycastle.asn1.esf.OcspListID
import org.bouncycastle.asn1.esf.OcspResponsesID
import org.bouncycastle.asn1.ocsp.ResponderID
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Verifies which parts of an ASN.1 object [Asn1WorkEstimate] counts, wherever and however they are written, and
 * that it comes to an end with any bytes.
 */
class Asn1WorkEstimateTest : FunSpec({

	/** What the estimate says of [part], as DER unless [encoding] says otherwise. */
	fun time(part: ASN1Encodable, encoding: String = ASN1Encoding.DER): Duration =
		Asn1WorkEstimate(part.toASN1Primitive().getEncoded(encoding)).time

	/** A name with [count] accents over one letter. */
	fun accents(count: Int, accent: String = "\u0301") = DERUTF8String("a" + accent.repeat(count) + "b")

	/** A list of [count] things that an identifier tells apart. */
	fun identified(count: Int) = Array<ASN1Encodable>(count) {
		DERSequence(arrayOf<ASN1Encodable>(ASN1ObjectIdentifier("1.2.3.$it"), DEROctetString(byteArrayOf(1))))
	}

	/** A sequence that holds [part] alone. */
	fun sequence(part: ASN1Encodable) = DERSequence(part)

	test("what honest documents hold counts for nothing") {
		LoopbackPki().use { pki ->
			val root = pki.root("root")
			val signer = pki.issue("signer", root)
			val costly = CostlyDocuments()
			Asn1WorkEstimate(root.certificate.encoded).time shouldBe Duration.ZERO
			Asn1WorkEstimate(signer.certificate.encoded).time shouldBe Duration.ZERO
			Asn1WorkEstimate(costly.trustAnchor).time shouldBe Duration.ZERO
			Asn1WorkEstimate(costly.signatureFile(timestamps = 1)).time shouldBe Duration.ZERO
		}
		time(DERUTF8String("Nguye\u0302\u0303n Thi\u0323 Minh Khai")) shouldBe Duration.ZERO
		time(DERUTF8String("Příliš žluťoučký kůň ".repeat(1_000))) shouldBe Duration.ZERO
		time(DERUTF8String("株式会社".repeat(1_000))) shouldBe Duration.ZERO
		time(ASN1ObjectIdentifier("2.25.329800735698586629295641978511506172918")) shouldBe Duration.ZERO
	}

	test("the time for accents grows with the square of how many follow one another") {
		time(accents(32)) shouldBe Duration.ZERO
		time(accents(33)) shouldBe 10.89.microseconds
		time(accents(1_000)) shouldBe 10.milliseconds
		time(accents(2_000)) shouldBe 40.milliseconds
	}

	test("each row of accents counts by itself") {
		time(DERUTF8String(("a" + "\u0301".repeat(1_000)).repeat(3))) shouldBe 30.milliseconds
		time(DERUTF8String(("a" + "\u0301".repeat(20)).repeat(100))) shouldBe Duration.ZERO
	}

	test("every character that Java may move in a name is an accent") {
		listOf("\u0301", "\u0316", "\u20DD", "\u0B3E", "\uFF9E", "\uFF9F", "\u0316\uFF9E", "\uD834\uDD65").forEach {
			withClue(it.map { character -> character.code.toString(16) }) {
				val count = it.codePointCount(0, it.length)
				time(accents(1_000 / count, accent = it)) shouldBe 10.milliseconds
			}
		}
		listOf("a", "é", " ", "株", "\uFF9D", "\uFFA0").forEach {
			withClue(it) { time(accents(1_000, accent = it)) shouldBe Duration.ZERO }
		}
	}

	test("the time for an identifier grows with the square of its length") {
		time(CostlyDocuments.identifierOf(32)) shouldBe Duration.ZERO
		time(CostlyDocuments.identifierOf(33)) shouldBe 8.712.microseconds
		time(CostlyDocuments.identifierOf(1_000)) shouldBe 8.milliseconds
		time(CostlyDocuments.identifierOf(2_000)) shouldBe 32.milliseconds
	}

	test("the longest identifiers in use, those of certificate templates, count for next to nothing") {
		val template = "1.3.6.1.4.1.311.21.8" + ".16777215".repeat(5) + ".255" + ".16777215".repeat(2)

		time(ASN1ObjectIdentifier(template)) shouldBe 12.168.microseconds
	}

	test("each identifier counts by itself, also one among the alternative names of a certificate") {
		val identifier = CostlyDocuments.identifierOf(1_000)

		time(DERSequence(arrayOf<ASN1Encodable>(identifier, sequence(identifier)))) shouldBe 16.milliseconds
		time(GeneralNames(GeneralName(GeneralName.registeredID, identifier))) shouldBe 8.milliseconds
		time(DERTaggedObject(false, 7, identifier)) shouldBe Duration.ZERO
	}

	test("the time for things that an identifier tells apart grows with the cube of their number") {
		time(DERSequence(identified(32))) shouldBe Duration.ZERO
		time(DERSequence(identified(33))) shouldBe 359.37.microseconds
		time(DERSequence(identified(100))) shouldBe 10.milliseconds
		time(DERSequence(identified(200))) shouldBe 80.milliseconds
		time(DERTaggedObject(false, 0, DERSequence(identified(100)))) shouldBe 10.milliseconds
	}

	test("references that begin with a digest, or with the algorithm that made it, count like such things") {
		val digest = DEROctetString(ByteArray(32))
		val algorithm = DERSequence(ASN1ObjectIdentifier("1.2.3"))

		/** A list of [count] references that hold [parts]. */
		fun references(count: Int, vararg parts: ASN1Encodable) =
			DERSequence(Array<ASN1Encodable>(count) { DERSequence(arrayOf(*parts)) })

		time(references(32, digest)) shouldBe Duration.ZERO
		time(references(100, digest)) shouldBe 10.milliseconds
		time(references(100, algorithm, digest)) shouldBe 10.milliseconds
		time(references(100, sequence(sequence(algorithm)))) shouldBe 10.milliseconds
		Asn1WorkEstimate(
			BERSequence(Array<ASN1Encodable>(100) { BERSequence(BEROctetString(ByteArray(32), 16)) }).encoded
		).time shouldBe 10.milliseconds
	}

	/** An attribute of a signature, of this [type] and with these [values]. */
	fun attribute(type: ASN1ObjectIdentifier, vararg values: ASN1Encodable) =
		DERSequence(arrayOf(type, DERSet(arrayOf(*values))))

	/** [count] references to OCSP answers without a digest, in lists of [length] each. */
	fun answers(count: Int, length: Int): DERSequence {
		val answer = OcspIdentifier(ResponderID(X500Name("CN=responder")), ASN1GeneralizedTime("20260101120000Z"))
		return DERSequence(
			List(count) { OcspResponsesID(answer) }.chunked(length)
				.map { CrlOcspRef(null, OcspListID(it.toTypedArray()), null) }.toTypedArray<ASN1Encodable>()
		)
	}

	/** The attributes that refer to certificates or revocation data, signed or not. */
	val referring = listOf("2.12", "2.47", "2.21", "2.22", "2.44", "2.45")
		.map { ASN1ObjectIdentifier("1.2.840.113549.1.9.16.$it") }

	test("the references of a signature count together, however it spreads them over lists and attributes") {
		val (first, second) = referring

		time(attribute(first, answers(32, length = 1))) shouldBe Duration.ZERO
		time(attribute(first, answers(33, length = 1))) shouldBe 359.37.microseconds
		time(attribute(first, answers(100, length = 1))) shouldBe 10.milliseconds
		time(attribute(first, answers(100, length = 10))) shouldBe 10.milliseconds
		time(attribute(first, answers(100, length = 100))) shouldBe 20.milliseconds
		time(DERSet(arrayOf(attribute(first, answers(60, 1)), attribute(first, answers(40, 1))))) shouldBe
			10.milliseconds
		time(DERSet(arrayOf(attribute(first, answers(60, 1)), attribute(second, answers(40, 1))))) shouldBe
			10.milliseconds
	}

	test("references count in every attribute that refers to certificates or revocation data, and in no other") {
		referring.forEach { type ->
			withClue(type) { time(attribute(type, answers(100, length = 1))) shouldBe 10.milliseconds }
		}
		time(attribute(ASN1ObjectIdentifier("1.2.3"), answers(100, length = 1))) shouldBe Duration.ZERO
	}

	test("a reference by a digest counts once, also when its digest is cut into pieces") {
		/** The attribute with [count] references by [digest], each in a list of its own. */
		fun digests(count: Int, digest: ASN1Encodable) = attribute(
			referring.first(),
			DERSequence(Array<ASN1Encodable>(count) { sequence(DERTaggedObject(true, 0, sequence(sequence(digest)))) }),
		)

		time(digests(100, DEROctetString(ByteArray(20)))) shouldBe 10.milliseconds
		time(digests(100, BEROctetString(ByteArray(20), 10)), ASN1Encoding.BER) shouldBe 10.milliseconds
		time(digests(1, BEROctetString(ByteArray(40), 1)), ASN1Encoding.BER) shouldBe Duration.ZERO
	}

	test("the parts of a name count like things that an identifier tells apart, and those of an honest name do not") {
		time(CostlyDocuments.nameOf(32)) shouldBe Duration.ZERO
		time(CostlyDocuments.nameOf(33)) shouldBe 359.37.microseconds
		time(CostlyDocuments.nameOf(100)) shouldBe 10.milliseconds
		time(ResponderID(CostlyDocuments.nameOf(100))) shouldBe 10.milliseconds
		time(X500Name("CN=Joe+SERIALNUMBER=1,OU=one,OU=two,O=three,L=four,ST=five,C=CZ")) shouldBe Duration.ZERO
	}

	/** Stands for a timestamp in an attribute of its own. */
	val timestamp = attribute(PKCSObjectIdentifiers.id_aa_signatureTimeStampToken, DEROctetString(ByteArray(10_000)))

	/** [count] such attributes and [others] of other kinds, as a signature holds them. */
	fun attributes(count: Int, others: Int = 0) =
		DERSet(Array<ASN1Encodable>(count) { timestamp } + identified(others))

	test("the time for timestamps among the attributes grows with their number, their size and all attributes") {
		/** What it takes to read the [bytes] of [count] timestamps so often that all attributes are in order. */
		fun sorting(count: Int, attributes: Int, bytes: Int = count * timestamp.encoded.size) =
			(2 * count * attributes * 12L * (count - 1) * bytes).nanoseconds

		time(attributes(1)) shouldBe Duration.ZERO
		time(attributes(2)) shouldBe sorting(2, attributes = 2)
		time(attributes(4)) shouldBe sorting(4, attributes = 4)
		time(attributes(2, others = 6)) shouldBe sorting(2, attributes = 8)
		val open = BERSequence(arrayOf(PKCSObjectIdentifiers.id_aa_signatureTimeStampToken, BERSet(DERSequence())))
		time(BERSet(arrayOf(open, open)), ASN1Encoding.BER) shouldBe
			sorting(2, attributes = 2, bytes = 2 * open.encoded.size)
	}

	test("a timestamp among many other attributes counts as well") {
		time(attributes(0, others = 100)) shouldBe 10.milliseconds
		time(attributes(1, others = 31)) shouldBe Duration.ZERO
		time(attributes(1, others = 99)) shouldBe 10.milliseconds + (2 * 100 * 30 * 100 * 100).nanoseconds
	}

	test("every kind of timestamp counts") {
		CAdESUtils.getTimestampOids().forEach { type ->
			val kind = attribute(type, DEROctetString(ByteArray(10_000)))
			withClue(type) {
				time(DERSet(arrayOf(kind, kind))) shouldBe (2 * 2 * 2 * 12 * 2 * kind.encoded.size).nanoseconds
			}
		}
	}

	test("certificates that lie side by side in a signature are no references") {
		val certificates = DERSet(Array<ASN1Encodable>(100) { sequence(sequence(ASN1Integer(it.toLong()))) })
		val untagged = DERTaggedObject(false, 0, certificates)

		time(untagged) shouldBe Duration.ZERO
	}

	test("the members of a set count whatever they are") {
		time(DERSet(Array<ASN1Encodable>(100) { ASN1Integer(it.toLong()) })) shouldBe 10.milliseconds

		val empty = byteArrayOf(0x30, 0x81.toByte(), 0)
		val header = byteArrayOf(0x31, 0x82.toByte(), 1, 0x2C)
		Asn1WorkEstimate((1..100).fold(header) { set, _ -> set + empty }).time shouldBe 10.milliseconds
	}

	test("other lists do not count, however long they are") {
		time(DERSequence(Array<ASN1Encodable>(1_000) { ASN1Integer(it.toLong()) })) shouldBe Duration.ZERO
		time(DERSequence(Array<ASN1Encodable>(1_000) { DERSequence(ASN1Integer(it.toLong())) })) shouldBe Duration.ZERO
		time(DERSequence(Array<ASN1Encodable>(1_000) { DERSequence() })) shouldBe Duration.ZERO
		time(DERSequence(Array<ASN1Encodable>(1_000) { ASN1ObjectIdentifier("1.2.3.$it") })) shouldBe Duration.ZERO
	}

	test("a number longer than any key has takes for ever, wherever it lies") {
		/** A number of [bytes] bytes. */
		fun number(bytes: Int) = ASN1Integer(ByteArray(bytes) { 1 })

		time(sequence(number(2_048))) shouldBe Duration.ZERO
		time(sequence(number(2_049))) shouldBe Duration.INFINITE
		time(DERSequence(arrayOf<ASN1Encodable>(number(2_049), accents(1_000)))) shouldBe Duration.INFINITE
		time(sequence(DEROctetString(sequence(number(2_049))))) shouldBe Duration.INFINITE
		time(sequence(DEROctetString(number(2_048)))) shouldBe Duration.ZERO
		time(sequence(DEROctetString(number(2_049)))) shouldBe Duration.INFINITE
		time(BEROctetString(arrayOf(DEROctetString(number(2_049)))), ASN1Encoding.BER) shouldBe Duration.INFINITE
		time(sequence(DERTaggedObject(false, 0, number(2_049)))) shouldBe Duration.INFINITE
		time(sequence(DERTaggedObject(false, 1, number(2_049)))) shouldBe Duration.INFINITE
	}

	test("what only looks like a long number counts for nothing") {
		val number = ASN1Integer(ByteArray(2_049) { 1 })

		time(sequence(DEROctetString(number.encoded + byteArrayOf(0)))) shouldBe Duration.ZERO
		time(sequence(DERBitString(sequence(number).encoded))) shouldBe Duration.ZERO
		time(sequence(DERTaggedObject(false, 2, number))) shouldBe Duration.ZERO
		time(DERTaggedObject(true, 0, DERTaggedObject(false, 1, number))) shouldBe Duration.ZERO
	}

	test("what several parts take adds up") {
		time(DERSequence(arrayOf<ASN1Encodable>(accents(1_000), DERSequence(identified(100))))) shouldBe 20.milliseconds
	}

	test("a part counts wherever it lies and however it is written") {
		val part = accents(1_000)
		mapOf<String, ByteArray>(
			"in sequences" to sequence(sequence(part)).encoded,
			"in a set" to DERSet(part).encoded,
			"under a tag" to DERTaggedObject(true, 1, part).encoded,
			"under a tag of two bytes" to DERTaggedObject(true, 1_000, part).encoded,
			"in an octet string" to sequence(DEROctetString(sequence(part))).encoded,
			"in an octet string without a length" to BERSequence(DEROctetString(sequence(part))).encoded,
			"in sequences without a length" to BERSequence(BERSequence(part)).encoded,
			"under a tag that ends with a zero" to DERTaggedObject(true, 128, part).encoded,
			"under a tag without a length" to BERTaggedObject(true, 1, part).encoded,
			"after a sequence without a length" to
				BERSequence(arrayOf<ASN1Encodable>(BERSequence(ASN1Integer(1)), part)).encoded,
			"in an octet string cut into pieces" to
				BERSequence(BEROctetString(sequence(part).encoded, 100)).encoded,
			"in a piece of an octet string cut into pieces" to
				BERSequence(BEROctetString(sequence(BEROctetString(sequence(part).encoded, 100)).encoded, 90)).encoded,
			"after an octet string cut into pieces" to
				BERSequence(arrayOf<ASN1Encodable>(BEROctetString(ByteArray(300), 100), part)).encoded,
			"in a sequence of sequences with a length" to
				BERSequence(DLSequence(arrayOf<ASN1Encodable>(BERSequence(ASN1Integer(1)), part))).encoded,
		).forEach { (name, bytes) -> withClue(name) { Asn1WorkEstimate(bytes).time shouldBe 10.milliseconds } }
	}

	test("the bytes of a key, of a number or of an octet string that holds no object do not count") {
		val name = accents(1_000).encoded
		time(sequence(DERBitString(sequence(accents(1_000)).encoded))) shouldBe Duration.ZERO
		time(sequence(ASN1Integer(name))) shouldBe Duration.ZERO
		time(sequence(DEROctetString(name))) shouldBe Duration.ZERO
	}

	test("what follows the object does not count") {
		val object1 = sequence(ASN1Integer(1)).encoded
		Asn1WorkEstimate(object1 + ByteArray(100) + accents(1_000).encoded).time shouldBe Duration.ZERO
	}

	test("the estimate comes to an end with any bytes") {
		val whole = BERSequence(BEROctetString(sequence(accents(100)).encoded, 50)).encoded
		whole.indices.forEach { Asn1WorkEstimate(whole.copyOf(it)).time }
		mapOf(
			"nothing" to byteArrayOf(),
			"a tag alone" to byteArrayOf(0x30),
			"a long tag without an end" to byteArrayOf(0x3F, -1, -1),
			"a length without its bytes" to byteArrayOf(0x30, 0x84.toByte(), 1),
			"a length past the end" to byteArrayOf(0x30, 5, 2, 1, 1),
			"a length past every array" to byteArrayOf(0x30, 0x88.toByte(), -1, -1, -1, -1, -1, -1, -1, -1, 0),
			"text without a length" to byteArrayOf(0x0C, 0x80.toByte(), 0, 0),
			"text that is cut short" to accents(99).encoded.let { it.copyOf(it.size - 1) },
			"sequences without an end" to ByteArray(200_000) { if (it % 2 == 0) 0x30 else 0x80.toByte() },
			"octet strings without an end" to ByteArray(200_000) { if (it % 2 == 0) 0x24 else 0x80.toByte() },
		).forEach { (name, bytes) -> withClue(name) { Asn1WorkEstimate(bytes).time shouldBe Duration.ZERO } }
	}

	test("sequences that lie in one another too deeply for BouncyCastle are left out, and what follows them is not") {
		/** [part] within [depth] sequences. */
		fun nested(depth: Int, part: ASN1Encodable) = (1..depth).fold(part) { inner, _ -> DERSequence(inner) }

		time(nested(60, accents(1_000))) shouldBe 10.milliseconds
		time(nested(70, accents(1_000))) shouldBe Duration.ZERO
		time(DERSequence(arrayOf(nested(70, accents(1_000)), accents(2_000)))) shouldBe 40.milliseconds
	}

	test("objects in octet strings lie in one another as well") {
		/** An octet string that holds a sequence of [part]. */
		fun octets(part: ASN1Encodable) = DEROctetString(sequence(part))

		time((1..64).fold<Int, ASN1Encodable>(octets(accents(1_000))) { inner, _ -> sequence(inner) }) shouldBe
			Duration.ZERO
		time((1..60).fold<Int, ASN1Encodable>(octets(accents(1_000))) { inner, _ -> sequence(inner) }) shouldBe
			10.milliseconds
		time((1..40).fold<Int, ASN1Encodable>(accents(1_000)) { inner, _ -> octets(inner) }) shouldBe Duration.ZERO
		time((1..20).fold<Int, ASN1Encodable>(accents(1_000)) { inner, _ -> octets(inner) }) shouldBe 10.milliseconds
	}

	test("no more than two octet strings in pieces that lie in one another are put together") {
		/** A sequence in [count] octet strings that each hold the next one and are each cut into pieces. */
		fun inPieces(count: Int) = (1..count).fold(sequence(accents(1_000)).encoded) { inner, _ ->
			BERSequence(BEROctetString(inner, 100)).encoded
		}

		Asn1WorkEstimate(inPieces(2)).time shouldBe 10.milliseconds
		Asn1WorkEstimate(inPieces(3)).time shouldBe Duration.ZERO
	}

	test("octet strings in pieces that lie in one another take no longer than their size") {
		val nested = (1..12).fold<Int, ASN1Encodable>(sequence(ASN1Integer(1))) { inner, _ ->
			sequence(BEROctetString(inner.toASN1Primitive().encoded, 1_000))
		}

		time(nested, ASN1Encoding.BER) shouldBe Duration.ZERO
	}
})
