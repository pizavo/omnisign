package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.file.replaceFileContents
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListDraft
import cz.pizavo.omnisign.domain.model.config.TrustedListAddress
import cz.pizavo.omnisign.domain.model.config.TrustServiceDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceProviderDraft
import cz.pizavo.omnisign.domain.model.config.TrustServiceStatusStart
import cz.pizavo.omnisign.domain.model.config.withStatusStarts
import eu.europa.esig.trustedlist.TrustedListFacade
import eu.europa.esig.trustedlist.jaxb.tsl.AddressType
import eu.europa.esig.trustedlist.jaxb.tsl.DigitalIdentityListType
import eu.europa.esig.trustedlist.jaxb.tsl.DigitalIdentityType
import eu.europa.esig.trustedlist.jaxb.tsl.ElectronicAddressType
import eu.europa.esig.trustedlist.jaxb.tsl.InternationalNamesType
import eu.europa.esig.trustedlist.jaxb.tsl.MultiLangNormStringType
import eu.europa.esig.trustedlist.jaxb.tsl.NextUpdateType
import eu.europa.esig.trustedlist.jaxb.tsl.NonEmptyMultiLangURIListType
import eu.europa.esig.trustedlist.jaxb.tsl.NonEmptyMultiLangURIType
import eu.europa.esig.trustedlist.jaxb.tsl.PostalAddressListType
import eu.europa.esig.trustedlist.jaxb.tsl.PostalAddressType
import eu.europa.esig.trustedlist.jaxb.tsl.TSLSchemeInformationType
import eu.europa.esig.trustedlist.jaxb.tsl.TSPInformationType
import eu.europa.esig.trustedlist.jaxb.tsl.TSPServiceInformationType
import eu.europa.esig.trustedlist.jaxb.tsl.TSPServicesListType
import eu.europa.esig.trustedlist.jaxb.tsl.TSPServiceType
import eu.europa.esig.trustedlist.jaxb.tsl.TSPType
import eu.europa.esig.trustedlist.jaxb.tsl.TrustServiceProviderListType
import eu.europa.esig.trustedlist.jaxb.tsl.TrustStatusListType
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.IETFUtils
import java.io.File
import java.math.BigInteger
import java.nio.file.Path
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.Normalizer
import java.util.GregorianCalendar
import javax.security.auth.x500.X500Principal
import javax.xml.datatype.DatatypeFactory
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Compiles a [CustomTrustedListDraft] into ETSI TS 119612 XML using the JAXB object model from
 * `specs-trusted-list`.
 *
 * The XML is valid against the schema of ETSI TS 119612 but unsigned, and the standard requires a
 * trusted list to be signed (clause 5.7), so it is not a list to publish as it is. It is intended for
 * use with DSS [eu.europa.esig.dss.tsl.source.TLSource] instances whose signature verification is
 * either disabled or handled separately, as when the list is signed after it was compiled.
 */
class TrustedListCompiler {

    private val xmlCalendarFactory = DatatypeFactory.newInstance()

    /**
     * Compile [draft] to an ETSI TS 119612 XML string. The status of a service without a start of its
     * own begins at the moment of compiling; see [withStatusStarts].
     *
     * @param draft The in-progress TL definition to compile.
     * @return The serialized XML as a [String].
     */
    fun compile(draft: CustomTrustedListDraft): String = compileDated(draft).first

    /**
     * Reject a draft that is missing something ETSI TS 119612 requires, naming every gap at once.
     *
     * Marshalling validates against the schema and reports only the first violation it meets, as an
     * `cvc-complex-type` message against an element name the user never typed. Checking here instead
     * turns "the draft is incomplete" — the ordinary state of a wizard abandoned halfway — into a
     * list of fields to go and fill in.
     *
     * @throws IllegalStateException when any mandatory field is absent or blank.
     */
    private fun requireCompilable(draft: CustomTrustedListDraft) {
        val missing = buildList {
            if (draft.schemeOperatorName.isBlank()) add("scheme operator name")
            if (draft.schemeName.isBlank()) add("scheme name")
            if (draft.schemeInformationUri.isBlank()) add("scheme information URI")
            if (draft.statusDeterminationApproach.isBlank()) add("status determination approach")
            addAll(missingAddressFields(draft.schemeOperatorAddress, "scheme operator"))
            draft.trustServiceProviders.forEach { tsp ->
                val label = "provider '${tsp.name}'"
                if (tsp.name.isBlank()) add("a provider name")
                if (tsp.infoUrl.isBlank()) add("$label information URI")
                if (tsp.services.isEmpty()) add("at least one service for $label")
                addAll(missingAddressFields(tsp.address, label))
            }
        }
        check(missing.isEmpty()) {
            "Trusted list '${draft.name}' cannot be compiled — ETSI TS 119612 requires: " +
                missing.joinToString(", ")
        }
    }

