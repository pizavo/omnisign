package cz.pizavo.omnisign.auth

import com.auth0.jwk.JwkProvider
import com.auth0.jwk.JwkProviderBuilder
import com.auth0.jwk.JwksHttpResponse
import com.auth0.jwk.NetworkException
import com.auth0.jwk.RateLimitReachedException
import com.auth0.jwk.SigningKeyNotFoundException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.IOException
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a [SharedFetchJwkProvider] over the providers of jwks-rsa lets one fetch serve every sign-in that
 * waited for it, and starts a new one for a sign-in that comes later. No fetch here reaches a network.
 */
class SharedFetchJwkProviderTest : FunSpec({

    /** The JWKS document of the keys [ids]. */
    fun keySet(vararg ids: String) =
        JwksHttpResponse("""{"keys":[${ids.joinToString { """{"kid":"$it","kty":"oct"}""" }}]}""")

    /** A provider whose fetches get what [download] gives for their number, counted from 1. */
    fun provider(download: (number: Int) -> JwksHttpResponse): JwkProvider {
        val fetches = AtomicInteger()
        return SharedFetchJwkProvider({ download(fetches.incrementAndGet()) }) { client ->
            JwkProviderBuilder(URI("https://idp.test/jwks").toURL())
                .cached(10, 1, TimeUnit.HOURS)
                .rateLimited(5, 1, TimeUnit.HOURS)
                .httpClient(client)
                .build()
        }
    }

    /**
     * What each of [ids] gives when all are asked of [provider] at once, by a sign-in each, and the fetch that the
     * first one started ends, by [release], only when all others wait for it.
     */
    suspend fun JwkProvider.askedTogether(ids: List<String>, release: CountDownLatch): List<Result<String>> {
        val signIns = ids.map { id ->
            val key = CompletableFuture<Result<String>>()
            thread(isDaemon = true) { key.complete(runCatching { get(id).id }) } to key
        }
        eventually(10.seconds) {
            signIns.count { (thread) -> thread.state == Thread.State.BLOCKED } shouldBe ids.size - 1
        }
        release.countDown()
        return signIns.map { (_, key) -> key.get(10, TimeUnit.SECONDS) }
    }

    test("the sign-ins that waited for a fetch take the key set it brought, each its own key")
        .config(timeout = 30.seconds, blockingTest = true) {
            val fetches = CopyOnWriteArrayList<Int>()
            val release = CountDownLatch(1)
            val provider = provider { number ->
                fetches += number
                if (number == 1) keySet("old") else {
                    release.await(10, TimeUnit.SECONDS)
                    keySet("a", "b", "c")
                }
            }
            provider.get("old").id shouldBe "old"

            val ids = listOf("a", "b", "c")
            provider.askedTogether(ids, release).map { it.getOrThrow() } shouldBe ids

            fetches shouldHaveSize 2
        }

    test("the sign-ins that waited for a fetch that failed fail as it did")
        .config(timeout = 30.seconds, blockingTest = true) {
            val failures = CopyOnWriteArrayList<IOException>()
            val release = CountDownLatch(1)
            val provider = provider {
                release.await(10, TimeUnit.SECONDS)
                throw IOException("no answer").also { failures += it }
            }

            val outcomes = provider.askedTogether(listOf("a", "b", "c"), release)

            failures shouldHaveSize 1
            outcomes.map { it.exceptionOrNull().shouldBeInstanceOf<NetworkException>().cause }.toSet() shouldBe
                failures.toSet()
        }

    test("a sign-in that comes after a fetch has ended starts a new one, whatever became of that one") {
        val provider = provider { number ->
            when (number) {
                1 -> throw IOException("no answer")
                2 -> keySet("a")
                else -> keySet("a", "b")
            }
        }

        shouldThrow<NetworkException> { provider.get("a") }
        provider.get("a").id shouldBe "a"
        provider.get("b").id shouldBe "b"
    }

    test("a key the set lacks takes one fetch, also when it is the first to be asked for") {
        val fetches = AtomicInteger()
        val provider = provider { keySet("a").also { fetches.incrementAndGet() } }

        shouldThrow<SigningKeyNotFoundException> { provider.get("b") }

        fetches.get() shouldBe 1
    }

    test("while no fetch is allowed, a key fails with what the last one failed with, if it did") {
        val failing = provider { number -> throw IOException("failure $number") }
        val working = provider { number -> if (number == 1) throw IOException("failure") else keySet("a") }

        repeat(5) { shouldThrow<NetworkException> { failing.get("b") } }
        shouldThrow<NetworkException> { failing.get("b") }.cause?.message shouldBe "failure 5"
        shouldThrow<NetworkException> { working.get("b") }
        repeat(4) { shouldThrow<SigningKeyNotFoundException> { working.get("b") } }
        shouldThrow<RateLimitReachedException> { working.get("b") }.cause.shouldBeNull()
    }
})
