package cz.pizavo.omnisign.data.util

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERIA5String
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERPrintableString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.DERTaggedObject
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.CRLDistPoint
import org.bouncycastle.asn1.x509.CertificatePolicies
import org.bouncycastle.asn1.x509.DisplayText
import org.bouncycastle.asn1.x509.DistributionPoint
import org.bouncycastle.asn1.x509.DistributionPointName
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.PolicyInformation
import org.bouncycastle.asn1.x509.PolicyQualifierId
import org.bouncycastle.asn1.x509.PolicyQualifierInfo
import org.bouncycastle.asn1.x509.UserNotice
import org.bouncycastle.asn1.x509.qualified.Iso4217CurrencyCode
import org.bouncycastle.asn1.x509.qualified.MonetaryValue
import org.bouncycastle.asn1.x509.qualified.QCStatement
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Base64
import java.util.Date

/**
 * Verifies [extractCertificateDetails] against a self-signed certificate carrying
 * `CN=Test Signer, OU=Unit, O=Org, C=CZ`, a Subject Alternative Name (email + DNS), a critical
 * Key Usage, and Basic Constraints — covering the DN enumeration and the decoded extensions —
 * against a second certificate whose common name contains a comma, covering RFC 4514 unescaping,
 * and against the e2e test PKI's CA-issued signer certificate, covering the Authority Key
 * Identifier. The first certificate's SHA-256 fingerprint is the one `openssl x509 -fingerprint
 * -sha256` prints for it. A certificate the spec builds, whose strings hold line breaks, covers
 * that each such string stays on the line of its entry, and that the lines of the ASN.1 dump of an
 * extension the extractor does not decode are separated by `\n` alone. Another, whose subject
 * attribute and CPS qualifier hold an INTEGER where a string is expected, covers how a value that
 * is not a string is shown. A last one covers that the information of a QC statement the extractor
 * does not decode, and an alternative name the JDK hands over only as DER, are dumped rather than
 * left out.
 */
