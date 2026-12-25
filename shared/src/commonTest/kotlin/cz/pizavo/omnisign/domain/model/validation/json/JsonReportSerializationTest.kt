package cz.pizavo.omnisign.domain.model.validation.json

import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.CertificateDetailSection
import cz.pizavo.omnisign.domain.model.signature.CertificateField
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.signature.CertificateTrustSource
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.RevocationInfo
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.TimestampValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationReport
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.time.Instant

/**
 * Verifies JSON serialization of [ValidationReport] via the shared DTO mappers.
 */
class JsonReportSerializationTest : FunSpec({

    val sampleCert = CertificateInfo(
        subjectDN = "CN=Alice",
        issuerDN = "CN=RootCA",
        serialNumber = "DEADBEEF",
        validFrom = Instant.parse("2025-01-01T00:00:00Z"),
        validTo = Instant.parse("2027-12-31T23:59:59Z"),
        keyUsages = listOf("NON_REPUDIATION"),
        isQualified = true,
        publicKeyAlgorithm = "RSA",
        sha256Fingerprint = "AA:BB:CC",
    )

    val sampleReport = ValidationReport(
        documentName = "contract.pdf",
        validationTime = Instant.parse("2026-03-28T12:00:00Z"),
        overallResult = ValidationResult.VALID,
        signatures = listOf(
            SignatureValidationResult(
                signatureId = "sig-1",
                indication = ValidationIndication.TOTAL_PASSED,
                signedBy = "Alice",
                signatureLevel = "PAdES-BASELINE-LTA",
                signatureTime = Instant.parse("2026-03-28T11:00:00Z"),
                certificate = sampleCert,
                revocations = listOf(
                    RevocationInfo(
                        method = "OCSP",
                        status = "GOOD",
                        revoked = false,
                        embedded = true,
                        sealedByTimestamp = true,
                        origin = "DSS_DICTIONARY",
                        producedAt = Instant.parse("2026-03-28T11:00:00Z"),
                        accepted = true,
                    ),
                ),
                hashAlgorithm = "SHA256",
                encryptionAlgorithm = "RSA",
                euLotlBacked = true,
                errors = listOf(LocalizableText.Literal("err1")),
                warnings = listOf(LocalizableText.Literal("warn1")),
                timestamps = listOf(
                    TimestampValidationResult(
                        timestampId = "ts-1",
                        type = "Signature timestamp",
                        indication = ValidationIndication.TOTAL_PASSED,
                        productionTime = Instant.parse("2026-03-28T11:00:01Z"),
                        tsaSubjectDN = "CN=TSA",
                        euLotlBacked = true,
                    )
                ),
            )
        ),
        timestamps = listOf(
            TimestampValidationResult(
                timestampId = "ts-doc",
                type = "Document timestamp",
                indication = ValidationIndication.INDETERMINATE,
                subIndication = "NO_POE",
                productionTime = Instant.parse("2026-03-28T11:30:00Z"),
            )
        ),
        tlWarnings = listOf(LocalizableText.Literal("TL refresh failed")),
        notices = listOf(LocalizableText.Literal("Trust store unreadable")),
    )

    test("toJsonReport maps all top-level fields") {
        val dto = sampleReport.toJsonReport()

        dto.documentName shouldBe "contract.pdf"
        dto.overallResult shouldBe "VALID"
        dto.signatures.size shouldBe 1
        dto.timestamps.size shouldBe 1
        dto.tlWarnings shouldBe listOf("TL refresh failed")
        dto.notices shouldBe listOf("Trust store unreadable")
    }

    test("toJsonReport writes every message as the caller renders it, and changes nothing else") {
        /** Two messages of OmniSign's own, one of them with an argument. */
        val own = listOf(
            LocalizableText.of(MessageKey.VALIDATION_HASH_DISABLED, "SHA1"),
            LocalizableText.of(MessageKey.VALIDATION_EU_LOTL_UNAVAILABLE),
        )
        val shown = own.map { "<${it.english()}>" }
        val signature = sampleReport.signatures.single()
        val report = sampleReport.copy(
            signatures = listOf(
                signature.copy(
                    errors = own,
                    warnings = own,
                    timestamps = signature.timestamps.map { it.copy(errors = own, warnings = own) },
                ),
            ),
            timestamps = sampleReport.timestamps.map { it.copy(errors = own, warnings = own) },
            tlWarnings = own,
            notices = own,
        )

        val english = report.toJsonReport()
        val englishSignature = english.signatures.single()
        report.toJsonReport { "<${it.english()}>" } shouldBe english.copy(
            signatures = listOf(
                englishSignature.copy(
                    errors = shown,
                    warnings = shown,
                    timestamps = englishSignature.timestamps.map { it.copy(errors = shown, warnings = shown) },
                ),
            ),
            timestamps = english.timestamps.map { it.copy(errors = shown, warnings = shown) },
            tlWarnings = shown,
            notices = shown,
        )
        english.notices shouldBe own.map { it.english() }
    }

    test("toJsonReport maps signature fields") {
        val sig = sampleReport.toJsonReport().signatures.first()

        sig.signatureId shouldBe "sig-1"
        sig.indication shouldBe "TOTAL_PASSED"
        sig.signedBy shouldBe "Alice"
        sig.signatureLevel shouldBe "PAdES-BASELINE-LTA"
        sig.hashAlgorithm shouldBe "SHA256"
        sig.encryptionAlgorithm shouldBe "RSA"
        sig.euLotlBacked shouldBe true
        sig.errors shouldBe listOf("err1")
        sig.warnings shouldBe listOf("warn1")
        sig.timestamps.size shouldBe 1
        sig.timestamps.first().euLotlBacked shouldBe true
    }

    test("toJsonReport maps what DSS says of a timestamp's qualification, inside a signature and beside it") {
        /** The [timestamp] with one message of each kind, all of which name [owner]. */
        fun judged(timestamp: TimestampValidationResult, owner: String) = timestamp.copy(
            qualificationErrors = listOf("$owner: error"),
            qualificationWarnings = listOf("$owner: warning"),
            qualificationInfos = listOf("$owner: note"),
        )

        val signed = sampleReport.signatures.single()
        val exported = sampleReport.copy(
            signatures = listOf(signed.copy(timestamps = signed.timestamps.map { judged(it, "signature's") })),
            timestamps = sampleReport.timestamps.map { judged(it, "document's") },
        ).toJsonReport()

        val shown = listOf(exported.signatures.single().timestamps.single(), exported.timestamps.single())
        shown.map { listOf(it.qualificationErrors, it.qualificationWarnings, it.qualificationInfos) } shouldBe
            listOf("signature's", "document's").map { owner ->
                listOf(listOf("$owner: error"), listOf("$owner: warning"), listOf("$owner: note"))
            }
        Json.decodeFromString<JsonValidationReport>(exported.toJsonString()) shouldBe exported
    }

    test("toJsonReport maps certificate fields") {
        val cert = sampleReport.toJsonReport().signatures.first().certificate

        cert.subjectDN shouldBe "CN=Alice"
        cert.issuerDN shouldBe "CN=RootCA"
        cert.serialNumber shouldBe "DEADBEEF"
        cert.keyUsages shouldBe listOf("NON_REPUDIATION")
        cert.isQualified shouldBe true
        cert.publicKeyAlgorithm shouldBe "RSA"
        cert.sha256Fingerprint shouldBe "AA:BB:CC"
    }

    test("toJsonReport writes each date in ISO 8601") {
        val signature = sampleReport.toJsonReport().signatures.single()

        signature.signatureTime shouldBe "2026-03-28T11:00:00Z"
        signature.certificate.validFrom shouldBe "2025-01-01T00:00:00Z"
        signature.certificate.validTo shouldBe "2027-12-31T23:59:59Z"
        signature.timestamps.single().productionTime shouldBe "2026-03-28T11:00:01Z"
    }

    test("a date the validation could not find is null in the exported report and stays null when it is read back") {
        val signed = sampleReport.signatures.single()
        val exported = sampleReport.copy(
            signatures = listOf(
                signed.copy(
                    signatureTime = null,
                    certificate = sampleCert.copy(validFrom = null, validTo = null),
                    timestamps = listOf(signed.timestamps.single().copy(productionTime = null)),
                ),
            ),
        ).toJsonReport()

        val text = exported.toJsonString()

        val signature = Json.parseToJsonElement(text).jsonObject.getValue("signatures").jsonArray.single().jsonObject
        val certificate = signature.getValue("certificate").jsonObject
        assertSoftly {
            signature["signatureTime"] shouldBe JsonNull
            certificate["validFrom"] shouldBe JsonNull
            certificate["validTo"] shouldBe JsonNull
            signature.getValue("timestamps").jsonArray.single().jsonObject["productionTime"] shouldBe JsonNull
            Json.decodeFromString<JsonValidationReport>(text) shouldBe exported
        }
    }

    test("toJsonReport maps revocation checks") {
        val revocations = sampleReport.toJsonReport().signatures.first().revocations

        revocations.size shouldBe 1
        val revocation = revocations.first()
        revocation.method shouldBe "OCSP"
        revocation.status shouldBe "GOOD"
        revocation.embedded shouldBe true
        revocation.sealedByTimestamp shouldBe true
        revocation.origin shouldBe "DSS_DICTIONARY"
        revocation.producedAt shouldBe "2026-03-28T11:00:00Z"
        revocation.accepted shouldBe true
    }

    test("toJsonReport maps summary counters") {
        val summary = sampleReport.toJsonReport().summary!!

        summary.total shouldBe 1
        summary.passed shouldBe 1
        summary.failed shouldBe 0
        summary.indeterminate shouldBe 0
    }

    test("toJsonReport says which signatures and timestamps the trust policy distrusts, and counts the signatures") {
        val signed = sampleReport.signatures.single()
        val distrusted = sampleReport.copy(
            overallResult = ValidationResult.INDETERMINATE,
            signatures = listOf(
                signed.copy(
                    policyUntrusted = true,
                    timestamps = listOf(signed.timestamps.single().copy(policyUntrusted = true)),
                ),
            ),
        ).toJsonReport()

        val signature = distrusted.signatures.single()
        assertSoftly {
            signature.indication shouldBe "TOTAL_PASSED"
            signature.policyUntrusted shouldBe true
            signature.timestamps.single().policyUntrusted shouldBe true
            distrusted.timestamps.single().policyUntrusted shouldBe false
            distrusted.overallResult shouldBe "INDETERMINATE"
            distrusted.summary shouldBe JsonValidationSummary(
                total = 1,
                passed = 1,
                failed = 0,
                indeterminate = 0,
                policyUntrusted = 1,
            )
            sampleReport.toJsonReport().signatures.single().policyUntrusted shouldBe false
        }
    }

    test("toJsonReport carries whether every signature's trust anchor is on the EU LOTL") {
        sampleReport.toJsonReport().overallEuLotlBacked shouldBe true
        val offList = sampleReport.signatures.single().copy(signatureId = "sig-2", euLotlBacked = false)
        val mixed = sampleReport.copy(signatures = sampleReport.signatures + offList)
        mixed.toJsonReport().overallEuLotlBacked shouldBe false
    }

    test("toJsonString produces valid non-blank JSON with expected keys") {
        val json = sampleReport.toJsonReport().toJsonString()

        json.shouldNotBeBlank()
        json shouldContain "\"documentName\""
        json shouldContain "contract.pdf"
        json shouldContain "\"signatures\""
        json shouldContain "\"certificate\""
        json shouldContain "\"revocations\""
        json shouldContain "\"summary\""
        json shouldContain "\"tlWarnings\""
    }

    test("toJsonReport maps document-level timestamp with sub-indication") {
        val ts = sampleReport.toJsonReport().timestamps.first()

        ts.timestampId shouldBe "ts-doc"
        ts.type shouldBe "Document timestamp"
        ts.indication shouldBe "INDETERMINATE"
        ts.subIndication shouldBe "NO_POE"
        ts.euLotlBacked shouldBe false
    }

    test("toJsonReport maps the certificate chain with trust sources and detail sections") {
        val withChain = sampleReport.copy(
            signatures = listOf(
                sampleReport.signatures.first().copy(
                    certificate = sampleCert.copy(
                        chain = listOf(
                            CertificateChainLink(
                                commonName = "Alice",
                                subjectDN = "CN=Alice",
                                selfSigned = false,
                                trustedVia = listOf(CertificateTrustSource.GlobalStore),
                                details = listOf(
                                    CertificateDetailSection("Subject", listOf(CertificateField("CN", "Alice"))),
                                ),
                                der = byteArrayOf(1, 2),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val cert = withChain.toJsonReport().signatures.first().certificate
        cert.chain.size shouldBe 1
        val link = cert.chain.first()
        link.commonName shouldBe "Alice"
        link.selfSigned shouldBe false
        link.trustedVia.single().type shouldBe "GLOBAL_STORE"
        link.details.single().title shouldBe "Subject"
        link.details.single().fields.single().label shouldBe "CN"
    }

    /**
     * Asserts that [element], encoded from a value that [descriptor] describes, holds every key the
     * descriptor declares and no other, as does every object inside it, and adds to [seen] the
     * serial name of each class it checks.
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun assertEveryKey(element: JsonElement, descriptor: SerialDescriptor, seen: MutableSet<String>) {
        when (descriptor.kind) {
            StructureKind.CLASS -> {
                val keys = (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }
                val json = element.jsonObject
                withClue(descriptor.serialName) { json.keys shouldBe keys.toSet() }
                seen += descriptor.serialName.removeSuffix("?").substringAfterLast('.')
                keys.forEachIndexed { index, key ->
                    val child = json.getValue(key)
                    if (child !is JsonNull) assertEveryKey(child, descriptor.getElementDescriptor(index), seen)
                }
            }

            StructureKind.LIST -> element.jsonArray.forEach {
                assertEveryKey(it, descriptor.getElementDescriptor(0), seen)
            }

            else -> Unit
        }
    }

    test("every object in the exported report keeps all its keys, also when empty, false or null") {
        val bare = ValidationReport(
            documentName = "bare.pdf",
            validationTime = Instant.parse("2026-03-28T12:00:00Z"),
            overallResult = ValidationResult.INDETERMINATE,
            signatures = listOf(
                SignatureValidationResult(
                    signatureId = "sig-bare",
                    indication = ValidationIndication.INDETERMINATE,
                    signedBy = "Bob",
                    signatureLevel = "PAdES-BASELINE-B",
                    signatureTime = Instant.parse("2026-03-28T11:00:00Z"),
                    certificate = CertificateInfo(
                        subjectDN = "CN=Bob",
                        issuerDN = "CN=Bob",
                        serialNumber = "01",
                        validFrom = Instant.parse("2025-01-01T00:00:00Z"),
                        validTo = Instant.parse("2027-12-31T23:59:59Z"),
                        chain = listOf(
                            CertificateChainLink(
                                commonName = null,
                                subjectDN = "CN=Bob",
                                selfSigned = false,
                                trustedVia = listOf(CertificateTrustSource.GlobalStore),
                                details = listOf(
                                    CertificateDetailSection("Subject", listOf(CertificateField("CN", "Bob"))),
                                    CertificateDetailSection("Extensions", emptyList()),
                                ),
                                der = byteArrayOf(1),
                            ),
                        ),
                    ),
                    revocations = listOf(
                        RevocationInfo(
                            method = "CRL",
                            status = "UNKNOWN",
                            revoked = false,
                            embedded = false,
                            sealedByTimestamp = false,
                            origin = "EXTERNAL",
                        ),
                    ),
                    timestamps = listOf(
                        TimestampValidationResult(
                            timestampId = "ts-bare",
                            type = "Signature timestamp",
                            indication = ValidationIndication.INDETERMINATE,
                            productionTime = Instant.parse("2026-03-28T11:00:01Z"),
                        ),
                    ),
                ),
            ),
        )
        val seen = mutableSetOf<String>()

        val json = Json.parseToJsonElement(bare.toJsonReport().toJsonString())
        assertEveryKey(json, JsonValidationReport.serializer().descriptor, seen)

        seen shouldBe setOf(
            "JsonValidationReport", "JsonSignatureReport", "JsonCertificateReport", "JsonCertificateChainLink",
            "JsonTrustSource", "JsonCertificateDetailSection", "JsonCertificateField", "JsonRevocationReport",
            "JsonTimestampReport", "JsonValidationSummary",
        )
        val report = json.jsonObject
        report["tlWarnings"] shouldBe JsonArray(emptyList())
        report["notices"] shouldBe JsonArray(emptyList())
        report["timestamps"] shouldBe JsonArray(emptyList())
        report["overallTrustTier"] shouldBe JsonNull
        report["overallEuLotlBacked"] shouldBe JsonPrimitive(false)
        report.getValue("summary").jsonObject["policyUntrusted"] shouldBe JsonPrimitive(0)
        val signature = report.getValue("signatures").jsonArray.single().jsonObject
        signature["euLotlBacked"] shouldBe JsonPrimitive(false)
        signature["policyUntrusted"] shouldBe JsonPrimitive(false)
        signature["subIndication"] shouldBe JsonNull
        signature["errors"] shouldBe JsonArray(emptyList())
        val timestamp = signature.getValue("timestamps").jsonArray.single().jsonObject
        timestamp["euLotlBacked"] shouldBe JsonPrimitive(false)
        timestamp["policyUntrusted"] shouldBe JsonPrimitive(false)
    }
})

