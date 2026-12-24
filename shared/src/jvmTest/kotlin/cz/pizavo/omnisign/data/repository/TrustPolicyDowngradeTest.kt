package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import eu.europa.esig.dss.detailedreport.jaxb.XmlSubXCV
import eu.europa.esig.dss.detailedreport.jaxb.XmlXCV
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlChainItem
import eu.europa.esig.dss.diagnostic.jaxb.XmlDiagnosticData
import eu.europa.esig.dss.diagnostic.jaxb.XmlSigningCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlTimestamp
import eu.europa.esig.dss.diagnostic.jaxb.XmlTrusted
import eu.europa.esig.dss.enumerations.CertificateSourceType
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.x509.CertificateSource
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.Date

/**
 * Verifies the per-reference trust-policy downgrade: which trust anchor DSS validated a chain
 * against, whether a trusted list trusts that anchor, and whether its type demotes a component.
 *
 * Only a store-managed anchor typed for the other role triggers a downgrade, while trust a trusted
 * list gives at the validation time or an unmanaged anchor gives never does, and
 * [TrustedCertificateType.ANY] satisfies both roles. The anchor is the last trusted certificate
 * DSS's X.509 certificate validation checked, since DSS stops there: trusted certificates above it,
 * which DSS lists up to the self-signed root, take no part, and neither does a trusted certificate
 * DSS passed over on its way.
 */
