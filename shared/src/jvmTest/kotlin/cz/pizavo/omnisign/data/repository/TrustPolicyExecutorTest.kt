package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.ades.policy.AdESPolicy
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificatePolicies
import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificatePolicy
import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificateRevocation
import eu.europa.esig.dss.diagnostic.jaxb.XmlChainItem
import eu.europa.esig.dss.diagnostic.jaxb.XmlDiagnosticData
import eu.europa.esig.dss.diagnostic.jaxb.XmlFoundTimestamp
import eu.europa.esig.dss.diagnostic.jaxb.XmlRevocation
import eu.europa.esig.dss.diagnostic.jaxb.XmlSignature
import eu.europa.esig.dss.diagnostic.jaxb.XmlSigningCertificate
import eu.europa.esig.dss.diagnostic.jaxb.XmlTimestamp
import eu.europa.esig.dss.diagnostic.jaxb.XmlTimestampedObject
import eu.europa.esig.dss.diagnostic.jaxb.XmlTrusted
import eu.europa.esig.dss.enumerations.Level
import eu.europa.esig.dss.policy.EtsiValidationPolicy
import eu.europa.esig.dss.validation.reports.Reports
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies what [TrustPolicyExecutor] changes in DSS's diagnostic data before DSS judges it: only the
 * certificates of the rejected tokens, the proofs of the rejected timestamps and the refused OCSP answers.
 * The data is made by hand and says too little for a validation, so the executor fails after its changes;
 * [RejectedTimestampVerdictTest], [TrustedNonAuthorityTest] and [OcspAnswerValidationTest] check the verdicts.
 */