    /**
     * The mandatory parts of [address] that are absent or blank, each prefixed with [owner] so the
     * caller can tell the scheme operator's address from a provider's.
     *
     * @param address The address to inspect, or `null` when none was supplied at all.
     * @param owner Human-readable name of whoever the address belongs to.
     * @return Field descriptions to report, empty when the address is complete.
     */
    private fun missingAddressFields(address: TrustedListAddress?, owner: String): List<String> =
        when (address) {
            null -> listOf("$owner address")
            else -> buildList {
                if (address.streetAddress.isBlank()) add("$owner street address")
                if (address.locality.isBlank()) add("$owner locality")
                if (address.countryName.isBlank()) add("$owner country")
                if (address.electronicAddress.isBlank()) add("$owner electronic address")
            }
        }

    /**
     * Compile [draft] and write the resulting XML to [outputFile] through [replaceFileContents], creating
     * parent directories if necessary. A list already there, which the configuration may well use, is
     * replaced in one step, so that a write that fails leaves it as it was.
     *
     * @param draft The draft to compile.
     * @param outputFile Destination file.
     * @return [draft] with the start of each service's status as the list states it. Kept as the draft, it
     *   makes every later list state the same start; see [withStatusStarts].
     * @throws IllegalStateException when the draft is incomplete ([requireCompilable]).
     * @throws TrustedListCompilationException when a complete draft cannot be compiled.
     * @throws java.io.IOException when the list compiled but cannot be written, for one of the reasons
     *   [replaceFileContents] gives.
     */
    fun compileTo(draft: CustomTrustedListDraft, outputFile: Path): CustomTrustedListDraft {
        val (xml, dated) = compileDated(draft)
        replaceFileContents(outputFile, xml.encodeToByteArray())
        return dated
    }

    /**
     * Compile [draft], and return the XML with [draft] as it says ([withStatusStarts]). Every certificate
     * file is read once, so that the list holds the certificate of the very service it states a start for.
     *
     * @throws IllegalStateException when the draft is incomplete ([requireCompilable]).
     * @throws TrustedListCompilationException when a complete draft cannot be compiled.
     */
    private fun compileDated(draft: CustomTrustedListDraft): Pair<String, CustomTrustedListDraft> {
        requireCompilable(draft)
        return try {
            val certificates = draft.trustServiceProviders.flatMap { it.services }
                .map { it.certificatePath }
                .distinct()
                .associateWith(::readCertificate)
            val dated = draft.withStatusStarts(Clock.System.now()) { identityOf(certificates.getValue(it)) }
            TrustedListFacade.newFacade().marshall(buildTrustStatusList(dated, certificates)) to dated
        } catch (e: Exception) {
            throw TrustedListCompilationException(draft.name, e)
        }
    }

    /**
     * Build the root element of the list from [draft], whose services all have a start: its tag, the
     * scheme information and, unless the draft names no provider, the provider list.
     *
     * @param certificates The certificate in each file the draft names, by the file's path.
     */
    private fun buildTrustStatusList(
        draft: CustomTrustedListDraft,
        certificates: Map<String, X509Certificate>,
    ): TrustStatusListType {
        val tsl = TrustStatusListType()
        tsl.setTSLTag(TSL_TAG_URI)
        tsl.setSchemeInformation(buildSchemeInformation(draft))
        if (draft.trustServiceProviders.isNotEmpty()) {
            tsl.setTrustServiceProviderList(buildTspList(draft, certificates))
        }
        return tsl
    }