class TrustPolicyDowngradeTest : FunSpec({

	val ca = TrustedCertificateType.CA
	val tsa = TrustedCertificateType.TSA
	val any = TrustedCertificateType.ANY

	/** The certificate with the DSS id [id] and the key and name [entity], as the diagnostic data has it. */
	fun xml(id: String, entity: String? = null) = XmlCertificate().apply {
		setId(id)
		entityKey = entity
	}

	/** The signing certificate C-SIGNER under the certificates [issuers]. */
	fun signerBelow(vararg issuers: XmlCertificate) = CertificateWrapper(
		xml("C-SIGNER").apply {
			certificateChain = issuers.map { issuer -> XmlChainItem().apply { certificate = issuer } }
		},
	)

	/**
	 * DSS's X.509 certificate validation of a chain that checked the [checked] certificates in turn,
	 * each given as its DSS id and whether DSS trusts it.
	 */
	fun validation(vararg checked: Pair<String, Boolean>): XmlXCV = XmlXCV().apply {
		subXCV.addAll(
			checked.map { (id, trusted) ->
				XmlSubXCV().apply {
					this.id = id
					isTrustAnchor = trusted
				}
			},
		)
	}

	val noList: (CertificateWrapper) -> Boolean = { false }
	val signer = signerBelow(xml("C-ISSUING"), xml("C-ROOT"))
	val stoppedAtIssuing = validation("C-SIGNER" to false, "C-ISSUING" to true)

	test("a component the store does not decide is never downgraded") {
		isDowngradedByPolicy(null, ca) shouldBe false
		isDowngradedByPolicy(null, tsa) shouldBe false
	}

	test("a signature is downgraded when its anchor is TSA-only, and kept when it grants CA or ANY") {
		isDowngradedByPolicy(tsa, ca) shouldBe true
		isDowngradedByPolicy(ca, ca) shouldBe false
		isDowngradedByPolicy(any, ca) shouldBe false
	}

	test("a timestamp is downgraded when its anchor is CA-only, and kept when it grants TSA or ANY") {
		isDowngradedByPolicy(ca, tsa) shouldBe true
		isDowngradedByPolicy(tsa, tsa) shouldBe false
		isDowngradedByPolicy(any, tsa) shouldBe false
	}

	test("a chain DSS ran no X.509 validation for, or one that reached no trusted certificate, has no managed anchor") {
		val types = mapOf("C-ISSUING" to tsa, "C-ROOT" to tsa)

		managedAnchorType(signer, null, types, noList).shouldBeNull()
		val untrusted = validation("C-SIGNER" to false, "C-ISSUING" to false, "C-ROOT" to false)
		managedAnchorType(signer, untrusted, types, noList).shouldBeNull()
	}

	test("the anchor is the trusted certificate DSS stopped at, and a store type above it does not count") {
		managedAnchorType(signer, stoppedAtIssuing, mapOf("C-ISSUING" to tsa, "C-ROOT" to ca), noList) shouldBe tsa
		managedAnchorType(signer, stoppedAtIssuing, mapOf("C-ISSUING" to ca, "C-ROOT" to tsa), noList) shouldBe ca
	}

	test("a trusted certificate DSS passed over is not the anchor, so the type of the one it stopped at counts") {
		val passedIssuing = validation("C-SIGNER" to false, "C-ISSUING" to true, "C-ROOT" to true)

		managedAnchorType(signer, passedIssuing, mapOf("C-ISSUING" to ca, "C-ROOT" to tsa), noList) shouldBe tsa
		managedAnchorType(signer, passedIssuing, mapOf("C-ISSUING" to tsa, "C-ROOT" to ca), noList) shouldBe ca
	}

	test("an anchor the store does not manage leaves the trust undecided, even under a store-typed root") {
		managedAnchorType(signer, stoppedAtIssuing, mapOf("C-ROOT" to tsa), noList).shouldBeNull()
	}

	test("a store anchor a trusted list trusts at the validation time is never downgraded, whatever the store types it") {
		val types = mapOf("C-ISSUING" to tsa, "C-ROOT" to tsa)

		managedAnchorType(signer, stoppedAtIssuing, types) { it.id == "C-ISSUING" }.shouldBeNull()
		managedAnchorType(signer, stoppedAtIssuing, types) { it.id == "C-ROOT" } shouldBe tsa
	}

	test("a signing certificate the store trusts itself is its own anchor") {
		val types = mapOf("C-SIGNER" to tsa, "C-ROOT" to ca)

		managedAnchorType(signer, validation("C-SIGNER" to true), types, noList) shouldBe tsa
	}

	test("a certificate that shares the key and the name of a stored one has the stored one's type") {
		val cross = signerBelow(xml("C-CROSS", entity = "issuing"), xml("C-ROOT"))
		val stoppedAtCross = validation("C-SIGNER" to false, "C-CROSS" to true)

		managedAnchorType(cross, stoppedAtCross, mapOf("issuing" to tsa), noList) shouldBe tsa
		managedAnchorType(cross, stoppedAtCross, mapOf("issuing" to any, "C-CROSS" to ca), noList) shouldBe ca
		managedAnchorType(cross, stoppedAtCross, mapOf("other" to tsa), noList).shouldBeNull()
	}

	test("a component without a signing certificate has no managed anchor") {
		managedAnchorType(null, stoppedAtIssuing, mapOf("C-ISSUING" to tsa), noList).shouldBeNull()
	}

	/** A trusted certificate with the DSS id [id], which holds the key and the name [entity]. */
	fun trusted(id: String, entity: String): CertificateToken = mockk {
		every { dssIdAsString } returns id
		every { entityKey.asXmlId() } returns entity
	}

	test("the types are known by certificate, and by key and name, where different types make any") {
		val stored = listOf(
			trusted("C-1", "first") to ca,
			trusted("C-2", "first") to tsa,
			trusted("C-3", "second") to tsa,
			trusted("C-4", "second") to tsa,
		)

		anchorTypesOf(stored) shouldBe
			mapOf("C-1" to ca, "C-2" to tsa, "first" to any, "C-3" to tsa, "C-4" to tsa, "second" to tsa)
	}

	test("a timestamp is downgraded before DSS judges it by the first trusted certificate of its chain") {
		/** Whether a timestamp by [signer] is downgraded when the store types its certificates as in [types]. */
		fun downgraded(
			signer: XmlCertificate?,
			types: Map<String, TrustedCertificateType>,
			listed: (CertificateWrapper) -> Boolean = noList,
		): Boolean {
			val timestamp = XmlTimestamp().apply {
				setId("T")
				signingCertificate = signer?.let { XmlSigningCertificate().apply { certificate = it } }
			}
			val data = DiagnosticData(XmlDiagnosticData().apply { usedTimestamps = listOf(timestamp) })
			return data.timestampsDowngradedByPolicy(types, listed) == setOf("T")
		}

		/** The certificate [id] under the certificates [issuers], trusted when [trusted]. */
		fun certificate(id: String, vararg issuers: XmlCertificate, trusted: Boolean = false) =
			xml(id, entity = "entity-$id").apply {
				this.trusted = XmlTrusted().apply { isValue = trusted }
				certificateChain = issuers.map { issuer -> XmlChainItem().apply { certificate = issuer } }
			}
		val issuing = certificate("C-ISSUING", trusted = true)
		val root = certificate("C-ROOT", trusted = true)
		val stamper = certificate("C-TSA", issuing, root)

		downgraded(stamper, mapOf("C-ISSUING" to ca, "C-ROOT" to tsa)) shouldBe true
		downgraded(stamper, mapOf("C-ISSUING" to tsa, "C-ROOT" to ca)) shouldBe false
		downgraded(stamper, mapOf("C-ISSUING" to any)) shouldBe false
		downgraded(stamper, mapOf("entity-C-ISSUING" to ca)) shouldBe true
		downgraded(stamper, mapOf("C-ROOT" to ca)) shouldBe false
		downgraded(stamper, mapOf("C-ISSUING" to ca)) { it.id == "C-ISSUING" } shouldBe false
		downgraded(certificate("C-TSA", root, trusted = true), mapOf("C-TSA" to ca, "C-ROOT" to tsa)) shouldBe true
		downgraded(certificate("C-TSA", certificate("C-ISSUING")), mapOf("C-ISSUING" to ca)) shouldBe false
		downgraded(null, mapOf("C-ISSUING" to ca)) shouldBe false
	}

	val token = mockk<CertificateToken>()
	val validationTime = Date(1_700_000_000_000)

	/** A trusted certificate source of [type] that trusts [token] at [validationTime] when [trusts]. */
	fun source(type: CertificateSourceType, trusts: Boolean): CertificateSource = mockk {
		every { certificateSourceType } returns type
		every { isTrustedAtTime(token, validationTime) } returns trusts
	}

	test("a trusted list counts only when it trusts the certificate at the validation time") {
		isTrustedByListAt(listOf(source(CertificateSourceType.TRUSTED_LIST, trusts = true)), token, validationTime) shouldBe true
		isTrustedByListAt(listOf(source(CertificateSourceType.TRUSTED_LIST, trusts = false)), token, validationTime) shouldBe false
	}

	test("a source other than a trusted list never counts, though it trusts the certificate") {
		isTrustedByListAt(listOf(source(CertificateSourceType.TRUSTED_STORE, trusts = true)), token, validationTime) shouldBe false
		isTrustedByListAt(emptyList(), token, validationTime) shouldBe false
	}

	test("one trusted list that trusts the certificate is enough, among sources that do not") {
		val sources = listOf(
			source(CertificateSourceType.TRUSTED_STORE, trusts = true),
			source(CertificateSourceType.TRUSTED_LIST, trusts = false),
			source(CertificateSourceType.TRUSTED_LIST, trusts = true),
		)

		isTrustedByListAt(sources, token, validationTime) shouldBe true
	}
})
