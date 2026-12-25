package cz.pizavo.omnisign.auth

import com.auth0.jwk.Jwk
import com.auth0.jwk.JwkProvider
import com.auth0.jwk.NetworkException
import com.auth0.jwk.RateLimitReachedException
import com.auth0.jwk.SigningKeyNotFoundException
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpServer
import cz.pizavo.omnisign.config.OidcProviderConfig
import cz.pizavo.omnisign.config.SsoProviderPreset
import cz.pizavo.omnisign.data.repository.OutboundHttpCall
import cz.pizavo.omnisign.data.repository.OutboundHttpClient
import cz.pizavo.omnisign.data.repository.OutboundHttpResponse
import cz.pizavo.omnisign.data.repository.ProxyLoginGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Unit tests for [IdTokenVerifier].
 *
 * Uses an in-process RSA key pair for signing test tokens and a [JwkProvider] that
 * publishes its public key under the expected `kid`. The
 * [OidcDiscoveryService] is mocked too so no network I/O happens, except in the test of
 * [IdTokenVerifier.defaultJwkProvider], whose JWKS endpoint is a loopback server.
 */
class IdTokenVerifierTest : FunSpec({

    val keyPair: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    val publicKey = keyPair.public as RSAPublicKey
    val privateKey = keyPair.private as RSAPrivateKey
    val signingAlgorithm = Algorithm.RSA256(publicKey, privateKey)
    val testKid = "test-kid-1"

    val provider = OidcProviderConfig(
        name = "test-idp",
        clientId = "test-client-id",
        discoveryUrl = "https://test-idp.example/.well-known/openid-configuration",
        allowedEmailDomains = listOf("*"),
    )

    val discoveryDoc = OidcDiscoveryDocument(
        issuer = "https://test-idp.example",
        authorizationEndpoint = "https://test-idp.example/authorize",
        tokenEndpoint = "https://test-idp.example/token",
        userInfoEndpoint = "https://test-idp.example/userinfo",
        jwksUri = "https://test-idp.example/jwks",
    )

    val discoveryService = mockk<OidcDiscoveryService>().also {
        coEvery { it.discover(any()) } returns discoveryDoc
    }

    /**
     * A JWKS entry publishing [key] under [kid], with an `issuer` member holding [issuer] when
     * [hasIssuer], as Entra ID's entries name the issuer a key signs for, or no such member.
     */
    fun rsaJwk(kid: String, key: RSAPublicKey, issuer: Any? = null, hasIssuer: Boolean = issuer != null): Jwk {
        /** The unsigned bytes of [value] in unpadded Base64url, as a JWKS writes a key's numbers. */
        fun base64Url(value: BigInteger): String = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
            .encode(value.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
        val values = mutableMapOf<String, Any?>(
            "kid" to kid,
            "kty" to "RSA",
            "alg" to "RS256",
            "use" to "sig",
            "n" to base64Url(key.modulus),
            "e" to base64Url(key.publicExponent),
        )
        if (hasIssuer) values["issuer"] = issuer
        return Jwk.fromValues(values)
    }

    /** A [JwkProvider] that knows only [jwk], under [testKid]. */
    fun jwkProviderOf(jwk: Jwk) = JwkProvider { kid ->
        if (kid == testKid) jwk
        else throw SigningKeyNotFoundException("No JWK with kid '$kid'", null)
    }

    val testJwkProvider = jwkProviderOf(rsaJwk(testKid, publicKey))

    val verifier = IdTokenVerifier(discoveryService, jwkProviderFactory = { _ -> testJwkProvider })

    /**
     * A signed id_token that [verifier] accepts, unless an argument changes that. [flags] are added as claims
     * by their names, and [nullClaims] as claims without a value.
     */
    fun signValid(
        kid: String? = testKid,
        issuer: String = discoveryDoc.issuer,
        audience: String = provider.clientId,
        otherAudiences: List<String> = emptyList(),
        subject: String = "user-123",
        email: String? = "user@example.com",
        algorithm: Algorithm = signingAlgorithm,
        expiresAt: Date? = Date(System.currentTimeMillis() + 60_000),
        issuedAt: Date? = Date(),
        flags: Map<String, Any> = emptyMap(),
        nullClaims: List<String> = emptyList(),
    ): String {
        val builder = JWT.create()
            .withIssuer(issuer)
            .withAudience(audience, *otherAudiences.toTypedArray())
            .withSubject(subject)
        if (expiresAt != null) builder.withExpiresAt(expiresAt)
        if (issuedAt != null) builder.withIssuedAt(issuedAt)
        if (kid != null) builder.withKeyId(kid)
        if (email != null) builder.withClaim("email", email)
        nullClaims.forEach { builder.withNullClaim(it) }
        flags.forEach { (name, value) ->
            when (value) {
                is Boolean -> builder.withClaim(name, value)
                is String -> builder.withClaim(name, value)
                is Int -> builder.withClaim(name, value)
                is List<*> -> builder.withClaim(name, value)
                else -> error("unsupported test claim type for '$name'")
            }
        }
        return builder.sign(algorithm)
    }

    val microsoftProvider = provider.copy(
        name = "microsoft",
        preset = SsoProviderPreset.MICROSOFT,
        tenantId = "contoso.onmicrosoft.com",
    )

    test("verify reads a boolean email_verified claim") {
        verifier.verify(provider, signValid(flags = mapOf("email_verified" to true))).emailVerified shouldBe true
        verifier.verify(provider, signValid(flags = mapOf("email_verified" to false))).emailVerified shouldBe false
    }

    test("verify reads a string email_verified claim in any case, as Cognito and Apple send it") {
        verifier.verify(provider, signValid(flags = mapOf("email_verified" to "TRUE"))).emailVerified shouldBe true
        verifier.verify(provider, signValid(flags = mapOf("email_verified" to "false"))).emailVerified shouldBe false
    }

    test("verify reports no flag when email_verified is absent or JSON null") {
        verifier.verify(provider, signValid()).emailVerified shouldBe null
        verifier.verify(provider, signValid(nullClaims = listOf("email_verified"))).emailVerified shouldBe null
    }

    test("verify reads an email_verified claim holding anything but a recognisable yes or no as no") {
        verifier.verify(provider, signValid(flags = mapOf("email_verified" to "yes"))).emailVerified shouldBe false
        verifier.verify(provider, signValid(flags = mapOf("email_verified" to "0"))).emailVerified shouldBe false
        verifier.verify(provider, signValid(flags = mapOf("email_verified" to 1))).emailVerified shouldBe false
        verifier.verify(provider, signValid(flags = mapOf("email_verified" to 0))).emailVerified shouldBe false
    }

    test("verify reads an xms_edov claim holding anything but a recognisable yes or no as no") {
        verifier.verify(microsoftProvider, signValid(flags = mapOf("xms_edov" to 1))).emailVerified shouldBe false
    }

    test("verify reads xms_edov as the verification flag of a Microsoft token") {
        verifier.verify(microsoftProvider, signValid(flags = mapOf("xms_edov" to true))).emailVerified shouldBe true
        verifier.verify(microsoftProvider, signValid(flags = mapOf("xms_edov" to false))).emailVerified shouldBe false
    }

    test("verify ignores xms_edov in a token of a provider that is not Microsoft") {
        verifier.verify(provider, signValid(flags = mapOf("xms_edov" to true))).emailVerified shouldBe null
    }

    test("verify lets a Microsoft token's xms_edov saying no outweigh email_verified saying yes") {
        val token = signValid(flags = mapOf("email_verified" to true, "xms_edov" to false))

        verifier.verify(microsoftProvider, token).emailVerified shouldBe false
    }

    test("verify lets a Microsoft token's email_verified saying no outweigh xms_edov saying yes") {
        val token = signValid(flags = mapOf("email_verified" to false, "xms_edov" to true))

        verifier.verify(microsoftProvider, token).emailVerified shouldBe false
    }

    test("verify accepts a well-formed id_token and returns subject + email") {
        val token = signValid()
        val verified = verifier.verify(provider, token)
        verified.subject shouldBe "user-123"
        verified.email shouldBe "user@example.com"
        verified.issuer shouldBe discoveryDoc.issuer
    }

    test("verify refuses a token whose sub is empty, which identifies nobody") {
        listOf("", " ").forEach { empty ->
            withClue("'$empty'") {
                shouldThrow<IdTokenVerificationException.ClaimInvalid> {
                    verifier.verify(provider, signValid(subject = empty))
                }.claim shouldBe "sub"
            }
        }
    }

    test("verify returns every claim of the token as signed, for a provider without UserInfo") {
        val token = signValid(
            flags = mapOf("email_verified" to "true", "is_private_email" to true, "name" to "Žofie Nováková"),
        )
        val claims = verifier.verify(provider, token).claims
        claims["sub"] shouldBe JsonPrimitive("user-123")
        claims["email"] shouldBe JsonPrimitive("user@example.com")
        claims["email_verified"] shouldBe JsonPrimitive("true")
        claims["is_private_email"] shouldBe JsonPrimitive(true)
        claims["name"] shouldBe JsonPrimitive("Žofie Nováková")
        claims["iss"] shouldBe JsonPrimitive(discoveryDoc.issuer)
    }

    test("verify reads the claims of payloads of every length, which base64url leaves unpadded") {
        listOf("a", "ab", "abc").forEach { subject ->
            verifier.verify(provider, signValid(subject = subject)).claims["sub"] shouldBe JsonPrimitive(subject)
        }
    }

    test("verify rejects a malformed token with Malformed") {
        shouldThrow<IdTokenVerificationException.Malformed> {
            verifier.verify(provider, "this-is-not-a-jwt")
        }
    }

    test("verify rejects a token whose header or payload is no JSON object with Malformed") {
        val (header, payload, signature) = signValid().split('.')

        listOf("null", "[]", "1", "\"text\"", "").forEach { json ->
            val part = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(json.encodeToByteArray())
            withClue(json) {
                shouldThrow<IdTokenVerificationException.Malformed> {
                    verifier.verify(provider, "$part.$payload.$signature")
                }
                shouldThrow<IdTokenVerificationException.Malformed> {
                    verifier.verify(provider, "$header.$part.$signature")
                }
            }
        }
    }

    test("verify rejects an id_token whose JWS header has no kid") {
        val token = signValid(kid = null)
        shouldThrow<IdTokenVerificationException.MissingKid> {
            verifier.verify(provider, token)
        }
    }

    test("verify rejects an id_token signed with a kid that the JWKS does not know") {
        val token = signValid(kid = "unknown-kid")
        val ex = shouldThrow<IdTokenVerificationException.KeyNotFound> {
            verifier.verify(provider, token)
        }
        ex.kid shouldBe "unknown-kid"
    }

    test("verify rejects an id_token whose iss does not match the discovery document") {
        val token = signValid(issuer = "https://attacker.example")
        val ex = shouldThrow<IdTokenVerificationException.VerificationFailed> {
            verifier.verify(provider, token)
        }
        ex.message shouldContain "iss"
    }

    test("verify rejects an id_token whose aud does not contain the client_id") {
        val token = signValid(audience = "some-other-client")
        val ex = shouldThrow<IdTokenVerificationException.VerificationFailed> {
            verifier.verify(provider, token)
        }
        ex.message shouldContain "aud"
    }

    test("verify rejects an expired id_token (beyond the clock-skew leeway)") {
        val token = signValid(expiresAt = Date(System.currentTimeMillis() - 5 * 60_000))
        shouldThrow<IdTokenVerificationException.VerificationFailed> {
            verifier.verify(provider, token)
        }
    }

    test("verify rejects an id_token whose signature was made with a different key") {
        val otherKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val attackerAlg = Algorithm.RSA256(otherKeyPair.public as RSAPublicKey, otherKeyPair.private as RSAPrivateKey)
        val token = signValid(algorithm = attackerAlg)
        shouldThrow<IdTokenVerificationException.VerificationFailed> {
            verifier.verify(provider, token)
        }
    }

    test("verify rejects an HMAC-signed id_token as UnsupportedAlgorithm") {
        val hmacAlg = Algorithm.HMAC256("any-shared-secret")
        val token = signValid(algorithm = hmacAlg)
        val ex = shouldThrow<IdTokenVerificationException.UnsupportedAlgorithm> {
            verifier.verify(provider, token)
        }
        ex.algorithm shouldBe "HS256"
    }

    test("verify rejects an id_token without exp, which would never expire") {
        val ex = shouldThrow<IdTokenVerificationException.VerificationFailed> {
            verifier.verify(provider, signValid(expiresAt = null))
        }
        ex.message shouldContain "exp"
    }

    test("verify rejects an id_token without iat") {
        val ex = shouldThrow<IdTokenVerificationException.VerificationFailed> {
            verifier.verify(provider, signValid(issuedAt = null))
        }
        ex.message shouldContain "iat"
    }

    test("verify rejects an id_token whose exp or iat is JSON null, which java-jwt's date checks let pass") {
        val tokens = mapOf(
            "exp" to signValid(expiresAt = null, nullClaims = listOf("exp")),
            "iat" to signValid(issuedAt = null, nullClaims = listOf("iat")),
        )
        tokens.forEach { (claim, token) ->
            withClue(claim) {
                val ex = shouldThrow<IdTokenVerificationException.VerificationFailed> {
                    verifier.verify(provider, token)
                }
                ex.message shouldContain "'$claim'"
            }
        }
    }

    test("verify accepts an azp claim that names this client") {
        val token = signValid(flags = mapOf("azp" to provider.clientId))

        verifier.verify(provider, token).subject shouldBe "user-123"
    }

    test("verify rejects an azp claim that names another client") {
        val ex = shouldThrow<IdTokenVerificationException.ClaimInvalid> {
            verifier.verify(provider, signValid(flags = mapOf("azp" to "some-other-client")))
        }
        ex.claim shouldBe "azp"
    }

    test("verify rejects an azp claim that is not a string rather than reading it as absent") {
        val tokens = mapOf(
            "an array" to signValid(flags = mapOf("azp" to listOf(provider.clientId))),
            "a number" to signValid(flags = mapOf("azp" to 42)),
            "null" to signValid(nullClaims = listOf("azp")),
        )
        tokens.forEach { (kind, token) ->
            withClue(kind) {
                val ex = shouldThrow<IdTokenVerificationException.ClaimInvalid> {
                    verifier.verify(provider, token)
                }
                ex.claim shouldBe "azp"
            }
        }
    }

    test("verify rejects a token for several audiences that carries no azp") {
        val ex = shouldThrow<IdTokenVerificationException.ClaimInvalid> {
            verifier.verify(provider, signValid(otherAudiences = listOf("some-other-client")))
        }
        ex.claim shouldBe "azp"
    }

    test("verify accepts a token for several audiences whose azp names this client") {
        val token = signValid(
            otherAudiences = listOf("some-other-client"),
            flags = mapOf("azp" to provider.clientId),
        )

        verifier.verify(provider, token).subject shouldBe "user-123"
    }

    test("verify fetches keys from the JWKS URL a refreshed discovery document names, once per URL") {
        val rotatedJwksUri = "https://test-idp.example/jwks-rotated"
        val refreshingDiscovery = mockk<OidcDiscoveryService>().also {
            coEvery { it.discover(any()) } returnsMany listOf(
                discoveryDoc,
                discoveryDoc,
                discoveryDoc.copy(jwksUri = rotatedJwksUri),
            )
        }
        val requestedUris = mutableListOf<String>()
        val refreshingVerifier = IdTokenVerifier(
            refreshingDiscovery,
            jwkProviderFactory = { uri -> requestedUris += uri; testJwkProvider },
        )

        repeat(3) { refreshingVerifier.verify(provider, signValid()) }

        requestedUris shouldBe listOf(discoveryDoc.jwksUri, rotatedJwksUri)
    }

    val tenantTemplate = "https://login.microsoftonline.com/{tenantid}/v2.0"
    val contosoTenant = "aaaabbbb-0000-cccc-1111-dddd2222eeee"
    val fabrikamTenant = "bbbbcccc-1111-dddd-2222-eeee3333ffff"
    val personalAccountsTenant = "9188040d-6c67-4c5b-b112-36a304b66dad"

    /** Entra ID's issuer for [tenant]. */
    fun tenantIssuer(tenant: String) = "https://login.microsoftonline.com/$tenant/v2.0"

    /**
     * A verifier whose discovery document declares [discoveryIssuer], by default Entra ID's
     * multi-tenant template, and whose JWKS publishes the test key as signing for [keyIssuer].
     */
    fun entraVerifier(
        discoveryIssuer: String = tenantTemplate,
        keyIssuer: String? = tenantTemplate,
    ): IdTokenVerifier {
        val entraDiscovery = mockk<OidcDiscoveryService>().also {
            coEvery { it.discover(any()) } returns discoveryDoc.copy(issuer = discoveryIssuer)
        }
        val keys = jwkProviderOf(rsaJwk(testKid, publicKey, keyIssuer))
        return IdTokenVerifier(entraDiscovery, jwkProviderFactory = { _ -> keys })
    }

    /** A token from [tenant] that names [issuer], by default that tenant's, and carries [tid]. */
    fun signFromTenant(tenant: String, issuer: String = tenantIssuer(tenant), tid: String? = tenant): String =
        signValid(issuer = issuer, flags = if (tid == null) emptyMap() else mapOf("tid" to tid))

    test("verify accepts tokens from any tenant under Entra ID's multi-tenant issuer template") {
        val entra = entraVerifier()

        entra.verify(microsoftProvider, signFromTenant(contosoTenant)).issuer shouldBe tenantIssuer(contosoTenant)
        entra.verify(microsoftProvider, signFromTenant(fabrikamTenant)).issuer shouldBe tenantIssuer(fabrikamTenant)
    }

    test("verify rejects a multi-tenant token whose issuer names another tenant than its tid") {
        val ex = shouldThrow<IdTokenVerificationException.VerificationFailed> {
            entraVerifier().verify(microsoftProvider, signFromTenant(contosoTenant, tid = fabrikamTenant))
        }
        ex.message shouldContain "iss"
    }

    test("verify rejects a multi-tenant token that names the issuer template itself") {
        shouldThrow<IdTokenVerificationException.VerificationFailed> {
            entraVerifier().verify(microsoftProvider, signFromTenant(contosoTenant, issuer = tenantTemplate))
        }
    }

    test("verify rejects a multi-tenant token without tid") {
        val ex = shouldThrow<IdTokenVerificationException.ClaimInvalid> {
            entraVerifier().verify(microsoftProvider, signFromTenant(contosoTenant, tid = null))
        }
        ex.claim shouldBe "tid"
    }

    test("verify rejects a multi-tenant token whose tid is no GUID, so it cannot reshape the issuer") {
        val ex = shouldThrow<IdTokenVerificationException.ClaimInvalid> {
            entraVerifier().verify(microsoftProvider, signFromTenant("attacker.example/x"))
        }
        ex.claim shouldBe "tid"
    }

    test("verify holds a key Entra ID publishes for personal accounts to their tokens") {
        val entra = entraVerifier(keyIssuer = tenantIssuer(personalAccountsTenant))

        entra.verify(microsoftProvider, signFromTenant(personalAccountsTenant)).issuer shouldBe
            tenantIssuer(personalAccountsTenant)
        val ex = shouldThrow<IdTokenVerificationException.ClaimInvalid> {
            entra.verify(microsoftProvider, signFromTenant(contosoTenant))
        }
        ex.claim shouldBe "iss"
    }

    test("verify refuses a key whose issuer member is not a string rather than leaving it unrestricted") {
        val entraDiscovery = mockk<OidcDiscoveryService>().also {
            coEvery { it.discover(any()) } returns discoveryDoc.copy(issuer = tenantTemplate)
        }
        val members = mapOf(
            "an array" to listOf(tenantIssuer(personalAccountsTenant)),
            "a number" to 42,
            "null" to null,
        )
        members.forEach { (kind, member) ->
            withClue(kind) {
                val keys = jwkProviderOf(rsaJwk(testKid, publicKey, member, hasIssuer = true))
                val entra = IdTokenVerifier(entraDiscovery, jwkProviderFactory = { _ -> keys })
                val ex = shouldThrow<IdTokenVerificationException.ClaimInvalid> {
                    entra.verify(microsoftProvider, signFromTenant(contosoTenant))
                }
                ex.claim shouldBe "iss"
            }
        }
    }

    test("verify lets a key published for every tenant sign for the one tenant a fixed issuer names") {
        val entra = entraVerifier(discoveryIssuer = tenantIssuer(personalAccountsTenant))

        entra.verify(microsoftProvider, signFromTenant(personalAccountsTenant)).issuer shouldBe
            tenantIssuer(personalAccountsTenant)
    }

    test("verify refuses a key published for every tenant on a token that names no tenant") {
        val entra = entraVerifier(discoveryIssuer = tenantIssuer(contosoTenant))

        val ex = shouldThrow<IdTokenVerificationException.ClaimInvalid> {
            entra.verify(microsoftProvider, signFromTenant(contosoTenant, tid = null))
        }
        ex.claim shouldBe "tid"
    }

    /**
     * Accept one connection on [server] and hold it for [holdMillis] without answering, then
     * stop listening before dropping it. A client without a read timeout therefore fails once
     * the hold ends instead of hanging on the retry `HttpURLConnection` makes after an empty
     * response, which would otherwise wait in the listen backlog forever.
     */
    fun holdSilently(server: ServerSocket, holdMillis: Long): Thread = thread(isDaemon = true) {
        runCatching {
            server.accept().use {
                Thread.sleep(holdMillis)
                server.close()
            }
        }
    }

    test("the default JWKS provider gives up on an endpoint that accepts the connection but never answers") {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val silentPeer = holdSilently(server, holdMillis = 5_000)
            val jwkProvider = IdTokenVerifier.defaultJwkProvider(
                jwksUri = "http://127.0.0.1:${server.localPort}/jwks",
                client = OutboundHttpClient(proxy = null, ProxyLoginGuard(), proxySelector = { null }),
                readTimeoutMillis = 200,
            )

            val failure = shouldThrow<NetworkException> { jwkProvider.get(testKid) }
            failure.cause.shouldBeInstanceOf<SocketTimeoutException>()
            silentPeer.interrupt()
        }
    }

    /**
     * Answer one request on [server] with a key set that comes a byte at a time, for five seconds at most.
     *
     * @return Whether the client closed the connection before the time was over.
     */
    fun dripAnswer(server: ServerSocket): CompletableFuture<Boolean> = CompletableFuture.supplyAsync {
        runCatching {
            server.accept().use { connection ->
                val answer = connection.getOutputStream()
                answer.write("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\n\r\n".encodeToByteArray())
                repeat(250) {
                    Thread.sleep(20)
                    answer.write(' '.code)
                }
            }
        }.isFailure
    }

    test("the default JWKS provider gives up on an endpoint that sends its answer a byte at a time")
        .config(timeout = 30.seconds, blockingTest = true) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val closed = dripAnswer(server)
                val jwkProvider = IdTokenVerifier.defaultJwkProvider(
                    jwksUri = "http://127.0.0.1:${server.localPort}/jwks",
                    client = OutboundHttpClient(proxy = null, ProxyLoginGuard(), proxySelector = { null }),
                    fetchTimeout = 300.milliseconds,
                )

                shouldThrow<NetworkException> { jwkProvider.get(testKid) }
                    .cause.shouldBeInstanceOf<SocketTimeoutException>()
                closed.get(10, TimeUnit.SECONDS) shouldBe true
            }
        }

    /**
     * Run [block] with the default provider of the keys a loopback server has at `/jwks`, which answers each path
     * with the status and the body [answer] gives for it, and with [headers].
     */
    fun <T> withKeyServer(
        answer: (path: String) -> Pair<Int, String>,
        headers: Map<String, String> = emptyMap(),
        block: (JwkProvider) -> T,
    ): T {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                val (status, body) = answer(it.requestURI.path)
                headers.forEach { (name, value) -> it.responseHeaders.add(name, value) }
                it.sendResponseHeaders(status, body.length.toLong())
                it.responseBody.write(body.encodeToByteArray())
            }
        }
        server.start()
        try {
            return block(
                IdTokenVerifier.defaultJwkProvider(
                    jwksUri = "http://127.0.0.1:${server.address.port}/jwks",
                    client = OutboundHttpClient(proxy = null, ProxyLoginGuard(), proxySelector = { null }),
                ),
            )
        } finally {
            server.stop(0)
        }
    }

    /** Fetch the key [testKid] from a loopback server that answers each path as [answers] says, with its headers. */
    fun fetchKey(answers: Map<String, Pair<Int, String>>, headers: Map<String, String> = emptyMap()): Jwk =
        withKeyServer(answers::getValue, headers) { it.get(testKid) }

    val keySet = """{"keys":[{"kid":"$testKid","kty":"oct"}]}"""

    test("the default JWKS provider lets a whole fetch take as long as any other request to an identity provider") {
        val call = mockk<OutboundHttpCall> {
            every { execute(any()) } returns OutboundHttpResponse(200, "OK", emptyList(), keySet.encodeToByteArray())
        }
        val client = mockk<OutboundHttpClient> { every { newCall(any()) } returns call }

        IdTokenVerifier.defaultJwkProvider("https://test-idp.example/jwks", client).get(testKid).id shouldBe testKid

        verify(exactly = 1) { call.execute(10.seconds) }
    }

    test("the default JWKS provider reads the keys, also from where the endpoint has moved to") {
        fetchKey(mapOf("/jwks" to (200 to keySet))).id shouldBe testKid
        fetchKey(
            answers = mapOf("/jwks" to (302 to "moved"), "/keys" to (200 to keySet)),
            headers = mapOf("Location" to "/keys"),
        ).id shouldBe testKid
    }

    test("the default JWKS provider takes no keys from an answer with an error status") {
        listOf(300, 404, 503).forEach { status ->
            withClue(status) {
                shouldThrow<NetworkException> { fetchKey(mapOf("/jwks" to (status to keySet))) }
                    .cause.shouldNotBeNull().message shouldBe "The JWKS endpoint answered with HTTP $status"
            }
        }
    }

    test("the default JWKS provider says why its last fetch failed while the rate limit lets no other through") {
        val fetches = AtomicInteger()
        withKeyServer({ (500 + fetches.incrementAndGet()) to keySet }) { provider ->
            repeat(10) { shouldThrow<NetworkException> { provider.get(testKid) } }
            val sent = fetches.get()

            shouldThrow<NetworkException> { provider.get(testKid) }
                .cause.shouldNotBeNull().message shouldBe "The JWKS endpoint answered with HTTP ${500 + sent}"

            fetches.get() shouldBe sent
        }
    }

    test("the default JWKS provider blames no fetch that failed before one that worked for a key the set lacks") {
        val status = AtomicInteger(503)
        withKeyServer({ status.get() to keySet }) { provider ->
            shouldThrow<NetworkException> { provider.get("another-key") }
            status.set(200)
            repeat(9) { shouldThrow<SigningKeyNotFoundException> { provider.get("another-key") } }

            shouldThrow<RateLimitReachedException> { provider.get("another-key") }.cause.shouldBeNull()
        }
    }
})
