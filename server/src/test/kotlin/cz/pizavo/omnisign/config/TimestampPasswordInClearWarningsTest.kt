package cz.pizavo.omnisign.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.server.testing.*
import org.slf4j.LoggerFactory
import kotlin.io.path.writeText

/**
 * Unit tests for [timestampPasswordInClearWarnings], and a check that the server logs each of them at startup.
 *
 * A timestamp server of `signing.yml` reached over plain http with a username receives its HTTP Basic password
 * unencrypted. The server warns once for each such server, the global default's and each profile's own, and
 * stays silent for https, for a server without a username, and for a profile that only uses the global one.
 * Nothing is refused.
 */
class TimestampPasswordInClearWarningsTest : FunSpec({

    val plainHttp = TimestampServerConfig(url = "http://tsa.example.org/tsr", username = "omnisign")

    test("one warning for the global default's plain http timestamp server with a username") {
        val warnings = timestampPasswordInClearWarnings(AppConfig(global = GlobalConfig(timestampServer = plainHttp)))

        warnings shouldContainExactly listOf(
            "⚠️  The timestamp server of the global default, http://tsa.example.org/tsr, is reached over plain " +
                "http, so the password of 'omnisign' goes over the network in clear text with every timestamp " +
                "request. Use an https URL in signing.yml if the server offers one.",
        )
    }

    test("one warning for each profile with a plain http timestamp server of its own, in declaration order") {
        val config = AppConfig(
            profiles = mapOf(
                "inherits" to ProfileConfig(name = "inherits"),
                "first" to ProfileConfig(name = "first", timestampServer = plainHttp),
                "secure" to ProfileConfig(
                    name = "secure",
                    timestampServer = plainHttp.copy(url = "https://tsa.example.org/tsr"),
                ),
                "second" to ProfileConfig(name = "second", timestampServer = plainHttp.copy(username = "seal")),
            ),
        )

        val warnings = timestampPasswordInClearWarnings(config)

        warnings shouldHaveSize 2
        warnings[0].startsWith("⚠️  The timestamp server of profile 'first', http://tsa.example.org/tsr,") shouldBe
            true
        warnings[1].startsWith("⚠️  The timestamp server of profile 'second', http://tsa.example.org/tsr,") shouldBe
            true
        warnings[1].contains("the password of 'seal'") shouldBe true
    }

    test("a warning names the entry to correct, but shows its URL without the credentials in it") {
        val secret = plainHttp.copy(url = " http://user:secret@host/path?key=token#x")
        val config = AppConfig(
            global = GlobalConfig(timestampServer = secret),
            profiles = mapOf("work" to ProfileConfig(name = "work", timestampServer = secret)),
        )

        val warnings = timestampPasswordInClearWarnings(config)

        warnings shouldHaveSize 2
        warnings[0] shouldContain "The timestamp server of the global default, http://...@host/path?..., is reached"
        warnings[1] shouldContain "The timestamp server of profile 'work', http://...@host/path?..., is reached"
        for (warning in warnings) {
            listOf("secret", "token", "user:", "#x").forEach { warning shouldNotContain it }
        }
    }

    test("no warning for https, for a timestamp server without a username, or for none at all") {
        val config = AppConfig(
            global = GlobalConfig(timestampServer = plainHttp.copy(username = null)),
            profiles = mapOf(
                "secure" to ProfileConfig(
                    name = "secure",
                    timestampServer = plainHttp.copy(url = "https://tsa.example.org/tsr"),
                ),
                "none" to ProfileConfig(name = "none"),
            ),
        )

        timestampPasswordInClearWarnings(config).shouldBeEmpty()
        timestampPasswordInClearWarnings(AppConfig()).shouldBeEmpty()
    }

    test("the server logs a warning at startup for a plain http timestamp server of signing.yml, and starts") {
        val workDir = tempdir().toPath()
        val signingFile = workDir.resolve("signing.yml").also {
            it.writeText(
                """
                global:
                  timestampServer:
                    url: "http://tsa.example.org/tsr"
                    username: "omnisign"
                profiles:
                  inline:
                    - name: archive
                      timestampServer:
                        url: "https://tsa.example.org/tsr"
                        username: "omnisign"
                """.trimIndent(),
            )
        }
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val omnisignLogger = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
        omnisignLogger.addAppender(appender)
        try {
            testApplication {
                application {
                    module(
                        ServerConfig(
                            listen = ListenConfig(host = "127.0.0.1"),
                            cors = CorsConfig(allowedOrigins = listOf("*")),
                            signingConfigFile = signingFile.toString(),
                            trustStoreDir = workDir.resolve("trust").toString(),
                        ),
                    )
                }
                startApplication()
            }
        } finally {
            omnisignLogger.detachAppender(appender)
        }

        val warnings = appender.list.filter { "in clear text" in it.formattedMessage }
        warnings shouldHaveSize 1
        warnings.single().level shouldBe Level.WARN
        warnings.single().formattedMessage.contains("of the global default, http://tsa.example.org/tsr,") shouldBe
            true
    }
})
