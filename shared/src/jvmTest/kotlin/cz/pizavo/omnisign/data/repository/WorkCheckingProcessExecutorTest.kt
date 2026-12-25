package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.RevocationWrapper
import eu.europa.esig.dss.diagnostic.SignatureWrapper
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.diagnostic.jaxb.XmlCertificatePolicy
import eu.europa.esig.dss.diagnostic.jaxb.XmlGeneralName
import eu.europa.esig.dss.diagnostic.jaxb.XmlGeneralSubtree
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies what a [WorkCheckingProcessExecutor] expects the judgement of a certificate chain to take, and that it
 * counts the chains of everything in the document.
 */
class WorkCheckingProcessExecutorTest : FunSpec({

	val executor = WorkCheckingProcessExecutor()
	val anyPolicy = "2.5.29.32.0"

	/** A certificate called [name] with these [policies], alternative [names] and names it [permits] or [excludes]. */
	fun certificate(
		name: String = "CN=x",
		policies: List<String> = emptyList(),
		names: List<String> = emptyList(),
		permits: List<String> = emptyList(),
		excludes: List<String> = emptyList(),
	): CertificateWrapper = mockk {
		every { id } returns name
		every { certificateDN } returns name
		every { certificatePolicies } returns policies.map { XmlCertificatePolicy().apply { value = it } }
		every { subjectAlternativeNames } returns names.map { XmlGeneralName().apply { value = it } }
		every { permittedSubtrees } returns permits.map { XmlGeneralSubtree().apply { value = it } }
		every { excludedSubtrees } returns excludes.map { XmlGeneralSubtree().apply { value = it } }
		every { certificateChain } returns emptyList()
	}

	/** What the executor expects of [chain], the lowest certificate first. */
	fun time(vararg chain: CertificateWrapper): Duration = executor.timeFor(chain.toList())

	/** [count] certificates that allow any policy, and say so [times] times. */
	fun allowingAny(count: Int, times: Int) =
		Array(count) { certificate(policies = List(times) { anyPolicy }) }

	test("a chain without policies and limits takes no time") {
		time(certificate(), certificate(), certificate()) shouldBe Duration.ZERO
	}

	/** What a level of the tree takes with [nodes] of [policies] policies below [above] nodes, and [ways] so far. */
	fun level(policies: Int, above: Int, nodes: Int, ways: Int): Int =
		25 * policies * above + 1_500 * nodes + 10 * ways

	test("a tree of policies has one node for each that a certificate names and the one above it allows") {
		val lowest = certificate(policies = listOf("1.2", "1.4"))
		val above = certificate(policies = listOf("1.2", "1.3"))
		val first = level(policies = 2, above = 1, nodes = 2, ways = 2)

		time(above) shouldBe first.nanoseconds
		time(lowest, above) shouldBe (first + level(policies = 2, above = 2, nodes = 1, ways = 3)).nanoseconds
	}

	test("a certificate without policies ends the tree") {
		val named = certificate(policies = listOf("1.2"))
		time(named, certificate(), named) shouldBe
			(level(policies = 1, above = 1, nodes = 1, ways = 1) + 10 + level(1, above = 0, nodes = 0, ways = 1))
				.nanoseconds
	}

	test("a certificate that allows any policy once keeps the tree as large as it is") {
		time(*allowingAny(100, 1)) shouldBe (1..100).sumOf { level(1, above = 1, nodes = 1, ways = it) }.nanoseconds
	}

	test("a certificate that allows any policy twice doubles the tree") {
		time(*allowingAny(3, 2)) shouldBe
			(level(2, above = 1, nodes = 2, ways = 2) + level(2, above = 2, nodes = 4, ways = 2 + 4) +
				level(2, above = 4, nodes = 8, ways = 2 + 4 + 8)).nanoseconds
	}

	test("a certificate that names another policy twice doubles the ways down the tree, and not its nodes") {
		val twice = certificate(policies = listOf("1.2", "1.2"))
		time(twice, twice, twice) shouldBe
			(level(2, above = 1, nodes = 2, ways = 2) + level(2, above = 2, nodes = 2, ways = 2 + 4) +
				level(2, above = 2, nodes = 2, ways = 2 + 4 + 8)).nanoseconds
	}

	test("a policy that a certificate names stands below the same one and below any") {
		val both = certificate(policies = listOf(anyPolicy, "1.2"))
		val first = level(2, above = 1, nodes = 2, ways = 2)

		time(certificate(policies = listOf("1.2")), both) shouldBe
			(first + level(1, above = 2, nodes = 1, ways = 2 + 2)).nanoseconds
		time(both, both) shouldBe (first + level(2, above = 2, nodes = 3, ways = 2 + 4)).nanoseconds
	}

	test("a policy that a chain repeats takes long, unless a certificate names it twice by mistake") {
		/** A chain of [count] certificates that each name the same policy [times] times. */
		fun repeating(count: Int, times: Int) = Array(count) { certificate(policies = List(times) { "1.2" }) }

		(time(*repeating(5, times = 30)) < 1.seconds) shouldBe true
		(time(*repeating(6, times = 30)) > 5.seconds) shouldBe true
		(time(*repeating(7, times = 30)) > 2.minutes) shouldBe true
		time(*repeating(10, times = 30)) shouldBe Duration.INFINITE
		(time(*repeating(10, times = 2)) < 1.milliseconds) shouldBe true
	}

	test("a tree that would fill the memory takes for ever") {
		(time(*allowingAny(16, 2)) < 1.seconds) shouldBe true
		time(*allowingAny(17, 2)) shouldBe Duration.INFINITE
		time(*allowingAny(5, 10)) shouldBe time(*allowingAny(5, 10))
		time(*allowingAny(5, 10)).isFinite() shouldBe true
		time(*allowingAny(5, 11)) shouldBe Duration.INFINITE
	}

	test("each name of a certificate is compared with each limit above it") {
		val names = List(100) { "abcdefgh" }
		val limits = List(50) { "abcd" }
		val expected = 101 * 50 * 4_000 + 10 * (101 * 200 + 50 * 804)

		listOf(
			arrayOf(certificate(permits = limits)),
			arrayOf(certificate(excludes = limits)),
			arrayOf(certificate(), certificate(excludes = limits)),
		).forEach { above -> time(certificate(names = names), *above) shouldBe expected.nanoseconds }
	}

	test("the limits of a certificate and its names are not compared with each other") {
		time(certificate(names = List(100) { "a" }, permits = List(100) { "a" })) shouldBe Duration.ZERO
	}

	test("the names of a certificate above the lowest count for nothing in its chain") {
		time(certificate(name = ""), certificate(names = List(100) { "a" }), certificate(permits = listOf(""))) shouldBe
			4.microseconds
	}

	test("the limits in a chain are compared with those above them") {
		val limits = List(100) { "" }
		val above = arrayOf(certificate(permits = limits), certificate(excludes = limits))
		time(certificate(name = "", permits = limits), *above) shouldBe
			(200 * 4_000 + 100 * 100 * 4_000 + 100 * 200 * 4_000).nanoseconds
	}

	test("the chains of signatures, timestamps and revocation data count together, and with the time so far") {
		val limits = List(500) { "" }
		val lowest = certificate(name = "", names = List(499) { "" }).also {
			every { it.certificateChain } returns listOf(certificate(permits = limits))
		}
		val signature = mockk<SignatureWrapper> { every { certificateChain } returns listOf(lowest) }
		val timestamp = mockk<TimestampWrapper> { every { certificateChain } returns listOf(lowest) }
		val revocation = mockk<RevocationWrapper> { every { certificateChain } returns listOf(lowest) }
		val data = mockk<DiagnosticData> {
			every { allSignatures } returns setOf(signature)
			every { timestampList } returns listOf(timestamp)
			every { allRevocationData } returns setOf(revocation)
		}

		/** Check the chains with [left] before the time is used up. */
		fun check(left: Duration) {
			val clock = WorkClock()
			DocumentWork(DocumentWorkLimits(10.seconds), clock).run {
				clock.time = 10.seconds - left
				executor.checkChains(data, checkNotNull(DocumentWork.current()))
			}
		}

		check(left = 3_005.milliseconds)
		shouldThrow<DocumentTooCostlyError> { check(left = 3_000.milliseconds) }
	}
})
