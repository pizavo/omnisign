package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.repository.LoopbackPki.Address
import cz.pizavo.omnisign.data.repository.LoopbackPki.Member
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.client.http.DataLoader
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.spi.x509.revocation.RevocationSourceAlternateUrlsSupport
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/**
 * Verifies which addresses [AuthorityCheckedOcspSource] and [AuthorityCheckedCrlSource] ask for a certificate
 * whose issuer [ProvenAuthorities] vouches for, and for one whose issuer it does not vouch for.
 */
class AuthorityCheckedRevocationSourcesTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }

	val root = pki.root("root")
	val signer = pki.issue("signer", root, addresses = setOf(Address.CRL, Address.OCSP))
	val forged = pki.issue("forged", signer, addresses = setOf(Address.CRL, Address.OCSP))
	val authorities = ProvenAuthorities { it == root.token }

	val asked = mutableListOf<String>()
	val loader = object : DataLoader {
		override fun get(url: String): ByteArray = refuse(url)

		override fun get(urlStrings: List<String>): DataLoader.DataAndUrl = throw UnsupportedOperationException()

		override fun post(url: String, content: ByteArray): ByteArray = refuse(url)

		override fun setContentType(contentType: String?) = Unit

		/** Note [url] and fail, as a server that is not there. */
		private fun refuse(url: String): Nothing {
			asked += url
			throw DSSExternalResourceException("not there")
		}
	}
	beforeTest { asked.clear() }

	/** Ask this source for the revocation data of [member], with the addresses [fromTrustedList] gives. */
	fun RevocationSourceAlternateUrlsSupport<*>.askFor(member: Member, fromTrustedList: List<String>) =
		getRevocationToken(member.token, CertificateToken(member.issuer!!.certificate), fromTrustedList)

	test("each source hands DSS the revocation data it gets, from either kind of address") {
		val online = RevocationDataLoader(5_000)
		listOf(
			"ocsp" to AuthorityCheckedOcspSource(online, authorities),
			"crl" to AuthorityCheckedCrlSource(online, authorities),
		).forEach { (kind, source) ->
			withClue(kind) {
				source.getRevocationToken(signer.token, root.token).shouldNotBeNull()
					.sourceURL shouldBe "${pki.url}/$kind/root"
				source.askFor(forged, listOf("${pki.url}/$kind/signer")).shouldNotBeNull()
					.sourceURL shouldBe "${pki.url}/$kind/signer"
			}
		}
	}

	mapOf(
		"ocsp" to AuthorityCheckedOcspSource(loader, authorities),
		"crl" to AuthorityCheckedCrlSource(loader, authorities),
	).forEach { (kind, source) ->
		test("the $kind source asks the addresses of a proven authority's certificate and of the trusted list") {
			runCatching { source.askFor(signer, listOf("http://list.example/$kind")) }

			asked shouldContainExactly listOf("${pki.url}/$kind/root", "http://list.example/$kind")
		}

		test("the $kind source asks only the trusted list's address for a certificate nobody vouches for") {
			runCatching { source.askFor(forged, listOf("http://list.example/$kind")) }

			asked shouldContainExactly listOf("http://list.example/$kind")
		}

		test("the $kind source asks nothing for a certificate nobody vouches for when the trusted list names nothing") {
			source.askFor(forged, emptyList()) shouldBe null
			source.getRevocationToken(forged.token, signer.token) shouldBe null

			asked.shouldBeEmpty()
		}
	}
})
