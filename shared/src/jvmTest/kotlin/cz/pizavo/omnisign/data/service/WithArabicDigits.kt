package cz.pizavo.omnisign.data.service

import java.util.Locale

/**
 * Run [block] with a regional format whose digits are Arabic, as on a computer set to Arabic (Egypt), and put the
 * former one back.
 *
 * The locale names its digits itself (`-u-nu-arab`), as the locale data that gives `ar-EG` them is in a JDK module
 * the packages, and so the specs, run without. It first makes sure that `String.format` really writes them, so that
 * a test cannot pass because the locale had no effect.
 *
 * @param block What to run meanwhile.
 * @return What [block] returned.
 */
internal fun <T> withArabicDigits(block: () -> T): T {
	val former = Locale.getDefault(Locale.Category.FORMAT)
	Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG-u-nu-arab"))
	return try {
		check("%02d".format(2) == "\u0660\u0662") { "The locale does not write Arabic digits" }
		block()
	} finally {
		Locale.setDefault(Locale.Category.FORMAT, former)
	}
}
