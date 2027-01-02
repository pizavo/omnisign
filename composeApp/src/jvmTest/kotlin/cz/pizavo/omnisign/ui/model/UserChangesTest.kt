package cz.pizavo.omnisign.ui.model

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies what a form saves for a setting that another program may have changed since the form was loaded
 * ([valueToSave], [setToSave], [namedToSave]): what the user changed is as in the form, and the rest as it is stored.
 */
class UserChangesTest : FunSpec({

	/** A thing with a name, such as a trusted list or a renewal job, and something to change in it. */
	fun thing(text: String) = text.substringBefore('=') to text.substringAfter('=')

	/** The things named in [text], such as `a=1 b=2`. */
	fun things(text: String) = text.split(' ').filter { it.isNotEmpty() }.map(::thing)

	/** What is saved when a form loaded with [loaded] shows [form] while [stored] is stored. */
	fun saved(loaded: String, form: String, stored: String): List<Pair<String, String>> =
		namedToSave(things(form), things(loaded), things(stored)) { it.first }

	test("a value is the form's once the user changed it, and the stored one otherwise") {
		valueToSave(form = 1, loaded = 1, stored = 1) shouldBe 1
		valueToSave(form = 1, loaded = 1, stored = 2) shouldBe 2
		valueToSave(form = 3, loaded = 1, stored = 1) shouldBe 3
		valueToSave(form = 3, loaded = 1, stored = 2) shouldBe 3
	}

	test("a set is the stored one with what the user added and without what they removed") {
		setToSave(form = setOf(1, 2), loaded = setOf(1, 2), stored = setOf(2, 3)) shouldBe setOf(2, 3)
		setToSave(form = setOf(2, 4), loaded = setOf(1, 2), stored = setOf(1, 2, 3)) shouldBe setOf(2, 3, 4)
		setToSave(form = setOf(2, 4), loaded = setOf(1, 2), stored = setOf(4)) shouldBe setOf(4)
		setToSave(form = emptySet(), loaded = setOf(1), stored = setOf(1)) shouldBe emptySet()
	}

	test("things nobody else changed are saved as the form shows them, in its order") {
		saved(loaded = "a=1 b=1", form = "b=1 a=2", stored = "a=1 b=1") shouldBe things("b=1 a=2")
	}

	test("things the user left alone are saved as they are stored, also those that are new or gone there") {
		saved(loaded = "a=1 b=1 c=1", form = "a=1 b=1 c=1", stored = "c=2 a=1 d=1") shouldBe things("c=2 a=1 d=1")
	}

	test("things the user added, changed or removed are saved as the form has them, the new ones at the end") {
		saved(loaded = "a=1 b=1 c=1", form = "b=2 c=1 d=1", stored = "e=1 c=3 b=3 a=1") shouldBe
			things("e=1 c=3 b=2 d=1")
	}

	test("a thing the user changed is saved though it is gone from the store, and one that both removed is not") {
		saved(loaded = "a=1 b=1 c=1", form = "a=2 c=1", stored = "c=2") shouldBe things("c=2 a=2")
	}

	test("a thing the user added is saved as in the form when another one was stored under its name meanwhile") {
		saved(loaded = "a=1", form = "a=1 b=1", stored = "b=2 a=1") shouldBe things("b=1 a=1")
	}

	test("things that share a name are all kept") {
		saved(loaded = "a=1 a=2 b=1", form = "a=1 a=2 b=2", stored = "a=1 a=2 b=1 c=1") shouldBe
			things("a=1 a=2 b=2 c=1")
		saved(loaded = "a=1 a=2", form = "a=1", stored = "a=1 a=2 c=1") shouldBe things("a=1 c=1")
	}
})
