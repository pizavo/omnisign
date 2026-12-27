package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.TrustSearch.Finding
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import eu.europa.esig.dss.spi.x509.aia.AIASource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.bouncycastle.asn1.x509.BasicConstraints
import java.security.KeyPair
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that [TrustSearch] calls a chain untrusted only when it knows all that stands above the certificate and none
 * of it is trusted, whichever of several issuers DSS would pick, and that it asks no address unless an issuer is
 * missing.
 */
class TrustSearchTest : FunSpec({

	timeout = 1.minutes.inWholeMilliseconds

	val lab = autoClose(RevocationLab { tempdir() })
	val root = lab.authority("Root CA")
	val between = lab.authority("Issuing CA", root)
	val anchor = lab.authority("Trusted CA")
	val stranger = lab.authority("Strange CA")
	val leaf = lab.certificate("Server", between, timeStamping = true)
	val remote = lab.certificate("Remote Server", between, timeStamping = true, issuerPath = "/between.crt")

	/** The certificates whose addresses were asked. */
	val asked = mutableListOf<CertificateToken>()

	beforeTest { asked.clear() }

	/** The certificate of this as DSS holds it. */
	fun TestPki.Leaf.token() = CertificateToken(certificate)

	/** A search in a document that holds [held], by somebody who trusts [trusted] and gets [downloads] at addresses. */
	fun searchIn(
		held: List<TestPki.Leaf>,
		trusted: List<TestPki.Leaf>,
		downloads: (CertificateToken) -> List<TestPki.Leaf>,
	): TrustSearch {
		val anchors = CommonTrustedCertificateSource().apply { trusted.forEach { addCertificate(it.token()) } }
		val document = CommonCertificateSource().apply { held.forEach { addCertificate(it.token()) } }
		val source = AIASource { certificate ->
			asked += certificate
			downloads(certificate).mapTo(mutableSetOf()) { it.token() }
		}
		return TrustSearch(ListCertificateSource(anchors), source, listOf(document))
	}

	/** What a search finds above [server] in a document that holds it and [held]. Any address gives [downloads]. */
	fun search(
		server: TestPki.Leaf,
		vararg held: TestPki.Leaf,
		trusted: List<TestPki.Leaf> = listOf(anchor),
		downloads: List<TestPki.Leaf> = emptyList(),
	): Finding = searchIn(held.toList() + server, trusted) { downloads }.above(server.token())

	/** What a search finds when [chain] is all that stands above its first certificate, and nobody trusts any of it. */
	fun untrusted(vararg chain: TestPki.Leaf): Finding = Finding.Untrusted(chain.map { it.token() })

	/** A certificate for the authority [name] with its own [key], by [issuer], which can be had at [issuerPath]. */
	fun namingIssuer(name: String, issuer: TestPki.Leaf, issuerPath: String, key: KeyPair = lab.newKey()) =
		lab.certificate(
			name, issuer, BasicConstraints(true), lab.authorityUsage, issuerPath = issuerPath, key = key,
		)

	test("a certificate that leads to nothing trusted comes with all that stands above it, its own first") {
		search(leaf, between, root) shouldBe untrusted(leaf, between, root)
		asked.shouldBeEmpty()
	}

	test("a certificate that is trusted itself, or below a trusted one, is trusted") {
		listOf(leaf, between, root).forEach { trusted ->
			search(leaf, between, root, trusted = listOf(trusted)) shouldBe Finding.Trusted
		}
	}

	test("a trusted issuer counts although the document does not hold it") {
		search(leaf, between, trusted = listOf(root)) shouldBe Finding.Trusted
		search(remote, trusted = listOf(between)) shouldBe Finding.Trusted
		asked.shouldBeEmpty()
	}

	test("one trusted issuer is enough where several certificates hold the key of the issuer") {
		val key = lab.newKey()
		val own = lab.authority("Crossed CA", key = key)
		val crossed = lab.authority("Crossed CA", anchor, key = key)
		val below = lab.certificate("Crossed Server", own, timeStamping = true)

		listOf(arrayOf(own, crossed), arrayOf(crossed, own)).forEach { issuers ->
			search(below, *issuers) shouldBe Finding.Trusted
		}
		search(below, own) shouldBe untrusted(below, own)
	}

	test("a certificate only counts as an issuer when it signed the one below, whatever its name") {
		val namesake = lab.authority("Issuing CA", anchor)

		search(leaf, namesake) shouldBe untrusted(leaf)
		search(remote, downloads = listOf(namesake)) shouldBe Finding.Open
		search(remote, downloads = listOf(between, namesake)) shouldBe untrusted(remote, between)
	}

	test("a missing issuer is downloaded, and nobody can tell while one with an address could not be") {
		search(remote, root, downloads = listOf(between)) shouldBe untrusted(remote, between, root)
		asked shouldBe listOf(remote.token())

		search(remote, trusted = listOf(root), downloads = listOf(between)) shouldBe Finding.Trusted
		search(remote) shouldBe Finding.Open
	}

	test("a missing issuer that no address is known for ends the chain") {
		search(leaf, between) shouldBe untrusted(leaf, between)
		search(leaf) shouldBe untrusted(leaf)
		asked.shouldBeEmpty()
	}

	test("an issuer that the document holds is enough, even one written by somebody else, as it is for DSS") {
		val written = lab.copiesBy(stranger, between).single()

		search(remote, between, root) shouldBe untrusted(remote, between, root)
		search(remote, written, stranger, trusted = listOf(root), downloads = listOf(between)) shouldBe
			untrusted(remote, written, stranger)
		asked.shouldBeEmpty()
	}

	test("the whole chain that an address gives is known, not the issuer alone") {
		val crossed = lab.copiesBy(anchor, root).single()

		search(remote, downloads = listOf(between, crossed)) shouldBe Finding.Trusted
		search(remote, downloads = listOf(between, root)) shouldBe untrusted(remote, between, root)
		asked shouldBe List(2) { remote.token() }
	}

	test("each address on the way up is asked once, the nearest one first, until one leads to a trusted certificate") {
		val upper = namingIssuer("Upper CA", root, "/root.crt")
		val below = lab.certificate("Low Server", upper, timeStamping = true, issuerPath = "/upper.crt")

		mapOf(
			Finding.Trusted to lab.copiesBy(anchor, root),
			Finding.Open to listOf(stranger),
		).forEach { (found, above) ->
			asked.clear()
			searchIn(listOf(below), listOf(anchor)) { if (it == below.token()) listOf(upper) else above }
				.above(below.token()) shouldBe found
			asked shouldBe listOf(below, upper).map { it.token() }
		}
	}

	test("what one address gives completes the other chains above the certificate, too") {
		val key = lab.newKey()
		val far = lab.authority("Far CA", anchor)
		val near = lab.authority("Near CA", root)
		val held = lab.authority("Crossed CA", far, key = key)
		val naming = namingIssuer("Crossed CA", near, "/near.crt", key)
		val below = lab.certificate("Crossed Server", held, timeStamping = true)

		search(below, held, naming, downloads = listOf(near)).shouldBeInstanceOf<Finding.Untrusted>().chain
			.shouldContainExactlyInAnyOrder(listOf(below, held, naming, near).map { it.token() })
		search(below, held, naming, downloads = listOf(near, far)) shouldBe Finding.Trusted
		search(below, held, naming, downloads = listOf(far)) shouldBe Finding.Trusted
		asked shouldBe List(3) { naming.token() }
	}

	test("the first answer for a certificate stands, whatever is downloaded for another one later") {
		val crossed = lab.copiesBy(anchor, root)
		val search = searchIn(listOf(leaf, between, remote), listOf(anchor)) { crossed }
		val other = lab.certificate("Other Server", stranger, timeStamping = true, issuerPath = "/stranger.crt")

		search.above(leaf.token()) shouldBe untrusted(leaf, between)
		search.above(other.token()) shouldBe Finding.Open
		search.above(leaf.token()) shouldBe untrusted(leaf, between)
		search.above(remote.token()) shouldBe Finding.Trusted
	}

	test("nobody can tell where nothing is trusted, and no address is asked") {
		search(leaf, between, root, trusted = emptyList()) shouldBe Finding.Open
		search(remote, trusted = emptyList()) shouldBe Finding.Open
		asked.shouldBeEmpty()
	}

	test("authorities that issued each other's certificates do not keep the search going for ever") {
		val here = lab.newKey()
		val there = lab.newKey()
		val near = lab.authority("Near CA", lab.authority("Far CA", key = there), key = here)
		val far = lab.authority("Far CA", lab.authority("Near CA", key = here), key = there)
		val below = lab.certificate("Circling Server", near, timeStamping = true)

		search(below, near, far) shouldBe untrusted(below, near, far)
	}

	test("the search ends with the time a document may take") {
		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { search(leaf, between, root) }
		}
	}
})
