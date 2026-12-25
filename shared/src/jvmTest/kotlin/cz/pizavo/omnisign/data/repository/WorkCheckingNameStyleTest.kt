package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.asn1.x500.RDN
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x500.style.RFC4519Style
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a [WorkCheckingNameStyle] treats names as BouncyCastle's own style does, and checks the
 * [DocumentWork] as it compares them.
 */
class WorkCheckingNameStyleTest : FunSpec({

	val before = X500Name.getDefaultStyle()
	afterSpec { X500Name.setDefaultStyle(before) }

	/** Both of [names] in the style of the spec, and in BouncyCastle's own. */
	fun inBothStyles(names: List<String>): List<List<X500Name>> =
		listOf(WorkCheckingNameStyle(), BCStyle.INSTANCE).map { style -> names.map { X500Name(style, it) } }

	test("names compare, read and hash as they do in BouncyCastle's own style") {
		mapOf(
			listOf("CN=Jana Nová,O=Example,C=CZ", "CN=jana  nová,O=example,C=cz") to true,
			listOf("CN=Jana Nová,O=Example,C=CZ", "C=CZ,O=Example,CN=Jana Nová") to true,
			listOf("CN=Jana Nová+E=jana@example.com,O=Example", "O=Example,E=jana@example.com+CN=Jana Nová") to true,
			listOf("CN=Jana Nová,O=Example,C=CZ", "CN=Jana Nová,O=Other,C=CZ") to false,
			listOf("CN=Jana Nová,O=Example", "CN=Jana Nová") to false,
		).forEach { (names, same) ->
			withClue(names) {
				val (checked, plain) = inBothStyles(names)
				(plain[0] == plain[1]) shouldBe same
				(checked[0] == checked[1]) shouldBe same
				checked.map { it.toString() } shouldBe plain.map { it.toString() }
				checked.map { it.hashCode() } shouldBe plain.map { it.hashCode() }
			}
		}
	}

	test("a comparison of names with many parts ends the operation whose time is used up") {
		val parts = List(30) { RDN(BCStyle.CN, DERUTF8String("part $it")) }
		val style = WorkCheckingNameStyle()
		val (name, reversed) = listOf(parts, parts.reversed()).map { X500Name(style, X500Name(it.toTypedArray())) }

		(name == reversed) shouldBe true
		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { name == reversed }
		}
	}

	test("an operation replaces the style that BouncyCastle starts with, once") {
		X500Name.setDefaultStyle(BCStyle.INSTANCE)

		DocumentWork(DocumentWorkLimits(1.seconds), WorkClock()).run {}
		val installed = X500Name.getDefaultStyle().shouldBeInstanceOf<WorkCheckingNameStyle>()

		WorkCheckingNameStyle.install()
		X500Name.getDefaultStyle() shouldBeSameInstanceAs installed
	}

	test("a style that something else has set stays") {
		X500Name.setDefaultStyle(RFC4519Style.INSTANCE)

		WorkCheckingNameStyle.install()

		X500Name.getDefaultStyle() shouldBeSameInstanceAs RFC4519Style.INSTANCE
	}
})
