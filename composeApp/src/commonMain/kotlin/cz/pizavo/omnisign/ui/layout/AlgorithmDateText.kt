package cz.pizavo.omnisign.ui.layout

import androidx.compose.runtime.Composable
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.value.formatDate
import cz.pizavo.omnisign.ui.platform.LocalAppDateFormat
import cz.pizavo.omnisign.ui.platform.LocalAppLocale
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import omnisign.composeapp.generated.resources.Res
import omnisign.composeapp.generated.resources.settings_policy_differences_key_size
import org.jetbrains.compose.resources.stringResource

/**
 * The name under which the settings show an [algorithm] of a validation policy whose date counts for keys of at least
 * [keySize] bits, or for all of them when that is `null`: `RSA, from 1900 bits` or `SHA224`.
 */
@Composable
internal fun algorithmText(algorithm: String, keySize: Int?): String {
	val name = shownInReport(algorithm)
	return keySize?.let { stringResource(Res.string.settings_policy_differences_key_size, name, it) } ?: name
}

/** This day in the date format and the language of the app, whatever time zone the user is in. */
@Composable
internal fun LocalDate.shown(): String = atStartOfDayIn(TimeZone.UTC).formatDate(
	timeZone = TimeZone.UTC,
	dateFormat = LocalAppDateFormat.current,
	language = LocalAppLocale.current,
)