class TrustPolicyExecutorTest : FunSpec({

	/** A trusted certificate called [id], whose own chain is [issuers]. */
	fun certificate(id: String, vararg issuers: XmlCertificate) = XmlCertificate().apply {
		setId(id)
		trusted = XmlTrusted().apply { isValue = true }
		certificateChain = issuers.map { issuer -> XmlChainItem().apply { certificate = issuer } }
	}

	/** The timestamp [id] signed by [signer], whose chain DSS lists as [chain]. */
	fun timestamp(id: String, signer: XmlCertificate?, vararg chain: XmlCertificate) = XmlTimestamp().apply {
		setId(id)
		signingCertificate = signer?.let { XmlSigningCertificate().apply { certificate = it } }
		certificateChain = chain.map { XmlChainItem().apply { certificate = it } }.toMutableList()
		timestampedObjects = mutableListOf(XmlTimestampedObject())
	}

	/**
	 * Have the executor change [data] for the [rejected] tokens and for the [refused] answers, by the certificate they
	 * report on, under DSS's own policy with [level] set.
	 */
	fun change(
		data: XmlDiagnosticData,
		rejected: Set<String>,
		level: Level = Level.FAIL,
		refused: Map<String, Set<String>> = emptyMap(),
	) {
		val policy = AdESPolicy().load(null) as EtsiValidationPolicy
		policy.timestampConstraints.basicSignatureConstraints.prospectiveCertificateChain.level = level
		runCatching {
			TrustPolicyExecutor().apply {
				setValidationPolicy(policy)
				setDiagnosticData(data)
			}.judgeWithout(rejected, refused)
		}
	}

	/** Whether each certificate DSS can reach from a token's [signer] and [chain] is trusted, by its id. */
	fun trust(signer: XmlSigningCertificate?, chain: List<XmlChainItem>): Map<String, Boolean> {
		val certificates = listOfNotNull(signer?.certificate) + chain.map { it.certificate }
		return certificates.flatMap { listOf(it) + it.certificateChain.map { item -> item.certificate } }
			.groupBy { it.id }
			.mapValues { (_, same) -> same.map { it.trusted.isValue }.distinct().single() }
	}

	/** Whether each certificate DSS can reach from this signature is trusted, by its id. */
	fun XmlSignature.trust(): Map<String, Boolean> = trust(signingCertificate, certificateChain)

	/** Whether each certificate DSS can reach from this timestamp is trusted, by its id. */
	fun XmlTimestamp.trust(): Map<String, Boolean> = trust(signingCertificate, certificateChain)

	test("no certificate a rejected timestamp leads to stays trusted, and every other one does") {
		val root = certificate("root")
		val other = certificate("other")
		val rejected = timestamp("rejected", certificate("tsa", root), certificate("listed", other), root)
		val unsigned = timestamp("unsigned", null, root)
		val accepted = timestamp("accepted", certificate("second", root), root)
		val data = XmlDiagnosticData().apply { usedTimestamps = listOf(rejected, unsigned, accepted) }

		change(data, setOf("rejected", "unsigned"))

		rejected.trust() shouldBe mapOf("tsa" to false, "root" to false, "listed" to false, "other" to false)
		rejected.certificateChain.map { it.certificate.id } shouldBe listOf("listed", "root")
		unsigned.trust() shouldBe mapOf("root" to false)
		accepted.trust() shouldBe mapOf("second" to true, "root" to true)
		root.trusted.isValue shouldBe true
	}

	test("a rejected timestamp loses what it covers under a policy that would let it pass, and under no other") {
		listOf(Level.FAIL to true, Level.WARN to false).forEach { (level, kept) ->
			val rejected = timestamp("rejected", certificate("tsa"))
			val accepted = timestamp("accepted", certificate("second"))
			val signature = XmlSignature().apply {
				foundTimestamps = listOf(rejected, accepted)
					.map { XmlFoundTimestamp().apply { timestamp = it } }.toMutableList()
			}
			val data = XmlDiagnosticData().apply {
				usedTimestamps = listOf(rejected, accepted)
				signatures = listOf(signature)
			}

			change(data, setOf("rejected"), level)

			rejected.timestampedObjects.isEmpty() shouldBe !kept
			accepted.timestampedObjects.size shouldBe 1
			signature.foundTimestamps.map { it.timestamp.id } shouldBe
				if (kept) listOf("rejected", "accepted") else listOf("accepted")
		}
	}

	test("a costly chain ends the second judgement as it ends the first, and the time of both adds up") {
		/** A trusted certificate called [id] that names one policy 30 times, whose own chain is [issuers]. */
		fun repeating(id: String, vararg issuers: XmlCertificate) = certificate(id, *issuers).apply {
			val named = List(30) { XmlCertificatePolicy().apply { value = "1.2" } }
			certificateExtensions = listOf(
				XmlCertificatePolicies().apply { oid = "2.5.29.32"; certificatePolicy.addAll(named) }
			)
		}

		val signer = repeating("signer", *Array(4) { repeating("authority-$it") })
		val signature = XmlSignature().apply {
			setId("rejected")
			signingCertificate = XmlSigningCertificate().apply { certificate = signer }
			certificateChain = listOf(XmlChainItem().apply { certificate = signer })
		}
		val data = XmlDiagnosticData().apply { signatures = listOf(signature) }
		val chain = DiagnosticData(data).signatures.single().certificateChain.single()
			.let { listOf(it) + it.certificateChain }
		val ahead = WorkCheckingProcessExecutor().timeFor(chain)

		/** Judge the chain a second time when the first judgement left [time] of the time for both. */
		fun judgeAgainWith(time: Duration) {
			val clock = WorkClock()
			DocumentWork(DocumentWorkLimits(10.seconds), clock).run {
				clock.time += 10.seconds - time
				change(data, setOf("rejected"))
			}
		}

		(ahead > 100.milliseconds) shouldBe true
		judgeAgainWith(ahead + 1.nanoseconds)
		shouldThrow<DocumentTooCostlyError> { judgeAgainWith(ahead) }
		signature.trust().values.toSet() shouldBe setOf(false)
	}

	test("a rejected signature and rejected revocation data lose the trust in their certificates, and no other does") {
		val root = certificate("root")
		/** The signing certificate [id], which [root] issued. */
		fun signedBy(id: String) = XmlSigningCertificate().apply { certificate = certificate(id, root) }
		/** A chain of a token's certificates that holds [root] alone. */
		fun rootChain() = listOf(XmlChainItem().apply { certificate = root })
		val signatures = listOf("rejected", "other").map { id ->
			XmlSignature().apply { setId(id); signingCertificate = signedBy(id); certificateChain = rootChain() }
		}
		val revocations = listOf("refused", "accepted").map { id ->
			XmlRevocation().apply { setId(id); signingCertificate = signedBy(id); certificateChain = rootChain() }
		}
		val data = XmlDiagnosticData().apply {
			this.signatures = signatures
			usedRevocations = revocations
		}

		change(data, setOf("rejected", "refused"))

		signatures.map { trust(it.signingCertificate, it.certificateChain) } shouldBe
			listOf(mapOf("rejected" to false, "root" to false), mapOf("other" to true, "root" to true))
		revocations.map { trust(it.signingCertificate, it.certificateChain) } shouldBe
			listOf(mapOf("refused" to false, "root" to false), mapOf("accepted" to true, "root" to true))
	}

	test("the copy of a rejected signature's certificate comes with the distrusted revocation data") {
		val refused = XmlRevocation().apply {
			setId("refused")
			signingCertificate = XmlSigningCertificate().apply { certificate = certificate("responder") }
		}
		val signer = certificate("signer").apply {
			revocations = listOf(XmlCertificateRevocation().apply { revocation = refused })
		}
		val signature = XmlSignature().apply {
			setId("rejected")
			signingCertificate = XmlSigningCertificate().apply { certificate = signer }
		}
		val data = XmlDiagnosticData().apply {
			signatures = listOf(signature)
			usedRevocations = listOf(refused)
		}

		change(data, setOf("rejected", "refused"))

		signature.signingCertificate.certificate.revocations.single()
			.revocation.signingCertificate.certificate.trusted.isValue shouldBe false
	}

	test("a refused answer is left out for the certificate it is refused for, also in a rejected signature's copy") {
		val answers = listOf("shared", "other").map { id -> XmlRevocation().apply { setId(id) } }
		val certificates = listOf("first", "second").map { id ->
			certificate(id).apply {
				revocations = answers.map { XmlCertificateRevocation().apply { revocation = it } }.toMutableList()
			}
		}
		val signature = XmlSignature().apply {
			setId("rejected")
			signingCertificate = XmlSigningCertificate().apply { certificate = certificates.first() }
		}
		val data = XmlDiagnosticData().apply {
			usedCertificates = certificates
			usedRevocations = answers
			signatures = listOf(signature)
		}

		change(data, setOf("rejected"), refused = mapOf("first" to setOf("shared"), "unknown" to setOf("other")))

		certificates.map { certificate -> certificate.revocations.map { it.revocation.id } } shouldBe
			listOf(listOf("other"), listOf("shared", "other"))
		signature.signingCertificate.certificate.revocations.map { it.revocation.id } shouldBe listOf("other")
	}

	test("a second judgement leaves out the answers refused for it, and gives back each answer once") {
		val signer = certificate("signer").apply {
			revocations = listOf("first", "second")
				.map { id -> XmlCertificateRevocation().apply { revocation = XmlRevocation().apply { setId(id) } } }
				.toMutableList()
		}
		val signatures = listOf("rejected", "other").map { id ->
			XmlSignature().apply {
				setId(id)
				signingCertificate = XmlSigningCertificate().apply { certificate = signer }
			}
		}
		val data = XmlDiagnosticData().apply {
			usedCertificates = listOf(signer)
			this.signatures = signatures
		}

		/** The answers about the certificate, and those in the copy of it that the rejected signature has. */
		fun held() = signatures.map { signature ->
			signature.signingCertificate.certificate.revocations.map { it.revocation.id }.sorted()
		}

		val judged = mutableListOf<List<List<String>>>()
		val executor = spyk(TrustPolicyExecutor()) {
			every { execute() } answers { judged += held(); mockk<Reports>() }
		}
		executor.setValidationPolicy(AdESPolicy().load(null))
		executor.setDiagnosticData(data)

		listOf(setOf("first"), setOf("first", "second"), emptySet()).forEach { refused ->
			executor.judgeWithout(setOf("rejected"), mapOf("signer" to refused))
			held() shouldBe List(2) { listOf("first", "second") }
		}

		judged shouldBe
			listOf(listOf("second"), emptyList(), listOf("first", "second")).map { left -> List(2) { left } }
	}

	test("a timestamp that is not rejected changes nothing") {
		val accepted = timestamp("accepted", certificate("tsa"), certificate("root"))

		change(XmlDiagnosticData().apply { usedTimestamps = listOf(accepted) }, emptySet(), Level.WARN)

		accepted.trust() shouldBe mapOf("tsa" to true, "root" to true)
		accepted.timestampedObjects.isEmpty() shouldBe false
	}
})
