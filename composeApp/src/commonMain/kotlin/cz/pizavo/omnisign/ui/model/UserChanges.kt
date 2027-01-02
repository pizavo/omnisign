package cz.pizavo.omnisign.ui.model

/**
 * The value a form saves for one setting: that of the [form] when the user changed it since it was [loaded], and
 * otherwise the one that is [stored] by then, as the CLI, an import or another window may have changed it while the
 * form was open.
 *
 * @param form The value the form shows.
 * @param loaded The value the form showed when it was loaded, or after its last save.
 * @param stored The value the configuration holds as the form is saved.
 */
internal fun <T> valueToSave(form: T, loaded: T, stored: T): T = if (form == loaded) stored else form

/**
 * The set a form saves: the [stored] one with what the user added to the [form] since it was [loaded], and without
 * what they removed from it.
 */
internal fun <T> setToSave(form: Set<T>, loaded: Set<T>, stored: Set<T>): Set<T> =
	stored - (loaded - form) + (form - loaded)

/**
 * The things a form saves that are told apart by their [name], such as the custom trusted lists: those the user
 * added, changed or removed since the form was [loaded] as they are in the [form], and all others as they are
 * [stored], in the stored order with the new ones at the end. While nobody else changed them, that is the [form].
 */
internal fun <T> namedToSave(form: List<T>, loaded: List<T>, stored: List<T>, name: (T) -> String): List<T> {
	if (stored == loaded) return form
	val inForm = form.groupBy(name)
	val before = loaded.groupBy(name)
	val changed = (inForm.keys + before.keys).filterTo(HashSet()) { inForm[it] != before[it] }
	val inStore = stored.groupBy(name)
	return inStore.flatMap { (key, things) -> if (key in changed) inForm[key].orEmpty() else things } +
		form.filter { name(it) in changed && name(it) !in inStore }
}
