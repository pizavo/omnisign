package cz.pizavo.omnisign.cli

import com.github.ajalt.clikt.parameters.options.NullableOption
import com.github.ajalt.clikt.parameters.options.RawOption
import com.github.ajalt.clikt.parameters.options.convert
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.sensitive

/**
 * Wrap this option's value in [Sensitive] as soon as Clikt has read it, for an option that takes a password.
 *
 * Clikt prints a command as its name and the values of its options, so without the wrapper the password would show
 * wherever a command ends up in a log line or an error message. The help shows the option as it does any other that
 * takes a text.
 *
 * @return The option, whose value prints as `***`.
 */
fun RawOption.asSensitive(): NullableOption<Sensitive<String>, Sensitive<String>> =
	convert({ localization.stringMetavar() }) { it.sensitive() }
