package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.pdf.ObjectChangesFilter
import cz.pizavo.omnisign.data.repository.DssServiceFactory.Companion.AIA_CA_ISSUERS_PROPERTY
import cz.pizavo.omnisign.data.repository.DssServiceFactory.Companion.ALLOWED_AIA_LOCATIONS_PROPERTY
import cz.pizavo.omnisign.data.repository.DssServiceFactory.Companion.DIGICERT_AIA_REPOSITORY
import cz.pizavo.omnisign.data.repository.DssServiceFactory.Companion.TL_TRANSPORT_ROOT_RESOURCES
import cz.pizavo.omnisign.data.repository.DssServiceFactory.Companion.tlTransportTrustStore
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownCredentialKey
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.text.shownUrl
import cz.pizavo.omnisign.domain.model.trust.TrustedListRefreshFailure
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.alert.LogOnStatusAlert
import eu.europa.esig.dss.alert.StatusAlert
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.tsl.LOTLInfo
import eu.europa.esig.dss.model.tsl.TLInfo
import eu.europa.esig.dss.model.tsl.TLValidationJobSummary
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pdf.PdfMemoryUsageSetting
import eu.europa.esig.dss.pdf.modifications.DefaultPdfDifferencesFinder
import eu.europa.esig.dss.pdf.modifications.DefaultPdfObjectModificationsFinder
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.service.http.commons.*
import eu.europa.esig.dss.service.http.proxy.ProxyConfig
import eu.europa.esig.dss.service.http.proxy.ProxyProperties
import eu.europa.esig.dss.service.tsp.OnlineTSPSource
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.client.http.Protocol
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import eu.europa.esig.dss.spi.x509.KeyStoreCertificateSource
import eu.europa.esig.dss.spi.x509.aia.AIASource
import eu.europa.esig.dss.spi.x509.aia.DefaultAIASource
import eu.europa.esig.dss.validation.job.sync.SynchronizationStrategy
import io.github.oshai.kotlinlogging.KotlinLogging
import org.slf4j.event.Level
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.security.Security
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.io.path.Path
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/**
 * Shared factory for DSS infrastructure objects used across PAdES repositories.
 *
 * Centralizes construction of [OnlineTSPSource], [CommonCertificateVerifier],
 * and [PdfBoxNativeObjectFactory] so that the signing, timestamping, archiving,
 * and validation repositories all use identical wiring without duplicating code.
 *
 * Trusted-list wiring is delegated to a shared [TrustedSourceRegistry] that
 * retains one [eu.europa.esig.dss.tsl.job.TLValidationJob] per distinct
 * trust-source identity (one shared EU LOTL, one per custom list) so the
 * expensive parse + signature-verification of a trusted list is paid once and
 * skipped on subsequent unchanged refreshes.
 *
 * Every verifier it builds downloads missing issuer certificates through the same restricted AIA
 * source (see [buildAiaSource]), whose reach [aiaFetchPolicy] sets.
 *
 * Every data loader it builds, and every one [TrustedSourceRegistry] builds, sends its requests
 * through the proxy the configuration sets (see [configureProxy]), or else through the one the
 * JVM's proxy selector names (see [applyProxy]). They share [TrustedSourceRegistry.proxyLoginGuard],
 * so a login the proxy has refused to one of them is withheld from all.
 *
 * Managed by Koin so that [credentialStore] is injected once and the registry is
 * shared across all callers.
 *
 * @property aiaFetchPolicy Whether AIA downloads may reach internal addresses. The default blocks
 *   them; the Koin bindings decide for each host.
 * @property revocationDownloadLimits How much revocation data one operation may fetch. The default is that of
 *   the server; the Koin bindings decide here too.
 */
