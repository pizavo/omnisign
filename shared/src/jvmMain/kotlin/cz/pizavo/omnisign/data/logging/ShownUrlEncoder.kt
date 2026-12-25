package cz.pizavo.omnisign.data.logging

import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import java.nio.charset.Charset

/**
 * Logback's [PatternLayoutEncoder], which writes each line, and the stack trace of its exception, as
 * [shownLogText] shows them: without the passwords and access keys that the URLs in them may hold,
 * whoever logged the line. Everything else is written as the pattern gives it.
 *
 * The `logback.xml` of the CLI, the desktop app and the server name this class for each of their
 * appenders, and the CLI's `--log-file` uses it too, so it has to keep its name, its package and a
 * constructor without parameters: Logback creates it before any code of the app runs, and an appender
 * whose encoder it cannot create writes nothing. An operator's own `logback.xml` may name it as well.
 *
 * Only what is written is shortened. An appender that reads the events themselves, as the one of
 * [cz.pizavo.omnisign.data.repository.DssLogCapture] does, gets the whole text.
 */
class ShownUrlEncoder : PatternLayoutEncoder() {

	override fun encode(event: ILoggingEvent): ByteArray? =
		getLayout()?.doLayout(event)?.let { shownLogText(it).toByteArray(charset ?: Charset.defaultCharset()) }
}
