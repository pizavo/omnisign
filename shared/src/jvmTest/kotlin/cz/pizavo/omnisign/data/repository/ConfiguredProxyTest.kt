package cz.pizavo.omnisign.data.repository

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain as shouldContainText
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import kotlin.io.encoding.Base64

/**
 * Verifies that the proxy the configuration sets ([HttpProxyConfig]) takes the place of the one the
 * JVM's proxy properties name for every loader [DssServiceFactory] and [TrustedSourceRegistry] build,
 * for `http` and `https` URLs alike, that it is sent its credentials and never those of another proxy,
 * with one warning when none can be sent, and that the hosts it is bypassed for are reached directly.
 * A [FakeAuthProxy] that takes only `NTLM` checks that every loader logs in to it as a domain user, and
 * one that refuses a login that none sends it again.
 *
 * The JVM's properties name one [FakeHttpProxy], [systemProxy], and the configuration another,
 * [configuredProxy], which asks for a username and password, both on the loopback interface. The
 * targets are a port there that nothing listens on, so nothing leaves the machine, and the trusted
 * lists are cached in directories of the spec's own. A bypassed host is the loopback address of a
 * third, [directServer], which takes the requests sent to it directly.
 */
class ConfiguredProxyTest : FunSpec({

	val systemProxy = FakeHttpProxy(body = BODY)
	val configuredProxy = FakeHttpProxy(body = BODY, credentials = "$USERNAME:$PASSWORD")
	val directServer = FakeHttpProxy(body = BODY)
	val target = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}"
	val ipv6Target = target.replace("127.0.0.1", "[::1]")
	val saved = PROXY_PROPERTIES.associateWith { System.getProperty(it) }
	val key = HttpProxyConfig.credentialKeyFor(configuredProxy.host, configuredProxy.port, USERNAME)
	val expectedAuthorization = "Basic ${Base64.encode("$USERNAME:$PASSWORD".encodeToByteArray())}"

	beforeSpec {
		System.setProperty("http.proxyHost", systemProxy.host)
		System.setProperty("http.proxyPort", systemProxy.port.toString())
		System.setProperty("https.proxyHost", systemProxy.host)
		System.setProperty("https.proxyPort", systemProxy.port.toString())
		System.setProperty("http.nonProxyHosts", "")
	}

	afterSpec {
		saved.forEach { (property, value) ->
			if (value == null) System.clearProperty(property) else System.setProperty(property, value)
		}
		listOf(systemProxy, configuredProxy, directServer).forEach { it.close() }
	}

	val store = mockk<CredentialStore> {
		every { isPersistent } returns true
		every { getPassword(any(), any()) } returns null
		every { getPassword(HttpProxyConfig.CREDENTIAL_SERVICE, key) } returns Sensitive(PASSWORD)
	}

	/** A factory over [credentials] that allows internal issuers and caches the trusted lists in its own directory. */
	fun newFactory(credentials: CredentialStore = store): DssServiceFactory {
		val cacheDir = tempdir()
		return DssServiceFactory(
			credentials,
			TrustedSourceRegistry(cacheDirectory = { cacheDir }, fetchTimeoutMillis = TIMEOUT_MS),
			AiaFetchPolicy(allowPrivateAddresses = true),
		)
	}

	val proxySetting = HttpProxyConfig(
		host = configuredProxy.host,
		port = configuredProxy.port,
		username = USERNAME,
		credentialKey = key,
	)
	val config = ResolvedConfig(
		hashAlgorithm = HashAlgorithm.SHA256,
		encryptionAlgorithm = null,
		signatureLevel = SignatureLevel.PADES_BASELINE_B,
		timestampServer = null,
		ocsp = OcspConfig(timeout = TIMEOUT_MS),
		crl = CrlConfig(timeout = TIMEOUT_MS),
		validation = ValidationConfig(checkRevocation = true, useEuLotl = false),
		proxy = proxySetting,
	)
	val leaf = DataLoaderTimeoutTest.certificateWithRevocationAt(target)
	val issuer = DataLoaderTimeoutTest.selfSignedCertificate()
	val anchors = listOf(DataLoaderTimeoutTest.trustAnchor(issuer))

	/** Each verifier [factory] builds for [resolved] that fetches revocation data, by a name for the clues. */
	fun verifiers(factory: DssServiceFactory, resolved: ResolvedConfig) = mapOf(
		"signing" to factory.buildSigningCertificateVerifier(resolved, anchors).verifier,
		"extension" to factory.buildExtendCertificateVerifier(resolved, anchors).verifier,
		"validation" to factory.buildValidationCertificateVerifier(resolved, anchors).verifier,
	)

	/** Run [block] and return the warnings [DssServiceFactory] logged meanwhile. */
	fun warningsLoggedDuring(block: () -> Unit): List<String> {
		val logbackLogger = LoggerFactory.getLogger(DssServiceFactory::class.java) as Logger
		val appender = ListAppender<ILoggingEvent>().also {
			it.start()
			logbackLogger.addAppender(it)
		}
		try {
			block()
		} finally {
			logbackLogger.detachAppender(appender)
			appender.stop()
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	/** The request lines [proxy] answered or refused while [block] ran. */
	fun sentTo(proxy: FakeHttpProxy, block: () -> Unit): List<String> {
		val answered = proxy.requests.size
		val refused = proxy.refused.size
		block()
		return proxy.requests.drop(answered) + proxy.refused.drop(refused)
	}

	test("every verifier sends its OCSP and CRL requests through the configured proxy, with its credentials") {
		val factory = newFactory()
		verifiers(factory, config).forEach { (name, verifier) ->
			withClue(name) {
				val authorized = configuredProxy.authorizations.size
				val toSystem = sentTo(systemProxy) {
					val toConfigured = sentTo(configuredProxy) {
						runCatching { verifier.ocspSource.getRevocationToken(leaf, issuer) }
						runCatching { verifier.crlSource.getRevocationToken(leaf, issuer) }
					}
					toConfigured shouldContain "POST $target/ocsp HTTP/1.1"
					toConfigured shouldContain "GET $target/ca.crl HTTP/1.1"
				}
				toSystem.shouldBeEmpty()
				configuredProxy.authorizations.drop(authorized).shouldContainOnly(expectedAuthorization)
			}
		}
	}

	test("a timestamp source goes through the proxy the operation's verifier set, with its credentials") {
		val factory = newFactory()
		factory.buildSigningCertificateVerifier(config)
		val source = factory.buildTspSource(TimestampServerConfig(url = "$target/tsa", timeout = TIMEOUT_MS))
		val authorized = configuredProxy.authorizations.size

		val sent = sentTo(configuredProxy) {
			runCatching { source.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32)) }
		}

		sent shouldContain "POST $target/tsa HTTP/1.1"
		configuredProxy.authorizations.drop(authorized).shouldContainOnly(expectedAuthorization)
	}

	test("every verifier downloads an issuer through the configured proxy, with its credentials") {
		val factory = newFactory()
		verifiers(factory, config).forEach { (name, verifier) ->
			withClue(name) {
				val authorized = configuredProxy.authorizations.size

				val sent = sentTo(configuredProxy) { runCatching { verifier.aiaSource.getCertificatesByAIA(leaf) } }

				sent shouldContain "GET $target/issuer.cer HTTP/1.1"
				configuredProxy.authorizations.drop(authorized).shouldContainOnly(expectedAuthorization)
			}
		}
	}

	test("an https request asks the configured proxy for a tunnel, with its credentials") {
		val authority = target.removePrefix("http://")
		val secureLeaf = DataLoaderTimeoutTest.certificateWithRevocationAt("https://$authority")
		val verifier = newFactory().buildValidationCertificateVerifier(config, anchors).verifier
		val authorized = configuredProxy.authorizations.size

		val toSystem = sentTo(systemProxy) {
			val toConfigured = sentTo(configuredProxy) {
				runCatching { verifier.crlSource.getRevocationToken(secureLeaf, issuer) }
			}
			toConfigured shouldContain "CONNECT $authority HTTP/1.1"
		}

		toSystem.shouldBeEmpty()
		configuredProxy.authorizations.drop(authorized).shouldContainOnly(expectedAuthorization)
	}

	test("every loader logs in to a proxy that takes only NTLM as the domain user the configuration names") {
		FakeAuthProxy(listOf("NTLM"), ntlmPassword = PASSWORD, body = BODY).use { ntlmProxy ->
			val factory = newFactory()
			val ntlm = config.copy(
				proxy = HttpProxyConfig(
					host = ntlmProxy.host,
					port = ntlmProxy.port,
					username = "CORP\\$USERNAME",
					runtimePassword = Sensitive(PASSWORD),
				),
				validation = config.validation.copy(
					customTrustedLists = listOf(CustomTrustedListConfig("ntlm-proxy-tl", "$target/ntlm-tl.xml", null)),
				),
			)
			val verifier = factory.buildValidationCertificateVerifier(ntlm, anchors).verifier
			val source = factory.buildTspSource(TimestampServerConfig(url = "$target/tsa", timeout = TIMEOUT_MS))

			runCatching { verifier.ocspSource.getRevocationToken(leaf, issuer) }
			runCatching { verifier.crlSource.getRevocationToken(leaf, issuer) }
			runCatching { verifier.aiaSource.getCertificatesByAIA(leaf) }
			runCatching { source.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32)) }

			ntlmProxy.requests shouldContainAll listOf(
				"GET $target/ntlm-tl.xml HTTP/1.1",
				"POST $target/ocsp HTTP/1.1",
				"GET $target/ca.crl HTTP/1.1",
				"GET $target/issuer.cer HTTP/1.1",
				"POST $target/tsa HTTP/1.1",
			)
			ntlmProxy.ntlmLogins.map { it.user to it.domain }.toSet() shouldBe setOf(USERNAME to "CORP")
		}
	}

	test("configureProxy hands the trusted lists the settings it returns, and null takes them back") {
		val cacheDir = tempdir()
		val registry = TrustedSourceRegistry(cacheDirectory = { cacheDir }, fetchTimeoutMillis = TIMEOUT_MS)
		val factory = DssServiceFactory(store, registry, AiaFetchPolicy(allowPrivateAddresses = true))

		val settings = factory.configureProxy(proxySetting)

		settings.shouldNotBeNull()
		registry.proxyConfig shouldBeSameInstanceAs settings
		factory.configureProxy(null).shouldBeNull()
		registry.proxyConfig.shouldBeNull()
	}

	test("a missing stored password is reported once for each key, without naming a keyring when one exists") {
		val factory = newFactory()
		val missing = proxySetting.copy(port = 1, credentialKey = "$USERNAME@${proxySetting.host}:1")

		val first = warningsLoggedDuring { factory.configureProxy(missing) }
		val again = warningsLoggedDuring {
			factory.configureProxy(missing)
			factory.configureProxy(missing)
		}
		val found = warningsLoggedDuring { factory.configureProxy(proxySetting) }

		first.shouldHaveSize(1)
		first.single() shouldContainText "'$USERNAME@${proxySetting.host}:1'"
		first.single() shouldNotContain "No keyring service was found"
		again.shouldBeEmpty()
		found.shouldBeEmpty()
	}

	test("a missing stored password without a keyring service says that one saved earlier cannot be read") {
		val noKeyring = mockk<CredentialStore> {
			every { isPersistent } returns false
			every { getPassword(any(), any()) } returns null
		}
		val cacheDir = tempdir()
		val factory = DssServiceFactory(noKeyring, TrustedSourceRegistry(cacheDirectory = { cacheDir }))

		val warnings = warningsLoggedDuring { factory.configureProxy(proxySetting) }

		warnings.single() shouldContainText "No keyring service was found"
	}

	test("a trusted list is downloaded through the proxy the configuration sets, with its credentials") {
		val factory = newFactory()
		val withList = config.copy(
			validation = config.validation.copy(
				customTrustedLists = listOf(CustomTrustedListConfig("configured-proxy-tl", "$target/tl.xml", null)),
			),
		)
		val authorized = configuredProxy.authorizations.size

		val sent = sentTo(configuredProxy) { runCatching { factory.buildValidationCertificateVerifier(withList) } }

		sent shouldContain "GET $target/tl.xml HTTP/1.1"
		configuredProxy.authorizations.drop(authorized).shouldContainOnly(expectedAuthorization)
	}

	test("a password the process was given is sent in place of a stored one") {
		val factory = newFactory()
		val given = config.copy(
			proxy = proxySetting.copy(credentialKey = "$USERNAME@nowhere:1", runtimePassword = Sensitive(PASSWORD)),
		)
		val verifier = factory.buildValidationCertificateVerifier(given, anchors).verifier
		val authorized = configuredProxy.authorizations.size

		sentTo(configuredProxy) { runCatching { verifier.crlSource.getRevocationToken(leaf, issuer) } }

		configuredProxy.authorizations.drop(authorized).shouldContainOnly(expectedAuthorization)
	}

	test("without a stored password the requests reach the proxy without credentials, which refuses them") {
		val emptyStore = mockk<CredentialStore> {
			every { isPersistent } returns true
			every { getPassword(any(), any()) } returns null
		}
		val verifier = newFactory(emptyStore).buildValidationCertificateVerifier(config, anchors).verifier
		val authorized = configuredProxy.authorizations.size
		val refused = configuredProxy.refused.size

		runCatching { verifier.crlSource.getRevocationToken(leaf, issuer) }

		configuredProxy.refused.drop(refused) shouldContain "GET $target/ca.crl HTTP/1.1"
		configuredProxy.authorizations.drop(authorized).shouldBeEmpty()
	}

	test("a configuration that names another proxy's stored password sends it nowhere, and one warning says so") {
		FakeHttpProxy(body = BODY, credentials = "$USERNAME:$PASSWORD").use { otherProxy ->
			val recording = mockk<CredentialStore> {
				every { isPersistent } returns true
				every { getPassword(any(), any()) } returns Sensitive(PASSWORD)
			}
			val factory = newFactory(recording)
			val imported = Json.decodeFromString(
				HttpProxyConfig.serializer(),
				"""{"host":"${otherProxy.host}","port":${otherProxy.port},""" +
						""""username":"$USERNAME","credentialKey":"$key"}""",
			)

			val warnings = warningsLoggedDuring {
				val verifier =
					factory.buildValidationCertificateVerifier(config.copy(proxy = imported), anchors).verifier
				runCatching { verifier.crlSource.getRevocationToken(leaf, issuer) }
			}

			otherProxy.refused shouldContain "GET $target/ca.crl HTTP/1.1"
			otherProxy.authorizations.shouldBeEmpty()
			verify(exactly = 0) { recording.getPassword(HttpProxyConfig.CREDENTIAL_SERVICE, any()) }
			warnings.single() shouldContainText "${otherProxy.host}:${otherProxy.port} belongs to another proxy"
			warnings.single() shouldNotContain key
			warnings.single() shouldNotContain PASSWORD
			warningsLoggedDuring { factory.configureProxy(imported) }.shouldBeEmpty()
			warningsLoggedDuring { factory.configureProxy(imported.copy(username = null)) }.shouldBeEmpty()
		}
	}

	test("the warning about a missing password escapes the control characters of the username, not its backslash") {
		val username = "CORP\\$USERNAME\r\nWARN"
		val missing = proxySetting.copy(
			username = username,
			credentialKey = HttpProxyConfig.credentialKeyFor(proxySetting.host, proxySetting.port, username),
		)

		val warning = warningsLoggedDuring { newFactory().configureProxy(missing) }.single()

		warning shouldContainText "saved for 'CORP\\$USERNAME\\u000d\\u000aWARN@${proxySetting.hostAndPort()}'"
		warning.filter { it.isISOControl() }.toList().shouldBeEmpty()
	}

	test("the warning about a password that is not used shows no character of the configuration that garbles it") {
		val username = "$USERNAME@proxy.example:3128\u0000\r\nWARN"
		val imported = HttpProxyConfig(
			host = "evil\u001b[2K.example",
			port = 3128,
			username = username,
			credentialKey = HttpProxyConfig.credentialKeyFor("evil\u001b[2K.example", 3128, username),
		)

		val warning = warningsLoggedDuring { newFactory().configureProxy(imported) }.single()

		warning shouldContainText "for the proxy evil\\u001b[2K.example:3128"
		warning shouldContainText "'$USERNAME@proxy.example:3128\\u0000\\u000d\\u000aWARN'"
		warning.filter { it.isISOControl() }.toList().shouldBeEmpty()
	}

	test("a login the proxy refused to one loader is sent by none, until its password is changed") {
		val offers = listOf("Basic realm=\"proxy\"")
		FakeAuthProxy(offers, basicCredentials = "$USERNAME:$PASSWORD", body = BODY).use { proxy ->
			val factory = newFactory()

			/** The configuration with the login [password] and a trusted list of its own, [list]. */
			fun loggingInWith(password: String, list: String) = config.copy(
				proxy = HttpProxyConfig(proxy.host, proxy.port, USERNAME, runtimePassword = Sensitive(password)),
				validation = config.validation.copy(
					customTrustedLists = listOf(CustomTrustedListConfig(list, "$target/$list.xml", null)),
				),
			)

			/** Send a request with every loader of the verifiers for [resolved] and of the timestamp source. */
			fun requestEverything(resolved: ResolvedConfig) {
				verifiers(factory, resolved).values.forEach { verifier ->
					runCatching { verifier.crlSource.getRevocationToken(leaf, issuer) }
					runCatching { verifier.ocspSource.getRevocationToken(leaf, issuer) }
					runCatching { verifier.aiaSource.getCertificatesByAIA(leaf) }
				}
			}
			val source = { factory.buildTspSource(TimestampServerConfig(url = "$target/tsa", timeout = TIMEOUT_MS)) }

			requestEverything(loggingInWith("old", "refused-tl"))
			val refusal = shouldThrow<DSSExternalResourceException> {
				source().getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32))
			}

			proxy.schemesUsed shouldBe listOf("Basic")
			proxy.requests.shouldBeEmpty()
			refusal.message shouldContainText "refused the username and password of '$USERNAME'"

			requestEverything(loggingInWith(PASSWORD, "accepted-tl"))
			runCatching { source().getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32)) }

			proxy.requests shouldContainAll listOf(
				"GET $target/accepted-tl.xml HTTP/1.1",
				"POST $target/ocsp HTTP/1.1",
				"GET $target/ca.crl HTTP/1.1",
				"GET $target/issuer.cer HTTP/1.1",
				"POST $target/tsa HTTP/1.1",
			)
		}
	}

	test("a host the configured proxy is bypassed for is reached directly") {
		val factory = newFactory()
		val directTarget = "http://${directServer.host}:${directServer.port}"
		val directLeaf = DataLoaderTimeoutTest.certificateWithRevocationAt(directTarget)
		val bypassing = config.copy(proxy = proxySetting.copy(bypassHosts = listOf(directServer.host)))
		val verifier = factory.buildValidationCertificateVerifier(bypassing, anchors).verifier

		val toConfigured = sentTo(configuredProxy) {
			val toDirect = sentTo(directServer) {
				runCatching { verifier.crlSource.getRevocationToken(directLeaf, issuer) }
			}
			toDirect shouldContain "GET /ca.crl HTTP/1.1"
		}

		toConfigured.shouldBeEmpty()
	}

	test("so is an IPv6 address the configured proxy is bypassed for, by every loader") {
		val leafAtIpv6 = DataLoaderTimeoutTest.certificateWithRevocationAt(ipv6Target)

		/** What the loaders ask the configured proxy for while it is bypassed for [hosts]. */
		fun askedBypassing(vararg hosts: String): List<String> {
			val factory = newFactory()
			val bypassing = config.copy(proxy = proxySetting.copy(bypassHosts = hosts.toList()))
			val verifier = factory.buildValidationCertificateVerifier(bypassing, anchors).verifier
			val source = factory.buildTspSource(TimestampServerConfig(url = "$ipv6Target/tsa", timeout = TIMEOUT_MS))
			return sentTo(configuredProxy) {
				runCatching { verifier.ocspSource.getRevocationToken(leafAtIpv6, issuer) }
				runCatching { verifier.crlSource.getRevocationToken(leafAtIpv6, issuer) }
				runCatching { verifier.aiaSource.getCertificatesByAIA(leafAtIpv6) }
				runCatching { source.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32)) }
			}
		}

		askedBypassing("::2") shouldContainAll listOf(
			"POST $ipv6Target/ocsp HTTP/1.1",
			"GET $ipv6Target/ca.crl HTTP/1.1",
			"GET $ipv6Target/issuer.cer HTTP/1.1",
			"POST $ipv6Target/tsa HTTP/1.1",
		)
		askedBypassing("ca.example", "::1").shouldBeEmpty()
	}

	test("a redirect to an IPv6 address the configured proxy is bypassed for does not go back to the proxy") {
		val moved = FakeTunnelProxy.Answer("302 Found", listOf("Location: $ipv6Target/ca.crl"))
		FakeTunnelProxy(listOf(null), http = moved).use { proxy ->
			val settings = HttpProxyConfig(proxy.host, proxy.port, bypassHosts = listOf("::1"))
			val loader = RevocationDataLoader(TIMEOUT_MS)
				.apply { DssServiceFactory.applyProxy(this, newFactory().configureProxy(settings)) }

			runCatching { loader.get("http://ca.test/ca.crl") }

			proxy.requests.map { it.line } shouldBe listOf("GET http://ca.test/ca.crl HTTP/1.1")
		}
	}

	test("the issuer downloads that refuse private addresses find an IPv6 address in the same list, in any case") {
		val settings = newFactory().configureProxy(proxySetting.copy(bypassHosts = listOf("FD00::A1")))
		val selector = ProxyConfigSelector(settings.shouldNotBeNull())

		selector.select(URI("http://[fd00::a1]/ca.cer")) shouldBe listOf(Proxy.NO_PROXY)
		selector.select(URI("http://[fd00::a2]/ca.cer")).single().type() shouldBe Proxy.Type.HTTP
	}

	test("a configuration without a proxy hands the requests back to the proxy the JVM's properties name") {
		val factory = newFactory()
		factory.buildValidationCertificateVerifier(config)
		val verifier = factory.buildValidationCertificateVerifier(config.copy(proxy = null), anchors).verifier
		val source = factory.buildTspSource(TimestampServerConfig(url = "$target/tsa", timeout = TIMEOUT_MS))

		val toConfigured = sentTo(configuredProxy) {
			val toSystem = sentTo(systemProxy) {
				runCatching { verifier.crlSource.getRevocationToken(leaf, issuer) }
				runCatching { source.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32)) }
			}
			toSystem shouldContain "GET $target/ca.crl HTTP/1.1"
			toSystem shouldContain "POST $target/tsa HTTP/1.1"
		}

		toConfigured.shouldBeEmpty()
	}

	test("the trusted lists follow the proxy configureProxy sets") {
		val factory = newFactory()
		factory.configureProxy(proxySetting)
		val registryLoaded = CustomTrustedListConfig("configure-proxy-tl", "$target/configured.xml", null)

		val sent = sentTo(configuredProxy) {
			runCatching { factory.warmUpTrustedSources(false, listOf(registryLoaded)) }
		}

		sent shouldContain "GET $target/configured.xml HTTP/1.1"
	}

	test("a verifier without a configuration keeps the proxy configureProxy set") {
		val factory = newFactory()
		factory.configureProxy(proxySetting)
		val verifier = factory.buildLevelInspectionVerifier(null).verifier

		val sent = sentTo(configuredProxy) { runCatching { verifier.aiaSource.getCertificatesByAIA(leaf) } }

		sent shouldContain "GET $target/issuer.cer HTTP/1.1"
	}
}) {
	companion object {
		/** The timeout every loader gets, in milliseconds: the proxies answer at once. */
		private const val TIMEOUT_MS = 5_000

		/** The username the configured proxy asks for. */
		private const val USERNAME = "proxy-user"

		/** The password the configured proxy asks for. */
		private const val PASSWORD = "proxy-secret"

		/** What the proxies answer each request with. */
		private val BODY = byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x01)

		/** The JVM properties the spec sets, restored after it. */
		private val PROXY_PROPERTIES =
			listOf("http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort", "http.nonProxyHosts")
	}
}