class DssServiceFactory(
	private val credentialStore: CredentialStore,
	private val trustedSources: TrustedSourceRegistry = TrustedSourceRegistry(),
	private val aiaFetchPolicy: AiaFetchPolicy = AiaFetchPolicy(allowPrivateAddresses = false),
	private val revocationDownloadLimits: RevocationDownloadLimits = RevocationDownloadLimits.FOR_ANYONES_DOCUMENTS,
) {
	
	private val missingTsaPasswordKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

	private val foreignTsaPasswordKeys: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

	private val missingProxyPasswordKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

	private val foreignProxyPasswordKeys: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

	/**
	 * The proxy every loader built from now on sends its requests through, as [configureProxy] last
	 * set it from the configuration, or `null` for the proxy the JVM's proxy selector names.
	 */
	@Volatile
	private var currentProxy: ProxyConfig? = null

	/**
	 * Make [proxy] the proxy of the online requests from now on: those of every loader built here,
	 * and the downloads of the trusted lists, which [TrustedSourceRegistry] also makes in the
	 * background. `null` hands them back to the proxy the JVM's proxy selector names (see
	 * [applyProxy]). Each verifier built for a configuration calls it with that configuration's
	 * proxy, and the refresh scheduler with the one it reads.
	 *
	 * The proxy's password is its [HttpProxyConfig.runtimePassword], or the one the credential store
	 * keeps under the proxy's own key ([HttpProxyConfig.ownCredentialKey]), read on each call, so that a
	 * password saved again under the same key is used from the next operation on. Without one, the
	 * requests go to the proxy without credentials, and a warning says so once for each key.
	 *
	 * @return The DSS proxy settings of [proxy], or `null` when it is `null`.
	 */
	fun configureProxy(proxy: HttpProxyConfig?): ProxyConfig? {
		val settings = proxy?.let { dssProxyConfig(it) }
		currentProxy = settings
		trustedSources.proxyConfig = settings
		return settings
	}

	/**
	 * The proxy of the loaders of a verifier built for [config]: the one [config] sets, which
	 * [configureProxy] makes current, or, without a configuration, the current one as it stands.
	 */
	private fun proxyFor(config: ResolvedConfig?): ProxyConfig? =
		if (config == null) currentProxy else configureProxy(config.proxy)

	/** The DSS proxy settings of [proxy], with the password it carries or else the stored one. */
	private fun dssProxyConfig(proxy: HttpProxyConfig): ProxyConfig =
		proxySettings(proxy, proxy.runtimePassword ?: storedProxyPassword(proxy))

	/**
	 * Look up the stored password of [proxy] under its own key, warning once for each key that has
	 * none, and once for each proxy whose configuration names the key of another host, port or
	 * username ([HttpProxyConfig.ownCredentialKey]), which is never looked up. The requests then go to
	 * the proxy without credentials, and a proxy that asks for them refuses them. A file may have given
	 * the host and the username, so the warnings show them as [shownInReport] writes them, which leaves
	 * the backslash of a `DOMAIN\user` username as it is.
	 */
	private fun storedProxyPassword(proxy: HttpProxyConfig): Sensitive<String>? {
		if (proxy.username == null || proxy.credentialKey == null) return null
		val key = proxy.ownCredentialKey()
		if (key == null) {
			if (foreignProxyPasswordKeys.add(proxy.credentialKey to proxy.hostAndPort())) logger.warn {
				"The stored password the configuration names for the proxy ${shownInReport(proxy.hostAndPort())} " +
						"belongs to another proxy or username, so it is not used and requests go to the proxy " +
						"without a login. Enter the password of '${shownInReport(proxy.username)}' for this proxy again."
			}
			return null
		}
		val password = credentialStore.getPassword(HttpProxyConfig.CREDENTIAL_SERVICE, key)
		if (password == null && missingProxyPasswordKeys.add(key)) {
			val noKeyring = if (credentialStore.isPersistent) "" else
				" No keyring service was found, so a password saved in an earlier session cannot be read."
			logger.warn {
				"No proxy password is saved for '${shownInReport(key)}' in the credential store, so requests " +
						"go to the proxy without one.$noKeyring"
			}
		}
		return password
	}

	/**
	 * Build an [OnlineTSPSource] for [tsConfig], resolving the HTTP Basic password from
	 * the injected [CredentialStore] when a credential key is configured on the server and belongs to it
	 * ([TimestampServerConfig.ownCredentialKey]).
	 *
	 * Its data loader ([TimestampDataLoader]) goes through the current proxy, which the verifier the same
	 * operation builds first has set from the operation's configuration (see [configureProxy]). The password
	 * is kept for the scheme, the host and the port of the server's URL, so no other address gets it, not
	 * even the same host and port over `http`.
	 */
	fun buildTspSource(tsConfig: TimestampServerConfig): OnlineTSPSource {
		val password = tsConfig.runtimePassword ?: storedTsaPassword(tsConfig)

		val dataLoader = TimestampDataLoader(trustedSources.proxyLoginGuard).apply {
			applyTimeout(this, tsConfig.timeout)
			applyProxy(this, currentProxy)
			if (tsConfig.username != null && password != null) {
				val uri = hidingTimestampUrl(tsConfig.url) { java.net.URI.create(tsConfig.url) }
				val defaultPort = if (uri.scheme.equals("https", ignoreCase = true)) HTTPS_PORT else HTTP_PORT
				addAuthentication(
					HostConnection(uri.scheme, uri.host, if (uri.port != -1) uri.port else defaultPort, null, null),
					UserCredentials(tsConfig.username, password.value.toCharArray())
				)
			}
		}
		
		return OnlineTSPSource(tsConfig.url).apply { setDataLoader(dataLoader) }
	}
	
	/**
	 * Look up the stored password of [tsConfig] under its own key, warning once for each key that has
	 * none, and once for each server whose configuration names the key of another
	 * ([TimestampServerConfig.ownCredentialKey]), which is never looked up. The request then goes out
	 * without credentials, and the TSA's refusal would come unexplained. The warnings show the server's URL,
	 * which the key holds too, without the credentials it may hold ([shownUrl], [shownCredentialKey]).
	 */
	private fun storedTsaPassword(tsConfig: TimestampServerConfig): Sensitive<String>? {
		if (tsConfig.username == null || tsConfig.credentialKey == null) return null
		val key = tsConfig.ownCredentialKey()
		if (key == null) {
			if (foreignTsaPasswordKeys.add(tsConfig.credentialKey to tsConfig.url)) logger.warn {
				"The stored password the configuration names for the timestamp server ${shownUrl(tsConfig.url)} " +
						"belongs to another server, so it is not used and the request is sent without a login. Enter " +
						"the password of '${shownInReport(tsConfig.username)}' for this server again."
			}
			return null
		}
		val password = credentialStore.getPassword(TimestampServerConfig.CREDENTIAL_SERVICE, key)
		if (password == null && missingTsaPasswordKeys.add(key)) {
			val noKeyring = if (credentialStore.isPersistent) "" else
				" No keyring service was found, so a password saved in an earlier session cannot be read."
			logger.warn {
				"No timestamp server password is saved for '${shownInReport(shownCredentialKey(key))}' in the " +
						"credential store, so the request is sent without one.$noKeyring"
			}
		}
		return password
	}
	
	/**
	 * Build a [CommonCertificateVerifier] for **signing and archiving** with full trusted-list
	 * support.
	 *
	 * Loads EU LOTL and custom trusted-list sources so that DSS trusts TSA certificate chains
	 * and can fetch and verify CRL/OCSP revocation data during the signing operation.
	 * [CommonCertificateVerifier.setCheckRevocationForUntrustedChains] is intentionally
	 * **disabled** — with trusted lists loaded, revocation data for all relevant chains is
	 * already fetched. Enabling it would cause spurious warnings for auxiliary certificates
	 * (e.g. OCSP responder certs) that legitimately have no CRL/OCSP endpoint.
	 *
	 * [CommonCertificateVerifier.setAlertOnMissingRevocationData] and
	 * [CommonCertificateVerifier.setAlertOnNoRevocationAfterBestSignatureTime] are
	 * intentionally **suppressed** for signing. These alerts fire during the verifier's
	 * internal pre-extension check, before the PAdES extension process downloads and embeds
	 * CRL/OCSP data, so on a signing operation that reaches B-LT/B-LTA they report a gap the
	 * very next step closes. Keeping them active would produce misleading "revocation data
	 * unavailable" warnings on every long-term signing operation even though the output
	 * document contains valid revocation data.
	 *
	 * They are **not** suppressed when augmenting an already-signed document; see
	 * [buildExtendCertificateVerifier], which is the verifier the archiving path uses. Note that
	 * suppressing them also removes the abort they would otherwise cause: DSS skips the whole check
	 * when the alert is null rather than falling back to throwing (see
	 * `SignatureValidationAlerter.assertAllRequiredRevocationDataPresent`), so nothing else stops an
	 * augmentation that embedded nothing.
	 *
	 * The three alerts that remain active detect genuinely actionable conditions, and report them
	 * to the alert [alertFactory] makes, which logs or collects them rather than abort signing:
	 * - [CommonCertificateVerifier.setAlertOnUncoveredPOE] — proof-of-existence gaps.
	 * - [CommonCertificateVerifier.setAlertOnInvalidTimestamp] — timestamp validation failures.
	 * - [CommonCertificateVerifier.setAlertOnRevokedCertificate] — a revoked or suspended
	 *   certificate in the chain of any signature in the document, which DSS checks while it
	 *   gathers the validation data at B-LT and B-LTA. Another signer's revoked certificate is no
	 *   reason to refuse to sign, so this alert does not stop signing with a revoked certificate:
	 *   [DssSigningRepository] refuses that itself, before the key signs, through
	 *   [signingChainRevocation], which runs DSS's check on a copy of this verifier.
	 *
	 * The expired-signing-certificate alert keeps its default (which aborts signing) unless
	 * [cz.pizavo.omnisign.domain.model.config.ValidationConfig.allowExpiredCertificate] is set, in
	 * which case it is disabled so a signature can be produced with an expired certificate.
	 *
	 * Trusted-list sources are supplied by the shared [TrustedSourceRegistry], which
	 * retains the parsed EU LOTL and custom-list sources across calls so the LOTL
	 * parse + signature-verification overhead is incurred at most once and refreshed
	 * on the background cycle rather than on this call. [directAnchors] (the app-managed
	 * trust store's certificates for the active scope) are aggregated alongside them.
	 *
	 * @param config Resolved configuration driving revocation and trusted-list selection. A `null`
	 *   config or one with revocation disabled yields a verifier that fetches no revocation data and
	 *   suppresses its revocation and timestamp alerts, but keeps the trust anchors (see
	 *   [composeTrust]).
	 * @param directAnchors Directly-trusted certificates (from the trust store) aggregated with the
	 *   trusted-list sources.
	 * @param alertFactory Optional factory for the [StatusAlert] wired to the verifier
	 *   alert properties that remain active during signing.  Pass a [CollectingStatusAlert]
	 *   to capture warnings programmatically; defaults to [LogOnStatusAlert] at WARN level.
	 * @return A [CertificateVerifierResult] containing the verifier and any TL loading warnings.
	 */
	fun buildSigningCertificateVerifier(
		config: ResolvedConfig?,
		directAnchors: List<cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor> = emptyList(),
		alertFactory: () -> StatusAlert = { LogOnStatusAlert(Level.WARN) },
	): CertificateVerifierResult =
		buildAugmentingCertificateVerifier(config, directAnchors, alertFactory, reportMissingRevocationData = false)
	
	/**
	 * Build a [CommonCertificateVerifier] for **augmenting an already-signed document** to a higher
	 * PAdES level.
	 *
	 * Identical to [buildSigningCertificateVerifier] except that
	 * [CommonCertificateVerifier.setAlertOnMissingRevocationData] and
	 * [CommonCertificateVerifier.setAlertOnNoRevocationAfterBestSignatureTime] stay **active**, so
	 * the caller learns when the augmentation could not obtain the revocation data the target level
	 * needs.
	 *
	 * The difference is not cosmetic. While signing, those alerts describe a gap the extension step
	 * closes moments later. While augmenting, embedding that data *is* the operation, and it can fail
	 * in two shapes — neither of which DSS reports on its own once these alerts are off:
	 *
	 * - the revocation data cannot be fetched, so the DSS dictionary holds certificates and nothing
	 *   else, and the document stays at B-T;
	 * - the revocation data *is* fetched and embedded but cannot be used, because it postdates the
	 *   signing certificate's expiry. DSS's baseline-LT check counts the embedded CRL, so the level
	 *   reads as B-LT even though `RevocationDataVerifier` will discard that CRL at validation time.
	 *
	 * The second shape is why these alerts matter: the level cannot distinguish it from a genuine
	 * promotion, and only the captured warnings can. The archiving path turns them into
	 * [cz.pizavo.omnisign.domain.model.result.ArchivingResult.revocationDataMissing].
	 *
	 * A [eu.europa.esig.dss.alert.ExceptionOnStatusAlert] is deliberately not used: aborting would
	 * discard the partially augmented document, and the caller — the desktop dialog or the renewal
	 * scheduler — is better placed to decide whether to keep it.
	 *
	 * @param config Resolved configuration driving revocation and trusted-list selection. A `null`
	 *   config or one with revocation disabled yields a verifier that fetches no revocation data and
	 *   suppresses its revocation and timestamp alerts, but keeps the trust anchors (see
	 *   [composeTrust]).
	 * @param directAnchors Directly-trusted certificates (from the trust store) aggregated with the
	 *   trusted-list sources.
	 * @param alertFactory Factory for the [StatusAlert] wired to the active verifier alerts. Pass a
	 *   [CollectingStatusAlert] to capture warnings programmatically.
	 * @return A [CertificateVerifierResult] containing the verifier and any TL loading warnings.
	 */
	fun buildExtendCertificateVerifier(
		config: ResolvedConfig?,
		directAnchors: List<cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor> = emptyList(),
		alertFactory: () -> StatusAlert = { LogOnStatusAlert(Level.WARN) },
	): CertificateVerifierResult =
		buildAugmentingCertificateVerifier(config, directAnchors, alertFactory, reportMissingRevocationData = true)
	
	/**
	 * Shared body of [buildSigningCertificateVerifier] and [buildExtendCertificateVerifier].
	 *
	 * Signing at B-LT or higher extends every signature the document holds, as an extension does, so
	 * neither stops because one of them already has a higher level (see [EmbeddedEvidenceRecordAlert]).
	 *
	 * @param reportMissingRevocationData Whether the two revocation alerts stay active. `false` for
	 *   signing, where they precede the step that embeds the data; `true` for augmentation, where
	 *   they are the only signal that the step achieved nothing.
	 */
	private fun buildAugmentingCertificateVerifier(
		config: ResolvedConfig?,
		directAnchors: List<cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor>,
		alertFactory: () -> StatusAlert,
		reportMissingRevocationData: Boolean,
	): CertificateVerifierResult {
		val cv = newVerifier()
		cv.augmentationAlertOnHigherSignatureLevel = EmbeddedEvidenceRecordAlert()
		if (config?.validation?.allowExpiredCertificate == true) {
			cv.alertOnExpiredCertificate = null
		}
		
		val proxy = proxyFor(config)
		cv.aiaSource = buildAiaSource(aiaTimeout(config), proxy)
		val tlWarnings = composeTrust(cv, config, directAnchors)

		if (config == null || config.validation.checkRevocation == false) {
			return CertificateVerifierResult(
				verifier = cv.apply {
					alertOnMissingRevocationData = null
					alertOnUncoveredPOE = null
					alertOnInvalidTimestamp = null
					alertOnNoRevocationAfterBestSignatureTime = null
					alertOnRevokedCertificate = null
				},
				tlWarnings = tlWarnings,
			)
		}

		val downloads = wireRevocationSources(cv, config, proxy)
		val alert = alertFactory()
		cv.apply {
			isCheckRevocationForUntrustedChains = false
			alertOnMissingRevocationData = alert.takeIf { reportMissingRevocationData }
			alertOnUncoveredPOE = alert
			alertOnInvalidTimestamp = alert
			alertOnNoRevocationAfterBestSignatureTime = alert.takeIf { reportMissingRevocationData }
			alertOnRevokedCertificate = alert
		}

		return CertificateVerifierResult(cv, tlWarnings, downloads)
	}
	
	/**
	 * Build a [CommonCertificateVerifier] optimized for **validation**.
	 *
	 * Loads EU LOTL and custom trusted-list sources so DSS can assess eIDAS qualification
	 * and build a full trust chain.  Sources come from the shared [TrustedSourceRegistry],
	 * which retains them across calls so neither the LOTL download nor its parse and
	 * signature-verification are repeated on every validation. [directAnchors] (the app-managed
	 * trust store's certificates for the active scope) are aggregated alongside them.
	 *
	 * Verifier alerts only fire at all because [DssValidationRepository] runs DSS's
	 * [eu.europa.esig.dss.spi.validation.executor.CompleteValidationContextExecutor] for every
	 * document that has a certificate to validate; the two that are left active report the one
	 * condition the validation report itself stays silent about — revocation data that predates
	 * the time it has to cover:
	 * - [CommonCertificateVerifier.setAlertOnUncoveredPOE] — for the timestamps' chains, revocation
	 *   data older than the timestamp whose proof-of-existence it has to cover.
	 * - [CommonCertificateVerifier.setAlertOnNoRevocationAfterBestSignatureTime] — the same for the
	 *   signing chain, against the best signature time.
	 *
	 * Both are self-limiting: DSS fetches newer revocation data before the alerts are evaluated, so
	 * they fire only when nothing that covers the signature could be obtained — validating offline,
	 * or against an issuer that no longer publishes, or one still serving the same cached response.
	 *
	 * Every other alert is [silenceAlertsCoveredByTheReport]; see there for why leaving them in
	 * place would be actively harmful.
	 *
	 * @param config Resolved configuration driving revocation and trusted-list selection. A `null`
	 *   config or one with revocation disabled yields a verifier that fetches no revocation data and
	 *   suppresses every alert, but keeps the trust anchors (see [composeTrust]).
	 * @param directAnchors Directly-trusted certificates (from the trust store) aggregated with the
	 *   trusted-list sources.
	 * @param alertFactory Optional factory for the [StatusAlert] wired to the two verifier alert
	 *   properties that remain active.  Pass a [CollectingStatusAlert] to capture warnings
	 *   programmatically; defaults to [LogOnStatusAlert] at WARN level.
	 * @return A [CertificateVerifierResult] containing the verifier and any TL loading warnings.
	 */
	fun buildValidationCertificateVerifier(
		config: ResolvedConfig?,
		directAnchors: List<cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor> = emptyList(),
		alertFactory: () -> StatusAlert = { LogOnStatusAlert(Level.WARN) },
	): CertificateVerifierResult {
		val cv = newVerifier()
		cv.silenceAlertsCoveredByTheReport()
		val proxy = proxyFor(config)
		cv.aiaSource = buildAiaSource(aiaTimeout(config), proxy)
		val tlWarnings = composeTrust(cv, config, directAnchors)

		if (config == null || config.validation.checkRevocation == false) {
			return CertificateVerifierResult(
				verifier = cv.apply {
					alertOnUncoveredPOE = null
					alertOnNoRevocationAfterBestSignatureTime = null
				},
				tlWarnings = tlWarnings,
			)
		}

		val downloads = wireRevocationSources(cv, config, proxy)
		val alert = alertFactory()
		cv.apply {
			alertOnUncoveredPOE = alert
			alertOnNoRevocationAfterBestSignatureTime = alert
		}

		return CertificateVerifierResult(cv, tlWarnings, downloads)
	}

	/**
	 * Give [cv] the sources that fetch revocation data online, through [proxy] and with the timeouts of
	 * [config]. They ask the addresses a certificate names only when it was issued by a certificate authority
	 * that is proven to be one, which the [ProvenAuthorities] of [cv] decides from its trust anchors, and the
	 * addresses of the trusted lists for any certificate.
	 *
	 * @return What the two sources fetch, within [revocationDownloadLimits].
	 */
	private fun wireRevocationSources(
		cv: CommonCertificateVerifier,
		config: ResolvedConfig,
		proxy: ProxyConfig?,
	): RevocationDownloadBudget {
		val downloads = RevocationDownloadBudget(revocationDownloadLimits)
		val loginGuard = trustedSources.proxyLoginGuard
		val crlLoader = RevocationDataLoader(config.crl.timeout, loginGuard = loginGuard, budget = downloads)
		val ocspLoader =
			RevocationDataLoader(config.ocsp.timeout, ProxyAuthDataLoader.OCSP_REQUEST, loginGuard, downloads)
		listOf(crlLoader, ocspLoader).forEach { applyProxy(it, proxy) }

		val authorities = ProvenAuthorities { cv.trustedCertSources.isTrusted(it) }
		cv.trustAnchorVerifier = authorities
		cv.ocspSource = AuthorityCheckedOcspSource(ocspLoader, authorities)
		cv.crlSource = AuthorityCheckedCrlSource(crlLoader, authorities)
		return downloads
	}

	/**
	 * Wire the trust anchors into [cv]: the trusted lists [config] selects, from [trustedSources],
	 * together with the directly-trusted [directAnchors], or the direct anchors alone without a
	 * config, which names no list.
	 *
	 * The signing, extension and validation verifiers need them whether or not they check
	 * revocation: without an anchor DSS trusts no chain, and a correctly signed document comes back
	 * `NO_CERTIFICATE_CHAIN_FOUND`. Turning revocation checking off removes the OCSP and CRL sources
	 * and silences the alerts each builder names, but it keeps the anchors.
	 *
	 * The anchors also decide whose OCSP answers count: [cv] gets an [OcspResponderVerifier], so that an
	 * answer whose signer may not answer for the certificate does not keep newer revocation data from being
	 * downloaded. It checks the current [DocumentWork] as well.
	 *
	 * @return The loading warnings of the trusted lists [config] uses; none without a config.
	 */
	private fun composeTrust(
		cv: CommonCertificateVerifier,
		config: ResolvedConfig?,
		directAnchors: List<cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor>,
	): List<LocalizableText> {
		val stored = directAnchors.map { DSSUtils.loadCertificate(it.der) to it.type }
		cv.revocationDataVerifier =
			OcspResponderVerifier(cv.ocspResponderRule(stored), cv.timestampAuthorityRule(stored), cv) {
				cv.trustedCertSources
			}
		if (config != null) return trustedSources.composeInto(cv, config, directAnchors)
		buildTrustedCertSource(directAnchors)?.let { cv.setTrustedCertSources(it) }
		return emptyList()
	}
	
	/**
	 * Build a [CommonCertificateVerifier] for **reading a document's PAdES level back out of its own
	 * bytes**: trust anchors, and nothing that fetches revocation data.
	 *
	 * Exists for the inspections that run without an operation behind them — the extension dialog's
	 * "what is this document?" pre-fetch and the renewal assessment — which have no signing or
	 * augmenting verifier to borrow the anchors from. Where an operation *has* built one,
	 * [readPadesLevel] takes an offline copy of that instead and this is not needed.
	 *
	 * The anchors are the whole point: DSS's baseline-LT check requires revocation data for every
	 * certificate below the first self-signed *or trusted* one in each chain, so a verifier that
	 * knows of no anchors demands revocation data for a trusted issuing CA — which is never embedded,
	 * because a trust anchor needs none — and reports B-T for a conformant B-LT document. See
	 * [readPadesLevel] for the full account.
	 *
	 * No CRL or OCSP source is wired, so the inspection never fetches revocation data: it must describe
	 * the document as it stands, and fetching fresh revocation data would be both a side effect the
	 * caller did not ask for and a way to report a level the bytes do not carry.
	 *
	 * The verifier is not strictly offline, though. Like every verifier built here it carries the AIA
	 * source from [buildAiaSource]: when DSS cannot find a certificate's issuer in the document or
	 * among the trusted sources, it downloads the issuer from the certificate's Authority Information
	 * Access URL. That adds certificates to a chain, never revocation data, and a document that embeds
	 * each chain up to its self-signed root triggers no request. [readPadesLevel] reduces the verifier
	 * to an offline copy, so the level itself is read without it; the full validations of the renewal
	 * assessment and of the usable-revocation check run with the verifier as built.
	 *
	 * Trusted-list sources still come from the shared [TrustedSourceRegistry], which retains them
	 * across calls, so repeated inspections do not re-download or re-parse a list.
	 *
	 * Alerts that DSS defaults to [eu.europa.esig.dss.alert.ExceptionOnStatusAlert] are silenced: an
	 * inspection reports a level or reports that it could not establish one, and must not abort.
	 *
	 * @param config Resolved configuration selecting the trusted-list sources; `null` yields a
	 *   verifier with no anchors, which understates rather than overstates the level.
	 * @param directAnchors Directly-trusted certificates (from the trust store) aggregated with the
	 *   trusted-list sources.
	 * @return A [CertificateVerifierResult] containing the verifier and any TL loading warnings.
	 */
	fun buildLevelInspectionVerifier(
		config: ResolvedConfig?,
		directAnchors: List<cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor> = emptyList(),
	): CertificateVerifierResult {
		val cv = newVerifier().apply {
			silenceAlertsCoveredByTheReport()
			alertOnUncoveredPOE = null
			alertOnNoRevocationAfterBestSignatureTime = null
			aiaSource = buildAiaSource(aiaTimeout(config), proxyFor(config))
		}
		if (config == null) {
			return CertificateVerifierResult(cv)
		}
		return CertificateVerifierResult(cv, composeTrust(cv, config, directAnchors))
	}

	/**
	 * Disable the verifier alerts whose conditions the validation report already states as ETSI
	 * indications, so that enabling the alerter for validation adds no duplicate warnings.
	 *
	 * A revoked certificate, an invalid timestamp and missing revocation data each drive the
	 * report's own indication and sub-indication, which say more than an alert could.
	 *
	 * [CommonCertificateVerifier.setAlertOnExpiredCertificate] and
	 * [CommonCertificateVerifier.setAlertOnNotYetValidCertificate] must be silenced for a second,
	 * harder reason: DSS defaults both to [eu.europa.esig.dss.alert.ExceptionOnStatusAlert], which
	 * throws rather than reports. With the alerter running, a document they fire on would come back
	 * as a failed *operation* — no report, no indication, nothing for the user to read — because the
	 * throw escapes before any report is built.
	 *
	 * They fire on a signature whose certificate has expired *and* that has no proof-of-existence
	 * within the certificate's validity, so a timestamped signature is unaffected: its timestamp is
	 * that proof. The document they would abort on is the un-timestamped one whose certificate has
	 * since expired — exactly the case the report handles well on its own, returning INDETERMINATE
	 * with `OUT_OF_BOUNDS_NO_POE` and saying why.
	 */
	private fun CommonCertificateVerifier.silenceAlertsCoveredByTheReport() {
		alertOnMissingRevocationData = null
		alertOnInvalidTimestamp = null
		alertOnRevokedCertificate = null
		alertOnExpiredCertificate = null
		alertOnNotYetValidCertificate = null
	}
	
	/**
	 * Build the AIA source every verifier here carries: a [BoundedAiaSource], accepting only
	 * `http` and `https` URLs, over an [AiaDataLoader] that downloads within [timeoutMillis] and a
	 * size cap, and reaches internal addresses only when [aiaFetchPolicy] allows it, through [proxy].
	 * Both serve this one verifier, so the [budget] of the loader is that of one operation.
	 *
	 * It replaces the source the no-argument [CommonCertificateVerifier] constructor installs, which
	 * also reaches internal addresses, waits up to two minutes for each of any number of URLs and does
	 * not know [proxy]. The URLs it follows come from the certificates in the document, so from whoever
	 * made it, and DSS follows them before it knows whether a chain is trusted. Restricting [DefaultAIASource] to
	 * `http` and `https` skips the other URLs quietly; [AiaDataLoader] refuses them as well.
	 */
	private fun buildAiaSource(
		timeoutMillis: Int,
		proxy: ProxyConfig?,
		budget: AiaDownloadBudget = AiaDownloadBudget(),
	): DefaultAIASource =
		BoundedAiaSource(
			AiaDataLoader(
				timeoutMillis,
				aiaFetchPolicy.allowPrivateAddresses,
				proxy = proxy,
				loginGuard = trustedSources.proxyLoginGuard,
				budget = budget,
			)
		).apply {
			setAcceptedProtocols(listOf(Protocol.HTTP, Protocol.HTTPS))
		}

	/**
	 * Build the AIA source of one [TrustSearch], which looks for the issuers of the timestamp servers of a document
	 * before the document is extended or judged.
	 *
	 * It is like the one of a verifier, but has a budget of its own. Whoever made the document chose the addresses, and
	 * if the search took them out of what the verifier may download, it could leave none for the issuers that the
	 * signatures need. The budget is a small one, as the servers of a document lack a few issuers at most, and while
	 * one is missing, its timestamp only goes on counting.
	 *
	 * @param config Resolved configuration that sets the timeouts and the proxy.
	 */
	fun buildSearchAiaSource(config: ResolvedConfig): AIASource = buildAiaSource(
		aiaTimeout(config), proxyFor(config), AiaDownloadBudget(SEARCH_MAX_TIME, SEARCH_MAX_ADDRESSES),
	)

	/**
	 * Time limit for the AIA downloads of a verifier built for [config]: the shorter of its OCSP and
	 * CRL timeouts, which bound its OCSP and CRL requests each, or [DEFAULT_TIMEOUT] without a
	 * config.
	 */
	private fun aiaTimeout(config: ResolvedConfig?): Int =
		config?.let { minOf(it.ocsp.timeout, it.crl.timeout) } ?: DEFAULT_TIMEOUT
	
	/**
	 * Size the `/Contents` reservation of every timestamp dictionary [parameters] may produce —
	 * the document timestamp of a B-T extension and the archive timestamp of B-LTA — to
	 * [TIMESTAMP_CONTENT_SIZE].
	 *
	 * Applies to both the signing and the archiving path, because both can append a timestamp
	 * dictionary and each one is an independent PDF string subject to
	 * [PDFA_MAX_STRING_LENGTH]. DSS's own default of 9,472 bytes leaves only 1.23x over the
	 * largest token measured across thirty live TSAs (GlobalSign, 7,672 bytes with a
	 * four-certificate chain), which is thinner than the margin the signature reservation
	 * carries; see [DssSigningRepository]'s `contentSizeForLevel`.
	 *
	 * A signature timestamp is not covered here: at B-T it rides inside the CMS as an unsigned
	 * attribute rather than in a dictionary of its own, so it is bounded by the signature
	 * reservation instead.
	 */
	fun applyTimestampContentSize(parameters: PAdESSignatureParameters) {
		parameters.archiveTimestampParameters.contentSize = TIMESTAMP_CONTENT_SIZE
		parameters.signatureTimestampParameters.contentSize = TIMESTAMP_CONTENT_SIZE
		parameters.contentTimestampParameters.contentSize = TIMESTAMP_CONTENT_SIZE
	}

	/**
	 * A verifier with DSS's defaults, through which DSS checks the current [DocumentWork] on its way. The one of
	 * its parts that also depends on the trust anchors comes from [composeTrust].
	 */
	private fun newVerifier(): CommonCertificateVerifier =
		CommonCertificateVerifier().apply { addAdjunctCertSources(WorkCheckingCertificateSource()) }

	/**
	 * Have every timestamp [parameters] may request — the signature timestamp of B-T, the document
	 * timestamp of an extension and the archive timestamp of B-LTA — digest what it timestamps with
	 * [hashAlgorithm], the [TimestampServerConfig.hashAlgorithm] of the server that will answer.
	 *
	 * DSS digests with SHA-512 unless told otherwise, whatever hash algorithm the signature uses, and
	 * a server that does not support the algorithm refuses the request with `badAlg`.
	 */
	fun applyTimestampHashAlgorithm(parameters: PAdESSignatureParameters, hashAlgorithm: HashAlgorithm) {
		val digestAlgorithm = DigestAlgorithm.forName(hashAlgorithm.dssName)
		parameters.archiveTimestampParameters.digestAlgorithm = digestAlgorithm
		parameters.signatureTimestampParameters.digestAlgorithm = digestAlgorithm
		parameters.contentTimestampParameters.digestAlgorithm = digestAlgorithm
	}
	
	/**
	 * Build a memory-efficient [PdfBoxNativeObjectFactory] that spills large documents to a
	 * temporary file once the in-heap limit is exceeded, and whose services check a document's
	 * permissions with a [SignatureRestrictionChecker] and the current [DocumentWork] as they read it.
	 *
	 * DSS would draw the pages of a signed document to compare how they look now with their signed
	 * state, with whatever memory they ask for. The factory turns that off. Only a validation report
	 * says what the comparison finds, so [DssValidationRepository] alone sets another, which draws
	 * nothing: [PageComparison][cz.pizavo.omnisign.data.pdf.PageComparison].
	 *
	 * What DSS finds changed in the objects of a document goes through an [ObjectChangesFilter], and where it puts a
	 * visible signature through a [RoundingPositionChecker].
	 */
	fun buildPdfObjectFactory(): PdfBoxNativeObjectFactory =
		WorkCheckingPdfObjectFactory().apply {
			setPdfMemoryUsageSetting(
				PdfMemoryUsageSetting.mixed(MEMORY_LIMIT_BYTES, TEMP_FILE_LIMIT_BYTES)
			)
			setPdfPermissionsChecker(SignatureRestrictionChecker())
			setPdfSignatureFieldPositionChecker(RoundingPositionChecker())
			setPdfDifferencesFinder(
				DefaultPdfDifferencesFinder().apply { setMaximalPagesAmountForVisualComparison(0) }
			)
			setPdfObjectModificationsFinder(
				DefaultPdfObjectModificationsFinder().apply { pdfObjectModificationsFilter = ObjectChangesFilter() }
			)
		}
	
	/**
	 * Eagerly build and warm the trusted sources for [useEuLotl] and [customTls] so
	 * the first validation/signing operation hits already-parsed sources instead of
	 * paying the LOTL parse on its critical path.
	 *
	 * [TrustedListRefreshScheduler][cz.pizavo.omnisign.data.service.TrustedListRefreshScheduler]
	 * calls this when a long-running host (desktop, server) starts its refresh cycle, and
	 * before every manual hard refresh, the desktop's "Refresh now" and the CLI's
	 * `config tl refresh`, so that refresh also covers lists no operation has acquired yet.
	 * The CLI's other commands never call it: each acquires the lists it needs lazily, from
	 * the on-disk cache, and downloads again only the copies older than [TL_CACHE_EXPIRATION_MS].
	 *
	 * [useEuLotl] and [customTls] must name every source the configuration uses, its profiles'
	 * included, because the sources retained for anything else are let go of (see
	 * [TrustedSourceRegistry.warmUp]). [beforeHardRefresh] tells that a manual hard refresh follows.
	 */
	fun warmUpTrustedSources(
		useEuLotl: Boolean,
		customTls: List<CustomTrustedListConfig>,
		beforeHardRefresh: Boolean = false,
	) {
		trustedSources.warmUp(useEuLotl, customTls, beforeHardRefresh)
	}
	
	/**
	 * Online-refresh every retained trusted source as one coherent set. Invoked by
	 * the global refresh cycle; cheap when upstream content is unchanged.
	 */
	fun refreshTrustedSources() {
		trustedSources.refreshAll()
	}
	
	/**
	 * Hard-refresh every retained trusted source, forcing a real network
	 * re-download regardless of cache freshness. Backs the user-initiated
	 * "Refresh now" (desktop) and `config tl refresh` (CLI); the scheduled cycle
	 * uses the cache-gated [refreshTrustedSources] instead.
	 *
	 * @return The sources that could not be refreshed, or `null` when every one of them was (see
	 *   [TrustedSourceRegistry.forceRefreshAll]).
	 */
	fun forceRefreshTrustedSources(): TrustedListRefreshFailure? =
		trustedSources.forceRefreshAll()
	
	/**
	 * Whether any retained trusted source failed to load its trust, or goes on with an older
	 * copy of a list it could not download (see [TrustedSourceRegistry.hasIncompleteTrust]).
	 * Polled by the refresh scheduler to retry soon after a failure rather than waiting a
	 * full interval.
	 */
	fun hasIncompleteTrustedSources(): Boolean = trustedSources.hasIncompleteTrust()
	
	/**
	 * Whether the shared EU LOTL currently holds trust (see [TrustedSourceRegistry.euLotlTrustLoaded]).
	 * Used by validation to distinguish "no EU trust loaded" from "certificate not on the LOTL".
	 */
	fun isEuLotlTrustLoaded(): Boolean = trustedSources.euLotlTrustLoaded()
	
	/**
	 * Set the process-global trusted-list re-download interval, in milliseconds,
	 * derived from `GlobalConfig.trustedListRefreshIntervalHours`. It applies from the
	 * next load or refresh of each source, the sources already retained included, so the
	 * refresh scheduler applies it again whenever it reads the configuration.
	 */
	fun configureTrustedListRefreshInterval(intervalMillis: Long) {
		trustedSources.cacheExpirationMillis = intervalMillis
	}
	
	/**
	 * Release the registry's shared refresh executor. Called when a long-running
	 * host shuts down; the CLI relies on daemon threads and need not call this.
	 */
	fun shutdownTrustedSources() {
		trustedSources.shutdown()
	}
	
	companion object {
		
		/**
		 * Longest string a PDF/A-1/2/3 conforming file may contain, from ISO 32000-1 Annex C
		 * Table C.1, made normative by ISO 19005-3 clause 6.1.13 test 3. Every `/Contents`
		 * reservation — signature or timestamp — is an independent string and must stay below it,
		 * or signing turns a conformant PDF/A input into a non-conformant output.
		 */
		const val PDFA_MAX_STRING_LENGTH = 32_767
		
		/**
		 * Reservation for a timestamp dictionary, replacing DSS's 9,472-byte default.
		 *
		 * Timestamp tokens measured across thirty live TSAs (including the Czech CESNET, Belgian,
		 * Greek and Spanish qualified services alongside DigiCert, Sectigo, Entrust and GlobalSign)
		 * span 1,647 to 7,672 bytes, the largest being GlobalSign's four-certificate chain. This
		 * value keeps 1.60x over that maximum, matching the ratio the signature reservation holds
		 * over its own measured maximum, and stays well below [PDFA_MAX_STRING_LENGTH].
		 *
		 * It is deliberately not raised further: a timestamp is appended on every archival renewal,
		 * so this is the one reservation whose padding accumulates over a document's lifetime.
		 */
		const val TIMESTAMP_CONTENT_SIZE = 12_288
		
		/**
		 * Load the Official Journal (OJ) keystore bundled as a classpath resource and wrap it
		 * in a [CommonTrustedCertificateSource] so DSS can verify EU LOTL pivot signatures.
		 *
		 * The keystore is the pre-configured one from the dss-demonstrations repository and
		 * contains the EC's LOTL signing certificates published in the Official Journal.
		 */
		internal fun buildOjCertificateSource(): CommonTrustedCertificateSource {
			val keystoreStream = DssServiceFactory::class.java
				.getResourceAsStream(OJ_KEYSTORE_RESOURCE)
				?: error(
					"OJ keystore not found on classpath: $OJ_KEYSTORE_RESOURCE. " +
							"Run './gradlew :shared:updateLotlKeystore' to download it, then rebuild."
				)
			
			val keystore =
				KeyStoreCertificateSource(keystoreStream, OJ_KEYSTORE_TYPE, OJ_KEYSTORE_PASSWORD.toCharArray())
			return CommonTrustedCertificateSource().also { it.importAsTrusted(keystore) }
		}
		
		/**
		 * Returns the platform-appropriate persistent directory for caching downloaded
		 * trusted lists (EU LOTL and member-state TLs).
		 *
		 * - **Windows**: `%LOCALAPPDATA%\omnisign\tl-cache` (fallback `~\AppData\Local\omnisign\tl-cache`)
		 * - **macOS**: `~/Library/Caches/omnisign/tl-cache`
		 * - **Linux / other**: `$XDG_CACHE_HOME/omnisign/tl-cache` (fallback `~/.cache/omnisign/tl-cache`)
		 *
		 * `LOCALAPPDATA` and `XDG_CACHE_HOME` count only while they hold an absolute path, as
		 * [environmentDirectory] reads them.
		 */
		internal fun tlCacheDir(): File =
			tlCacheDir(System.getProperty("os.name", ""), System.getProperty("user.home"), System::getenv)
		
		/**
		 * Resolve the directory [tlCacheDir] describes on the operating system named [osName] for the
		 * home directory [userHome].
		 *
		 * @param osName The `os.name` system property.
		 * @param userHome The `user.home` system property.
		 * @param environment Return the value of the environment variable it is given, or `null` when
		 *   it is not set.
		 */
		internal fun tlCacheDir(osName: String, userHome: String, environment: (String) -> String?): File {
			val os = osName.lowercase()
			val base = when {
				os.contains("win") -> environmentDirectory("LOCALAPPDATA", environment) ?: Path(userHome, "AppData", "Local")
				os.contains("mac") -> Path(userHome, "Library", "Caches")
				else -> environmentDirectory("XDG_CACHE_HOME", environment) ?: Path(userHome, ".cache")
			}
			return base.resolve("omnisign").resolve("tl-cache").toFile()
		}
		
		/**
		 * Build a [CommonTrustedCertificateSource] from a PEM or DER certificate file on disk.
		 * Used to supply per-TL signing certificates for custom
		 * [TLSource][eu.europa.esig.dss.tsl.source.TLSource] instances.
		 */
		internal fun buildCertSourceFromFile(certPath: String): CommonTrustedCertificateSource {
			val x509 = File(certPath).inputStream().use { stream ->
				CertificateFactory.getInstance("X.509")
					.generateCertificate(stream) as X509Certificate
			}
			val token = eu.europa.esig.dss.model.x509.CertificateToken(x509)
			return CommonTrustedCertificateSource().also { it.addCertificate(token) }
		}
		
		/**
		 * Build a [CommonTrustedCertificateSource] from resolved trust anchors (canonical DER).
		 *
		 * @return A populated source, or null when [anchors] is empty.
		 */
		internal fun buildTrustedCertSource(
			anchors: List<cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor>
		): CommonTrustedCertificateSource? {
			if (anchors.isEmpty()) return null
			val source = CommonTrustedCertificateSource()
			for (anchor in anchors) {
				val x509 = CertificateFactory.getInstance("X.509")
					.generateCertificate(anchor.der.inputStream()) as X509Certificate
				source.addCertificate(eu.europa.esig.dss.model.x509.CertificateToken(x509))
			}
			return source
		}
		
		/**
		 * Classpath locations (DER) of the national eIDAS roots that augment the
		 * platform trust for trusted-list **transport**. Each is the exact CA anchor a
		 * member-state TL endpoint chains to over TLS but JetBrains Runtime's trimmed
		 * `cacerts` omits: `AC RAIZ FNMT-RCM` (ES, tsl.digital.gob.es),
		 * `Certum Trusted Root CA` (PL, www.nccert.pl), and
		 * `Microsec e-Szigno Root CA 2009` (HU, www.nmhh.hu).
		 *
		 * Exported from a full Mozilla-tracking `cacerts` (Temurin). Extend this list
		 * only when another member-state endpoint is observed failing for a missing
		 * root — not pre-emptively, to keep the bundled set minimal.
		 */
		private val TL_TRANSPORT_ROOT_RESOURCES = listOf(
			"/tl-transport-roots/ac-raiz-fnmt-rcm.der",
			"/tl-transport-roots/certum-trusted-root-ca.der",
			"/tl-transport-roots/microsec-e-szigno-root-ca-2009.der",
		)
		
		/** Keystore type of the in-memory [configureTlTransportTrust] truststore. */
		private const val TL_TRUSTSTORE_TYPE = "PKCS12"
		
		/**
		 * Throwaway integrity password for the in-memory TL-transport truststore.
		 * **Not a secret**: the store is never persisted and holds only public CA
		 * certificates; PKCS#12 simply requires a password to seal the document.
		 */
		private const val TL_TRUSTSTORE_PASSWORD = "omnisign-tl-transport"
		
		/**
		 * In-memory PKCS#12 truststore for trusted-list **transport**: the running
		 * JVM's default trust anchors augmented with the bundled national eIDAS roots
		 * in [TL_TRANSPORT_ROOT_RESOURCES].
		 *
		 * Built once per process — the trust material is constant and shared by every
		 * online loader, so re-enumerating the platform anchors and re-serializing the
		 * keystore on each loader would be wasted work.
		 *
		 * On a JVM whose `cacerts` already carries these roots (Temurin on the
		 * server/CLI) the augmentation is a harmless superset; on JetBrains Runtime
		 * (desktop), whose trimmed `cacerts` omits them, it supplies the otherwise
		 * missing anchors so the ES/PL/HU member-state lists can be fetched over TLS.
		 * Full certification-path validation is preserved — no trust-all strategy is
		 * used, so transport authenticity is not weakened.
		 */
		private val tlTransportTrustStore: DSSDocument by lazy { buildTlTransportTrustStore() }
		
		/**
		 * Apply the augmented [tlTransportTrustStore] to [loader] so trusted-list
		 * downloads succeed on JVMs whose default `cacerts` lacks the bundled national
		 * roots. The supplied truststore **replaces** the loader's default SSL trust
		 * (Apache's builder does not union a configured store with `cacerts`), which is
		 * why [tlTransportTrustStore] is itself a superset of the platform anchors.
		 */
		internal fun configureTlTransportTrust(loader: CommonsDataLoader) {
			loader.setSslTruststore(tlTransportTrustStore)
			loader.setSslTruststoreType(TL_TRUSTSTORE_TYPE)
			loader.setSslTruststorePassword(TL_TRUSTSTORE_PASSWORD.toCharArray())
		}
		
		/**
		 * Give [loader] [timeoutMillis] for each of its waits: connecting, getting a connection from
		 * its pool, the response, and each read.
		 *
		 * Apache HttpClient 5, which DSS's loaders run on, sets a connection's socket timeout to the
		 * request's response timeout before each exchange, so a loader given only a connect and a
		 * socket timeout waits up to DSS's default response timeout, 60 seconds, for each part of an
		 * answer, whatever was configured.
		 */
		internal fun applyTimeout(loader: CommonsDataLoader, timeoutMillis: Int) {
			loader.timeoutConnection = timeoutMillis
			loader.timeoutConnectionRequest = timeoutMillis
			loader.timeoutResponse = timeoutMillis
			loader.timeoutSocket = timeoutMillis
		}
		
		/**
		 * Have [loader] send each request through [proxy], the proxy the configuration sets, with its
		 * credentials and bypassed for the hosts it excludes. Without one, the request goes through
		 * the proxy the JVM's default proxy selector names for its URL, as Apache HttpClient's
		 * `useSystemProperties` does: the one the JVM's `http.proxyHost` and `https.proxyHost`
		 * properties set, bypassed for the hosts `http.nonProxyHosts` lists, or, with
		 * `java.net.useSystemProxies` set, the one the operating system's settings name (see
		 * [cz.pizavo.omnisign.data.util.followSystemProxySettings]). The CLI puts a selector of its
		 * own in its place where the proxy environment variables apply.
		 *
		 * DSS leaves a loader connecting directly, whatever the JVM is told, unless it is asked.
		 * Every loader built here and by [TrustedSourceRegistry] is: those of the timestamp server,
		 * the OCSP and CRL requests, the trusted lists and, through [AiaDataLoader], the issuer
		 * downloads. Each is a [ProxyAuthDataLoader], which answers a proxy's `Negotiate`, `NTLM`,
		 * `Digest` or `Basic` challenge. The proxies of a selector that is a [ProxyLoginSource], as the
		 * CLI's is, get the usernames and passwords it knows. Those of any other get none, so only
		 * `Negotiate` is answered there, with the operating system's Kerberos login.
		 */
		internal fun applyProxy(loader: CommonsDataLoader, proxy: ProxyConfig?) {
			loader.isUseSystemProperties = true
			loader.proxyConfig = proxy
		}

		/**
		 * The DSS proxy settings of [proxy], the same for `http` and `https` URLs, with its
		 * credentials when it has a username and there is a [password]. An IPv6 address it is bypassed
		 * for stands there with the brackets of a URL too, as DSS and [ProxyConfigSelector] compare the
		 * entries with the host of the request's URL.
		 */
		internal fun proxySettings(proxy: HttpProxyConfig, password: Sensitive<String>?): ProxyConfig {
			val username = proxy.username
			val properties = ProxyProperties().apply {
				host = proxy.host
				port = proxy.port
				excludedHosts = proxy.bypassHosts.flatMap { if (':' in it) listOf(it, "[$it]") else listOf(it) }
				if (username != null && password != null) {
					user = username
					setPassword(password.value.toCharArray())
				}
			}
			return ProxyConfig().apply {
				httpProperties = properties
				httpsProperties = properties
			}
		}

		/**
		 * Build [tlTransportTrustStore]: load every platform trust anchor under a
		 * distinct alias, add each bundled root from [TL_TRANSPORT_ROOT_RESOURCES] the
		 * platform does not already trust (deduplicated by encoded form, so a full
		 * `cacerts` gains no duplicate), and serialize the result to an in-memory
		 * PKCS#12 document.
		 */
		private fun buildTlTransportTrustStore(): DSSDocument {
			val keyStore = KeyStore.getInstance(TL_TRUSTSTORE_TYPE).apply { load(null, null) }
			val certFactory = CertificateFactory.getInstance("X.509")
			
			val platformAnchors = platformTrustAnchors()
			platformAnchors.forEachIndexed { index, anchor ->
				keyStore.setCertificateEntry("default-$index", anchor)
			}
			
			val trusted = platformAnchors.toHashSet()
			TL_TRANSPORT_ROOT_RESOURCES.forEachIndexed { index, resource ->
				val root = DssServiceFactory::class.java.getResourceAsStream(resource)?.use { stream ->
					certFactory.generateCertificate(stream) as X509Certificate
				} ?: error("Bundled TL-transport root not found on classpath: $resource")
				if (trusted.add(root)) {
					keyStore.setCertificateEntry("bundled-$index", root)
				}
			}
			
			val bytes = ByteArrayOutputStream().use { out ->
				keyStore.store(out, TL_TRUSTSTORE_PASSWORD.toCharArray())
				out.toByteArray()
			}
			return InMemoryDocument(bytes)
		}
		
		/**
		 * The running JVM's default X.509 trust anchors — the issuers a default
		 * [TrustManagerFactory] (initialized from the platform `cacerts`) would accept.
		 * Empty only on a JVM exposing no default [X509TrustManager], which does not
		 * occur in practice.
		 */
		private fun platformTrustAnchors(): List<X509Certificate> {
			val trustManagerFactory =
				TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
			trustManagerFactory.init(null as KeyStore?)
			return trustManagerFactory.trustManagers
				.filterIsInstance<X509TrustManager>()
				.firstOrNull()
				?.acceptedIssuers
				?.toList()
				.orEmpty()
		}
		
		/** System property toggling JDK AIA *caIssuers* fetching during path building. */
		private const val AIA_CA_ISSUERS_PROPERTY = "com.sun.security.enableAIAcaIssuers"
		
		/**
		 * System property holding the allowlist of permitted AIA fetch locations
		 * (deny-all by default on recent JDKs).
		 */
		private const val ALLOWED_AIA_LOCATIONS_PROPERTY = "com.sun.security.allowedAIALocations"
		
		/**
		 * The single AIA location permitted by [enableAiaCaIssuerFetching]: DigiCert's
		 * public certificate repository, source of the one intermediate the known
		 * incomplete-chain endpoint (`eidas.gov.ie`) omits.
		 */
		private const val DIGICERT_AIA_REPOSITORY = "http://cacerts.digicert.com"
		
		/**
		 * Enable JDK AIA *caIssuers* fetching, narrowly allowlisted to DigiCert's public
		 * certificate repository, so trusted-list endpoints that serve an **incomplete**
		 * TLS chain can still be validated.
		 *
		 * Some member-state endpoints (currently `eidas.gov.ie`) present only their leaf
		 * certificate, omitting the intermediate CA. Adding a *root* (as the bundled
		 * [TL_TRANSPORT_ROOT_RESOURCES] do) cannot bridge a missing *intermediate*;
		 * instead the JDK must fetch it from the leaf's Authority Information Access
		 * `caIssuers` URL. That fetching is off by default ([AIA_CA_ISSUERS_PROPERTY])
		 * and, on recent JDKs, additionally gated by a deny-all
		 * [ALLOWED_AIA_LOCATIONS_PROPERTY] filter — so both are set.
		 *
		 * The allowlist is pinned to [DIGICERT_AIA_REPOSITORY] alone: it confines
		 * fetches to one public CA repository (no SSRF surface from arbitrary AIA URLs
		 * in hostile certificates), and trust is unaffected regardless — a fetched
		 * intermediate must still chain to a trusted root, so a spoofed or compromised
		 * repository can at worst deny service, never forge trust. Fetching is a pure
		 * fallback: a complete chain never triggers it.
		 *
		 * Both properties are process-global and read by the JDK before the first TLS
		 * handshake, so call this once at host startup ahead of any network use. A value
		 * an operator has already set for either property is respected and left intact:
		 * [AIA_CA_ISSUERS_PROPERTY] as a system property, and [ALLOWED_AIA_LOCATIONS_PROPERTY]
		 * as a system property or in the JDK's `java.security` file, where the JDK reads it as
		 * a security property that a system property of the same name overrides. That file
		 * ships it empty, the deny-all default, so only a value that is not blank there counts
		 * as the operator's. An operator's allowlist that leaves out [DIGICERT_AIA_REPOSITORY]
		 * keeps the endpoints with an incomplete chain unreachable.
		 */
		fun enableAiaCaIssuerFetching() {
			if (System.getProperty(AIA_CA_ISSUERS_PROPERTY) == null) {
				System.setProperty(AIA_CA_ISSUERS_PROPERTY, "true")
			}
			val operatorAllowlist = System.getProperty(ALLOWED_AIA_LOCATIONS_PROPERTY)
				?: Security.getProperty(ALLOWED_AIA_LOCATIONS_PROPERTY)?.takeIf { it.isNotBlank() }
			if (operatorAllowlist == null) {
				System.setProperty(ALLOWED_AIA_LOCATIONS_PROPERTY, DIGICERT_AIA_REPOSITORY)
			}
		}
		
		/**
		 * Inspect a post-refresh [TLValidationJobSummary] and return localizable warnings for the
		 * trusted lists that supply no trust, or an empty list when every list does.
		 *
		 * [MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE] names the hosts of the lists that
		 * could not be downloaded: a list of trusted lists, such as the EU LOTL, and the member-state
		 * and standalone lists. A job that loaded a list of trusted lists before goes on refreshing
		 * the lists it pointed to when the list itself cannot be downloaded, so those that cannot be
		 * either are named with it. [MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED] names
		 * those of the downloaded lists that [strategy] keeps out of the trust because their
		 * signature could not be verified. A list of trusted lists kept out is named alone, since
		 * none of the lists it points to is used then. [MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE]
		 * names the other downloaded lists that DSS could not read as a trusted list, such as a custom
		 * list without a signing certificate whose address serves another XML document: DSS takes no
		 * certificate from those and only logs it. What is no XML at all counts as not downloaded, and so
		 * does whatever else is no trusted list, or cannot be cached, while a cached copy is one or cannot
		 * be read ([TrustedListCacheLoader]). The first argument of each warning is the English count phrase
		 * so a localizing frontend can re-render it in the target language's plural.
		 *
		 * Partial parse failures (e.g., old certificate entries inside an otherwise intact TL) are
		 * treated as non-actionable noise and omitted intentionally.
		 *
		 * @param strategy The synchronization strategy of the job that produced [summary].
		 */
		internal fun collectTlWarnings(
			summary: TLValidationJobSummary,
			strategy: SynchronizationStrategy<TLInfo, LOTLInfo>,
		): List<LocalizableText> {
			val (lotls, keptOutLotls) = summary.lotlInfos.filter { it.isDownloaded() }
				.partition { strategy.canBeSynchronized(it) }
			val (lists, keptOutLists) = listsInUse(summary, strategy).filter { it.isDownloaded() }
				.partition { strategy.canBeSynchronized(it) }

			return listOfNotNull(
				trustedListWarning(
					MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE,
					undownloadedListHosts(summary, strategy),
				),
				trustedListWarning(
					MessageKey.WARNING_TRUSTED_LIST_SIGNATURE_UNVERIFIED,
					(keptOutLotls + keptOutLists).map { extractTlHost(it.url) },
				),
				trustedListWarning(
					MessageKey.WARNING_TRUSTED_LIST_CONTENT_UNREADABLE,
					(lotls + lists).filter { it.parsingCacheInfo?.isResultExist != true }.map { extractTlHost(it.url) },
				),
			)
		}

		/**
		 * The hosts of the lists the refresh that produced [summary] could not download, those
		 * [collectTlWarnings] names in [MessageKey.WARNING_TRUSTED_LIST_REFRESH_INCOMPLETE]: a list of
		 * trusted lists, such as the EU LOTL, and the member-state and standalone lists, but not the
		 * lists that a list of trusted lists [strategy] keeps out points to.
		 *
		 * @param strategy The synchronization strategy of the job that produced [summary].
		 */
		internal fun undownloadedListHosts(
			summary: TLValidationJobSummary,
			strategy: SynchronizationStrategy<TLInfo, LOTLInfo>,
		): List<String> =
			(summary.lotlInfos + listsInUse(summary, strategy))
				.filterNot { it.isDownloaded() }
				.map { extractTlHost(it.url) }

		/**
		 * The trusted lists of [summary] whose trust can be used: those a list of trusted lists
		 * points to, unless [strategy] keeps that list out because its signature could not be
		 * verified, and those given directly. A list of trusted lists that could not be downloaded
		 * still counts, since a job that loaded it before goes on refreshing the lists it pointed to.
		 */
		private fun listsInUse(
			summary: TLValidationJobSummary,
			strategy: SynchronizationStrategy<TLInfo, LOTLInfo>,
		): List<TLInfo> =
			summary.lotlInfos.filter { !it.isDownloaded() || strategy.canBeSynchronized(it) }.flatMap { it.tlInfos } +
				summary.otherTLInfos

		/**
		 * Whether the refresh that produced [summary] downloaded any of the lists its job was given,
		 * from its source or the cache: a list of trusted lists, or a trusted list given directly
		 * rather than through a list of trusted lists.
		 *
		 * The lists a list of trusted lists points to do not count. A job that loaded the EU LOTL
		 * before goes on refreshing the lists it pointed to when the EU LOTL itself cannot be
		 * downloaded, and such a refresh has not refreshed the EU LOTL.
		 */
		internal fun downloadedAnySource(summary: TLValidationJobSummary): Boolean =
			summary.lotlInfos.any { it.isDownloaded() } || summary.otherTLInfos.any { it.isDownloaded() }

		/** Whether the trusted list this describes was downloaded, from its source or the cache. */
		private fun TLInfo.isDownloaded(): Boolean =
			!downloadCacheInfo.isError && downloadCacheInfo.isResultExist

		/** A warning under [key] that names [hosts], or `null` when there are none. */
		private fun trustedListWarning(key: MessageKey, hosts: List<String>): LocalizableText? =
			if (hosts.isEmpty()) null
			else LocalizableText.of(key, pluralLists(hosts.size), hosts.joinToString(", "))
		
		/** English count phrase for [count] trusted lists, baked as a warning argument for locale re-pluralization. */
		private fun pluralLists(count: Int): String =
			if (count == 1) "1 trusted list" else "$count trusted lists"
		
		/**
		 * Extract a short, human-readable host label from a trusted list [url].
		 * The host is read from the URL as [shownUrl] shows it, which is the label itself if no host can
		 * be read from it, because the label ends in warnings that the server sends to its clients.
		 */
		private fun extractTlHost(url: String): String {
			val shown = shownUrl(url)
			return runCatching { java.net.URI(shown).host }.getOrNull() ?: shown
		}
		
		private const val HTTPS_PORT = 443
		private const val HTTP_PORT = 80
		private const val MEMORY_LIMIT_BYTES = 32L * 1024 * 1024
		private const val TEMP_FILE_LIMIT_BYTES = 2L * 1024 * 1024 * 1024
		private const val DEFAULT_TIMEOUT = 30_000

		/** How long the downloads of one [TrustSearch] may take in all. */
		private val SEARCH_MAX_TIME = 30.seconds

		/** How many addresses one [TrustSearch] may ask. */
		private const val SEARCH_MAX_ADDRESSES = 20
		
		/**
		 * Process-global timeout (ms) for fetching trusted-list XML, which [applyTimeout] gives to
		 * connecting and to every wait for the answer.
		 *
		 * Decoupled from the per-config OCSP/CRL revocation timeout because the EU
		 * LOTL source is shared across every profile and cannot carry a per-profile
		 * timeout — a single shared value is the only coherent choice.
		 */
		internal const val TL_FETCH_TIMEOUT_MS = 30_000
		
		/** URL of the EU List of Trusted Lists (LOTL) XML document. */
		const val EU_LOTL_URL = "https://ec.europa.eu/tools/lotl/eu-lotl.xml"
		
		/** Classpath location of the pre-built Official Journal (OJ) keystore. */
		const val OJ_KEYSTORE_RESOURCE = "/lotl-keystore.p12"
		
		/** Keystore type for the OJ keystore. */
		const val OJ_KEYSTORE_TYPE = "PKCS12"
		
		/**
		 * Well-known password for the pre-built OJ keystore from the EU DSS demonstrations
		 * repository. This is **not a secret** — the keystore contains only public LOTL
		 * signing certificates published in the Official Journal of the EU and is distributed
		 * openly by the European Commission.
		 */
		const val OJ_KEYSTORE_PASSWORD = "dss-password"
		
		/**
		 * 4 hours — how long a cached TL response is considered fresh before re-downloading.
		 *
		 * Matches the default of [cz.pizavo.omnisign.domain.model.config.GlobalConfig.trustedListRefreshIntervalHours],
		 * which supersedes it once a host's refresh scheduler primes; see there for why the
		 * interval stays under the ETSI policy's 6-hour `TLFreshness` limit.
		 */
		const val TL_CACHE_EXPIRATION_MS = 4 * 60 * 60 * 1000L
		
		/** Sentinel for [FileCacheDataLoader.setCacheExpirationTime]: never re-download. */
		const val CACHE_NEVER_EXPIRE = -1L
	}
}