    /**
     * Build the part of the list that describes the list itself and its operator (ETSI TS 119612
     * clause 5.3). The list is issued at the moment it is compiled, always under sequence number 1,
     * and announces its next update for a year later.
     */
    private fun buildSchemeInformation(draft: CustomTrustedListDraft): TSLSchemeInformationType {
        val now = GregorianCalendar()
        val nextYear = GregorianCalendar().apply { add(GregorianCalendar.YEAR, 1) }
        val info = TSLSchemeInformationType()
        info.setTSLVersionIdentifier(BigInteger.valueOf(ETSI_TL_VERSION))
        info.setTSLSequenceNumber(BigInteger.ONE)
        info.setTSLType(TSL_TYPE_URI)
        info.setSchemeTerritory(draft.territory)
        info.setSchemeOperatorName(internationalNames(draft.schemeOperatorName))
        info.setSchemeOperatorAddress(buildAddress(requireNotNull(draft.schemeOperatorAddress)))
        info.setSchemeName(internationalNames(draft.schemeName))
        info.setSchemeInformationURI(multiLangUriList(draft.schemeInformationUri))
        info.setStatusDeterminationApproach(draft.statusDeterminationApproach)
        info.setHistoricalInformationPeriod(BigInteger.valueOf(draft.historicalInformationPeriod.toLong()))
        info.setListIssueDateTime(xmlCalendarFactory.newXMLGregorianCalendar(now))
        info.setNextUpdate(NextUpdateType().also {
            it.setDateTime(xmlCalendarFactory.newXMLGregorianCalendar(nextYear))
        })
        return info
    }

    /**
     * Build the list of the trust service providers of [draft] (ETSI TS 119612 clause 5.3.18), whose
     * certificates [certificates] holds by the path of their files.
     */
    private fun buildTspList(
        draft: CustomTrustedListDraft,
        certificates: Map<String, X509Certificate>,
    ): TrustServiceProviderListType {
        val list = TrustServiceProviderListType()
        draft.trustServiceProviders.forEach { list.getTrustServiceProvider().add(buildTsp(it, certificates)) }
        return list
    }

    /**
     * Build the entry of one provider, [tsp]: who it is and where it is reached (ETSI TS 119612
     * clause 5.4), then its services, whose certificates [certificates] holds by the path of their files.
     */
    private fun buildTsp(tsp: TrustServiceProviderDraft, certificates: Map<String, X509Certificate>): TSPType {
        val info = TSPInformationType()
        info.setTSPName(internationalNames(tsp.name))
        tsp.tradeName?.let { info.setTSPTradeName(internationalNames(it)) }
        info.setTSPAddress(buildAddress(requireNotNull(tsp.address)))
        info.setTSPInformationURI(multiLangUriList(tsp.infoUrl))

        val services = TSPServicesListType()
        tsp.services.forEach {
            services.getTSPService().add(buildService(it, certificates.getValue(it.certificatePath)))
        }

        val tspt = TSPType()
        tspt.setTSPInformation(info)
        tspt.setTSPServices(services)
        return tspt
    }

    /**
     * Build the entry of one trust service, [service] (ETSI TS 119612 clause 5.5): its type, name,
     * [certificate] and current status, with the start the draft gives it.
     */
    private fun buildService(service: TrustServiceDraft, certificate: X509Certificate): TSPServiceType {
        val since = Instant.parse(requireNotNull(service.statusStart).since)
        val svcInfo = TSPServiceInformationType()
        svcInfo.setServiceTypeIdentifier(service.typeIdentifier)
        svcInfo.setServiceName(internationalNames(service.name))
        svcInfo.setServiceDigitalIdentity(buildDigitalIdentity(certificate))
        svcInfo.setServiceStatus(service.status)
        svcInfo.setStatusStartingTime(xmlCalendarFactory.newXMLGregorianCalendar(since.toString()))

        val svc = TSPServiceType()
        svc.setServiceInformation(svcInfo)
        return svc
    }

    /** Read the PEM or DER certificate in the file at [path]. */
    private fun readCertificate(path: String): X509Certificate = File(path).inputStream().use { stream ->
        CertificateFactory.getInstance("X.509").generateCertificate(stream) as X509Certificate
    }

    /**
     * What [certificate] identifies its service by ([TrustServiceStatusStart.identity]): the SHA-256 digest
     * of its subject name, as [comparableText] writes it, and its public key. To ETSI TS 119612
     * (clause 5.5.3), certificates that share both represent one service, and a new key makes a new one.
     */
    private fun identityOf(certificate: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(comparableText(certificate.subjectX500Principal).encodeToByteArray())
        digest.update(certificate.publicKey.encoded)
        return "sha256-" + digest.digest().toHexString()
    }