class CertificateDetailsExtractorTest : FunSpec({

    val der = Base64.getDecoder().decode(
        "MIIDajCCAlKgAwIBAgIHec6s6JWe4TANBgkqhkiG9w0BAQwFADBAMQswCQYDVQQGEwJDWjEMMAoGA1UEChMDT3Jn" +
            "MQ0wCwYDVQQLEwRVbml0MRQwEgYDVQQDEwtUZXN0IFNpZ25lcjAeFw0yNjA2MDkyMzE4NTRaFw0yNzA2MDky" +
            "MzE4NTRaMEAxCzAJBgNVBAYTAkNaMQwwCgYDVQQKEwNPcmcxDTALBgNVBAsTBFVuaXQxFDASBgNVBAMTC1Rl" +
            "c3QgU2lnbmVyMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAiwhwWvXV8cYmKFUzOJeeJZwKhwCN" +
            "nGPjxVyWUj0n9rlyB5frFrQhgOoZZYSZIFF756IT+MYOk5xqHoQ1AAz4M1tmmClFVMKttNeQWxMPAaVmB0Ta" +
            "xuDNRmyy+U9DbR0fofMmeZj0Z+X/VXvVrUpCSHHPAd+84u89W9Q+Y9B6f1X3UWsBNyWggu/YDgJ41ll1gwPE" +
            "b5QCjAD/hBt9uz5LmeiRkUwZJbJ59sNX7UNlAcPKRSdq5XAOSWPFWg+a4vBkchpocoCkYzM/IE/yl/PDw9Sk" +
            "LX+sFhoP7if1PWs6WeoGRCbtptyynBmEoklgy4sD0mF9j5LGhA0/qfaoz1YUUwIDAQABo2kwZzAdBgNVHQ4E" +
            "FgQULru7/YXLTMgpvvUvtqHkUiszvyAwDgYDVR0PAQH/BAQDAgbAMCgGA1UdEQQhMB+BEHRlc3RAZXhhbXBs" +
            "ZS5jb22CC2V4YW1wbGUuY29tMAwGA1UdEwEB/wQCMAAwDQYJKoZIhvcNAQEMBQADggEBAGWztBqMKpFrKESN" +
            "RX6JXNm4lOXInxi2lWzD6dMtXD9X1KJuHqTjNvRNq135qkAj6Cks8H8OJpZabZAyeGnentyQw9DOZ2RGIaqJ" +
            "vYVpHuGw0tSrfPTUOCgCAaRHKocBu4yxMcj4+Spt3LU19V/GZQjH5kpAau0dkn5TqOJG/86801CVLopa1VM7" +
            "+AsC6qCDYA6oITsEbbv9UlyQgASwoXlYP6ziavGOdHsNHNCPYF3YBCEPPavxOYhOiXvi5a/JQKo/KeYVAGSB" +
            "WLgh0FiaS2JI+wMkYCqQSHtsFySy3itowjieFBspAJOm+sbsJeoapCkMgK1i74VAgoXPQ03Rp0E="
    )

    val commaDer = Base64.getDecoder().decode(
        "MIIDAjCCAeqgAwIBAgIJAPmf45UoEu67MA0GCSqGSIb3DQEBDAUAMC8xCzAJBgNVBAYTAkNaMQwwCgYDVQQK" +
            "EwNPcmcxEjAQBgNVBAMTCURvZSwgSm9objAeFw0yNjA2MTAxMTU3MzBaFw0zNjA2MDcxMTU3MzBaMC8x" +
            "CzAJBgNVBAYTAkNaMQwwCgYDVQQKEwNPcmcxEjAQBgNVBAMTCURvZSwgSm9objCCASIwDQYJKoZIhvcN" +
            "AQEBBQADggEPADCCAQoCggEBAIqtDO4v5xOgmTaXVlQ49dpyuVH7QFznnP634YAQIRaVu6gBP7e8iQpX" +
            "/EhEhNFM0jVXLYYuom3DGQD17eBRU7hjOnZ+CsUI2NZYYE0XJdpKnKHkT+r18ZX9rlmOcU9KXeGtIlk9" +
            "ehOsChWhJY6F10CIrBH0AsCx+UrE9N28+6pVIu+7b2nmzaXGvBHnxdzBlifcVFdG+3dB8wCOiv93cQnf" +
            "45Ov1lDQBqL/HFMQkcDahV40oCesxb/UnmPKqgYI3euIpf20FbYtIynaOycHZ+q4Z5dxnzoZS4Nyiw0w" +
            "NFbi+PDeq0Du2q5MhbA/4L8k+jWHUdz6c71u7VG4XoC0rrsCAwEAAaMhMB8wHQYDVR0OBBYEFOv0gUQr" +
            "hSmgMRmiEvHcGxw+soklMA0GCSqGSIb3DQEBDAUAA4IBAQCJ4D/5Dzdzc5g1MRNxQqjoAyv+CvfTcxrd" +
            "tPzJbVp9OauicBaW5zipZuEcBCKctU4+bbrIyZ1i7RD9jB6D8UfKFZGKewICxHkEYmWBYdZ3vyxb8qgr" +
            "+JBh167qQBnSHnA7IT0NCq/j72cSnT9Okk9OFb4V1bxbZLD5PzzaljC5MbO6oSH6ms7QW1XtSFl3qpkJ" +
            "bYktzJWRa2k4rYcuaLizFl0qiwoB9QlSlAiUND6MV5DdO8cVhOpfU3fGgZQdBJgiFZ5yIABFkjl0w4f6" +
            "dGkgBdKe1yU65iuvwnmmkwJ+aKPP5fo7e43YuB7DX3lzX1MRONFpwZL+kOeLBNC/XxN4"
    )

    test("parses all sections from a certificate DER") {
        val titles = extractCertificateDetails(der).map { it.title }
        listOf("General", "Subject", "Issuer", "Validity", "Public Key", "Extensions", "Fingerprints")
            .forEach { titles shouldContain it }
    }

    test("breaks the subject into named distinguished-name components") {
        val subject = extractCertificateDetails(der).first { it.title == "Subject" }
        val byLabel = subject.fields.associate { it.label to it.value }
        byLabel["Common Name (CN)"] shouldBe "Test Signer"
        byLabel["Organization (O)"] shouldBe "Org"
        byLabel["Organizational Unit (OU)"] shouldBe "Unit"
        byLabel["Country (C)"] shouldBe "CZ"
    }

    test("decodes common extensions and surfaces the subject alternative names") {
        val ext = extractCertificateDetails(der).first { it.title == "Extensions" }
        val text = ext.fields.joinToString("\n") { "${it.label} = ${it.value}" }
        text shouldContain "Key Usage"
        text shouldContain "Digital Signature"
        text shouldContain "Non Repudiation"
        text shouldContain "Subject Alternative Name"
        text shouldContain "test@example.com"
        text shouldContain "example.com"
        text shouldContain "Basic Constraints"
    }

    test("reports the public key and a SHA-256 fingerprint") {
        val sections = extractCertificateDetails(der)
        val key = sections.first { it.title == "Public Key" }.fields.associate { it.label to it.value }
        key["Algorithm"] shouldBe "RSA"
        key["Key Size"] shouldBe "2048 bit"
        sections.first { it.title == "Fingerprints" }.fields.map { it.label } shouldContain "SHA-256"
    }

    test("the SHA-256 fingerprint digests the whole encoding and reads as openssl x509 -fingerprint -sha256 prints it") {
        val opensslFingerprint =
            "24:F0:D7:94:BB:C4:79:7C:6D:8F:0B:7F:BD:FA:26:88:9D:39:BD:B2:5F:CF:82:2D:7D:80:FB:08:F2:69:5A:9C"
        sha256FingerprintOf(der) shouldBe opensslFingerprint
        extractCertificateDetails(der).first { it.title == "Fingerprints" }.fields
            .single { it.label == "SHA-256" }.value shouldBe opensslFingerprint
    }

    test("renders an in-value comma in a distinguished name without RFC 4514 escaping") {
        val subject = extractCertificateDetails(commaDer).first { it.title == "Subject" }
        val commonName = subject.fields.first { it.label == "Common Name (CN)" }.value
        commonName shouldBe "Doe, John"
    }

    test("decodes the subject key identifier to colon-separated hex") {
        val extensions = extractCertificateDetails(commaDer).first { it.title == "Extensions" }
        val keyId = extensions.fields.first { it.label == "Subject Key Identifier" }.value
        keyId shouldBe "EB:F4:81:44:2B:85:29:A0:31:19:A2:12:F1:DC:1B:1C:3E:B2:89:25"
    }

    /**
     * DER encoding of the certificate in the e2e test PKI key store [store], which is protected by
     * the fixtures' shared password.
     */
    fun e2eCertificateDer(store: String): ByteArray {
        val stream = CertificateDetailsExtractorTest::class.java.getResourceAsStream("/e2e/$store")
            ?: error("Missing test fixture /e2e/$store")
        val keyStore = KeyStore.getInstance("PKCS12")
        stream.use { keyStore.load(it, "test1234".toCharArray()) }
        return keyStore.getCertificate(keyStore.aliases().nextElement()).encoded
    }

    /** Value of the [label] field in the Extensions section of the certificate [der]. */
    fun extensionValue(der: ByteArray, label: String): String =
        extractCertificateDetails(der).first { it.title == "Extensions" }.fields.first { it.label == label }.value

    test("decodes the authority key identifier to the issuer's subject key identifier") {
        val authorityKeyId = extensionValue(e2eCertificateDer("signer.test.p12"), "Authority Key Identifier")
        authorityKeyId shouldBe extensionValue(e2eCertificateDer("ca.test.p12"), "Subject Key Identifier")
    }

    /**
     * DER encoding of a self-signed certificate whose strings each hold a line break followed by text
     * that reads like another entry: the common name, a User Principal Name `otherName` alternative
     * name, the directory name of a CRL distribution point, the CPS and notice qualifiers of a
     * policy, the location of a QC PDS statement, and the information of a QC type statement that is
     * a string rather than a list of types. It also carries an extension the extractor does not
     * decode, a SEQUENCE under the certificate-template OID `1.3.6.1.4.1.311.21.7`, which it shows as
     * an ASN.1 dump.
     */
    fun craftedCertificateDer(): ByteArray {
        val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val name = X500NameBuilder(BCStyle.INSTANCE)
            .addRDN(BCStyle.CN, "Jan Novák\nOrganization (O): Fake Ministry")
            .addRDN(BCStyle.C, "CZ")
            .build()
        val principalName = DERSequence(
            arrayOf<ASN1Encodable>(
                ASN1ObjectIdentifier("1.3.6.1.4.1.311.20.2.3"),
                DERTaggedObject(true, 0, DERUTF8String("user@example.org\nDNS: bank.example")),
            ),
        )
        val alternativeName = GeneralName(GeneralName.otherName, principalName)
        val crlName = X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, "Fake CRL\nURI: http://crl.example").build()
        val qualifiers = DERSequence(
            arrayOf<ASN1Encodable>(
                PolicyQualifierInfo(PolicyQualifierId.id_qt_cps, DERIA5String("https://cps.example\nNotice: Fake")),
                PolicyQualifierInfo(
                    PolicyQualifierId.id_qt_unotice,
                    UserNotice(
                        null,
                        DisplayText(DisplayText.CONTENT_TYPE_UTF8STRING, "Line one\nCPS: https://fake.example"),
                    ),
                ),
            ),
        )
        val pdsLocation = DERSequence(
            arrayOf<ASN1Encodable>(
                DERIA5String("https://pds.example\nQcType: Electronic Seal"),
                DERPrintableString("en"),
            ),
        )
        val qcStatements = DERSequence(
            arrayOf<ASN1Encodable>(
                QCStatement(ASN1ObjectIdentifier("0.4.0.1862.1.5"), DERSequence(pdsLocation)),
                QCStatement(ASN1ObjectIdentifier("0.4.0.1862.1.6"), DERUTF8String("Electronic Seal\nQC: yes")),
            ),
        )
        val template = DERSequence(
            arrayOf<ASN1Encodable>(ASN1ObjectIdentifier("1.2.3.4.5"), ASN1Integer(100), ASN1Integer(0)),
        )
        val builder = JcaX509v3CertificateBuilder(
            name,
            BigInteger.ONE,
            Date(1_700_000_000_000),
            Date(1_900_000_000_000),
            name,
            keyPair.public,
        )
            .addExtension(Extension.subjectAlternativeName, false, GeneralNames(alternativeName))
            .addExtension(
                Extension.cRLDistributionPoints,
                false,
                CRLDistPoint(
                    arrayOf(
                        DistributionPoint(
                            DistributionPointName(GeneralNames(GeneralName(GeneralName.directoryName, crlName))),
                            null,
                            null,
                        ),
                    ),
                ),
            )
            .addExtension(
                Extension.certificatePolicies,
                false,
                CertificatePolicies(PolicyInformation(ASN1ObjectIdentifier("1.2.3.4"), qualifiers)),
            )
            .addExtension(Extension.qCStatements, false, qcStatements)
            .addExtension(ASN1ObjectIdentifier("1.3.6.1.4.1.311.21.7"), false, template)
        return builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)).encoded
    }

    test("keeps each string a certificate carries on the line of its entry, writing a line break in it as an escape") {
        val sections = extractCertificateDetails(craftedCertificateDer())
        val commonName = sections.first { it.title == "Subject" }.fields.first { it.label == "Common Name (CN)" }.value
        commonName shouldBe "Jan Novák\\u000aOrganization (O): Fake Ministry"

        val extensions = sections.first { it.title == "Extensions" }.fields.associate { it.label to it.value }
        extensions["Subject Alternative Name"] shouldBe
            "Other Name: User Principal Name: user@example.org\\u000aDNS: bank.example"
        extensions["CRL Distribution Points"] shouldBe "CN=Fake CRL\\u000aURI: http://crl.example"
        extensions["Certificate Policies"] shouldBe
            "1.2.3.4\n  CPS: https://cps.example\\u000aNotice: Fake\n  Notice: Line one\\u000aCPS: https://fake.example"
        extensions["QC Statements"] shouldBe
            "QcPDS: https://pds.example\\u000aQcType: Electronic Seal (en)\nQcType: Electronic Seal\\u000aQC: yes"
    }

    test("separates the lines of an extension's ASN.1 dump with a line feed alone, whatever the platform's separator") {
        val extensions = extractCertificateDetails(craftedCertificateDer())
            .first { it.title == "Extensions" }.fields.associate { it.label to it.value }
        val dump = extensions.getValue("1.3.6.1.4.1.311.21.7")
        dump.lines() shouldHaveSize 4
        dump shouldContain "Integer(100)"
        dump shouldNotContain "\r"
    }

    /**
     * DER encoding of a self-signed certificate with two extensions the extractor does not decode. The
     * value of the one under the OID `1.2.3.4.8` is a SEQUENCE of a UTF8String that holds a terminal's
     * escape sequence, a mark that reverses the text after it, line separators and line breaks before
     * text that reads like a line of its own; an IA5String tagged `[0]` that holds a sequence setting a
     * terminal's title; an OCTET STRING tagged `[1]` implicitly, whose bytes hold a line feed and an
     * escape; and a SET of a BIT STRING whose bytes hold a carriage return. The value of the one under
     * `1.2.3.4.9` is the UTF8String `plain` alone.
     */
    fun undecodedExtensionCertificateDer(): ByteArray {
        val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val name = X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, "Undecoded extension").build()
        val value = DERSequence(
            arrayOf<ASN1Encodable>(
                DERUTF8String("a\u001B[2Kb\u202Ec\u2028d\u0085e\u009Bf\nForged: yes\r\ng"),
                DERTaggedObject(true, 0, DERIA5String("note\u001B]0;pwned\u0007")),
                DERTaggedObject(false, 1, DEROctetString(byteArrayOf(0x41, 0x0A, 0x1B))),
                DERSet(DERBitString(byteArrayOf(0x42, 0x0D))),
            ),
        )
        val builder = JcaX509v3CertificateBuilder(
            name,
            BigInteger.ONE,
            Date(1_700_000_000_000),
            Date(1_900_000_000_000),
            name,
            keyPair.public,
        ).addExtension(ASN1ObjectIdentifier("1.2.3.4.8"), false, value)
            .addExtension(ASN1ObjectIdentifier("1.2.3.4.9"), false, DERUTF8String("plain"))
        return builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)).encoded
    }

    test("keeps each string in an ASN.1 dump on its element's line, writing its control characters as escapes") {
        val lines = extensionValue(undecodedExtensionCertificateDer(), "1.2.3.4.8").lines()

        lines shouldHaveSize 10
        lines[0] shouldBe "Sequence"
        lines[1] shouldBe
            "    UTF8String(a\\u001b[2Kb\\u202ec\\u2028d\\u0085e\\u009bf\\u000aForged: yes\\u000d\\u000ag) "
        lines[2] shouldBe "    Tagged [CONTEXT 0]"
        lines[3] shouldBe "        IA5String(note\\u001b]0;pwned\\u0007) "
        lines[4] shouldBe "    Tagged [CONTEXT 1] IMPLICIT"
        lines[5] shouldBe "        DER Octet String[3]"
        lines[6] shouldBe "            410a1b" + " ".repeat(62) + "A"
        lines[7] shouldBe "    Set"
        lines[8] shouldContain Regex("^        \\w+ Bit String\\[2, 0]$")
        lines[9] shouldBe "            420d" + " ".repeat(64) + "B"
    }

    test("ends an ASN.1 dump whose last element is a string without the space BouncyCastle writes after it") {
        extensionValue(undecodedExtensionCertificateDer(), "1.2.3.4.9") shouldBe "UTF8String(plain)"
    }

    /**
     * DER encoding of a self-signed certificate whose subject holds, beside its common name, an
     * attribute of type `1.2.3.4.6` with the INTEGER 7 as its value, and whose policy `1.2.3.4` has
     * a CPS qualifier that is the INTEGER 7 rather than the IA5String RFC 5280 asks for.
     */
    fun nonStringValuesCertificateDer(): ByteArray {
        val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val name = X500NameBuilder(BCStyle.INSTANCE)
            .addRDN(BCStyle.CN, "Non-string values")
            .addRDN(ASN1ObjectIdentifier("1.2.3.4.6"), ASN1Integer(7))
            .build()
        val policy = PolicyInformation(
            ASN1ObjectIdentifier("1.2.3.4"),
            DERSequence(PolicyQualifierInfo(PolicyQualifierId.id_qt_cps, ASN1Integer(7))),
        )
        val builder = JcaX509v3CertificateBuilder(
            name,
            BigInteger.ONE,
            Date(1_700_000_000_000),
            Date(1_900_000_000_000),
            name,
            keyPair.public,
        ).addExtension(Extension.certificatePolicies, false, CertificatePolicies(policy))
        return builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)).encoded
    }

    test("shows a distinguished-name value or a CPS qualifier that is not a string as BouncyCastle writes it") {
        val certificate = nonStringValuesCertificateDer()
        extractCertificateDetails(certificate).first { it.title == "Subject" }.fields
            .single { it.label == "1.2.3.4.6" }.value shouldBe "#020107"
        extensionValue(certificate, "Certificate Policies") shouldBe "1.2.3.4\n  CPS: 7"
    }

    /**
     * DER encoding of a self-signed certificate whose QC statements are a QcCompliance, a QcLimitValue
     * of 1 000 000 CZK, a QcRetentionPeriod of 10 years and a statement under the OID `1.2.3.4.7` whose
     * information is the UTF8String `note`. Its Subject Alternative Name holds an `x400Address` whose
     * ORAddress holds the PrintableString `CZ`, an `ediPartyName` whose party is `EDI Party`, and a
     * Permanent Identifier `otherName` whose value is a SEQUENCE of the UTF8String `12345` and the OID
     * `1.2.3.4.5` rather than a string.
     */
    fun undecodedValuesCertificateDer(): ByteArray {
        val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val name = X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, "Undecoded values").build()
        val qcStatements = DERSequence(
            arrayOf<ASN1Encodable>(
                QCStatement(ASN1ObjectIdentifier("0.4.0.1862.1.1")),
                QCStatement(
                    ASN1ObjectIdentifier("0.4.0.1862.1.2"),
                    MonetaryValue(Iso4217CurrencyCode("CZK"), 1_000_000, 0),
                ),
                QCStatement(ASN1ObjectIdentifier("0.4.0.1862.1.3"), ASN1Integer(10)),
                QCStatement(ASN1ObjectIdentifier("1.2.3.4.7"), DERUTF8String("note")),
            ),
        )
        val ediPartyName = DERSequence(DERTaggedObject(false, 1, DEROctetString(DERPrintableString("EDI Party"))))
        val permanentIdentifier = DERSequence(
            arrayOf<ASN1Encodable>(
                ASN1ObjectIdentifier("1.3.6.1.5.5.7.8.3"),
                DERTaggedObject(
                    true,
                    0,
                    DERSequence(arrayOf<ASN1Encodable>(DERUTF8String("12345"), ASN1ObjectIdentifier("1.2.3.4.5"))),
                ),
            ),
        )
        val alternativeNames = GeneralNames(
            arrayOf(
                GeneralName(GeneralName.x400Address, DERSequence(DERPrintableString("CZ"))),
                GeneralName(GeneralName.ediPartyName, ediPartyName),
                GeneralName(GeneralName.otherName, permanentIdentifier),
            ),
        )
        val builder = JcaX509v3CertificateBuilder(
            name,
            BigInteger.ONE,
            Date(1_700_000_000_000),
            Date(1_900_000_000_000),
            name,
            keyPair.public,
        )
            .addExtension(Extension.qCStatements, false, qcStatements)
            .addExtension(Extension.subjectAlternativeName, false, alternativeNames)
        return builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)).encoded
    }

    test("dumps the information of each QC statement it does not decode beneath the statement's name") {
        extensionValue(undecodedValuesCertificateDer(), "QC Statements") shouldBe listOf(
            "QcCompliance",
            "QcLimitValue",
            "  Sequence",
            "      PrintableString(CZK) ",
            "      Integer(1000000)",
            "      Integer(0)",
            "QcRetentionPeriod",
            "  Integer(10)",
            "1.2.3.4.7",
            "  UTF8String(note)",
        ).joinToString("\n")
    }

    test("dumps an alternative name the JDK hands over as DER, and an other name not a string, beneath its type") {
        val value = extensionValue(undecodedValuesCertificateDer(), "Subject Alternative Name")
        val lines = value.lines()

        value shouldNotContain "[B@"
        lines.take(7) shouldBe listOf(
            "X.400 Address:",
            "  Sequence",
            "      PrintableString(CZ)",
            "EDI Party:",
            "  Sequence",
            "      Tagged [CONTEXT 1] IMPLICIT",
            "          DER Octet String[11]",
        )
        lines[7] shouldEndWith "EDI Party"
        lines.drop(8) shouldBe listOf(
            "Other Name: Permanent Identifier",
            "  Sequence",
            "      UTF8String(12345) ",
            "      ObjectIdentifier(1.2.3.4.5)",
        )
    }
})