    /**
     * The text of [name] that the ways to write the same name share (RFC 5280 clause 7.1): the type and the
     * value of each attribute, whatever string type encodes the value, the disused UniversalString excepted,
     * and without regard to letter case, to how Unicode composes an accented letter, to repeated spaces and to
     * the order of attributes that share one part of the name. [X500Principal.CANONICAL] keeps the encoding of
     * every attribute Java has no keyword for, such as the organization identifier in the name of a qualified CA.
     */
    private fun comparableText(name: X500Principal): String =
        X500Name.getInstance(name.encoded).rdNs.joinToString("\n") { rdn ->
            rdn.typesAndValues
                .map { "${it.type}=${foldCase(IETFUtils.canonicalString(it.value))}" }
                .sorted()
                .joinToString("+")
        }

    /**
     * [text] in the form in which two texts that differ only in letter case or in how Unicode writes a character
     * are equal (RFC 4518 clause 2). Only a small `ß` has `SS` as its upper case, so the capital one is lowered
     * first. Changing the case can take a character apart, hence the second [composed].
     */
    private fun foldCase(text: String): String = composed(composed(text).lowercase().uppercase().lowercase())

    /** [text] with each character in its one compatible, composed form (Unicode's NFKC). */
    private fun composed(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)

    /**
     * Wrap [certificate] in a [DigitalIdentityListType] containing one [DigitalIdentityType] with
     * its DER bytes.
     */
    private fun buildDigitalIdentity(certificate: X509Certificate): DigitalIdentityListType {
        val identity = DigitalIdentityType()
        identity.setX509Certificate(certificate.encoded)
        val list = DigitalIdentityListType()
        list.getDigitalId().add(identity)
        return list
    }

    /**
     * Build the [AddressType] of the scheme operator (ETSI TS 119612 clause 5.3.5) or of a trust
     * service provider (clause 5.4.3) — one postal address plus one electronic address, the minimum
     * the schema accepts for either.
     */
    private fun buildAddress(address: TrustedListAddress): AddressType {
        val postal = PostalAddressType()
        postal.setLang(DEFAULT_LANG)
        postal.setStreetAddress(address.streetAddress)
        postal.setLocality(address.locality)
        address.stateOrProvince?.takeIf { it.isNotBlank() }?.let { postal.setStateOrProvince(it) }
        address.postalCode?.takeIf { it.isNotBlank() }?.let { postal.setPostalCode(it) }
        postal.setCountryName(address.countryName)

        val postalList = PostalAddressListType()
        postalList.getPostalAddress().add(postal)

        val electronic = ElectronicAddressType()
        electronic.getURI().add(
            NonEmptyMultiLangURIType().apply {
                setLang(DEFAULT_LANG)
                setValue(address.electronicAddress)
            },
        )

        val result = AddressType()
        result.setPostalAddresses(postalList)
        result.setElectronicAddress(electronic)
        return result
    }

    /** Wrap [value] as the one English entry of a name the schema allows in several languages. */
    private fun internationalNames(value: String): InternationalNamesType {
        val entry = MultiLangNormStringType()
        entry.setLang(DEFAULT_LANG)
        entry.setValue(value)
        val names = InternationalNamesType()
        names.getName().add(entry)
        return names
    }

    /** Wrap [uri] as the one English entry of a URI list the schema allows in several languages. */
    private fun multiLangUriList(uri: String): NonEmptyMultiLangURIListType {
        val entry = NonEmptyMultiLangURIType()
        entry.setLang(DEFAULT_LANG)
        entry.setValue(uri)
        val list = NonEmptyMultiLangURIListType()
        list.getURI().add(entry)
        return list
    }

    private companion object {
        const val ETSI_TL_VERSION = 5L
        const val TSL_TYPE_URI = "http://uri.etsi.org/TrstSvc/TrustedList/TSLType/EUgeneric"

        /**
         * The Trusted List Tag of ETSI TS 119612 clause 5.2, carried as the mandatory `TSLTag`
         * attribute on the root element. The schema types it as a bare `xsd:anyURI` and requires it
         * without constraining its value, so omitting it produces a document that marshalling
         * rejects outright rather than one that merely reads oddly.
         */
        const val TSL_TAG_URI = "http://uri.etsi.org/19612/TSLTag"
        const val DEFAULT_LANG = "en"
    }
}


