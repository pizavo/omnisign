package cz.pizavo.omnisign.auth

import cz.pizavo.omnisign.domain.model.value.Sensitive
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration

/**
 * An OAuth `state` as the server's nonce manager would have issued it [age] ago.
 *
 * Ktor's [io.ktor.util.StatelessHmacNonceManager] writes a nonce as `random+time+mac`, where
 * `time` is `System.nanoTime()` at issue in 16 hex digits and `mac` is the lower-case hex
 * HMAC-SHA256 of `random:time` under the configured key. Signing an earlier `time` ages a
 * `state` without waiting for it. `System.nanoTime()` counts from an arbitrary origin, so an
 * issue time before that origin is written with a sign, which the manager parses all the same.
 *
 * @param secret The key the server signs its states with, `auth.oauthStateSecret`.
 */
internal fun agedOAuthState(secret: Sensitive<String>, age: Duration): String {
	val issuedAt = System.nanoTime() - age.inWholeNanoseconds
	val time = if (issuedAt >= 0) {
		issuedAt.toString(16).padStart(16, '0')
	} else {
		"-" + (-issuedAt).toString(16).padStart(15, '0')
	}
	val random = "agedstatenonce"
	val mac = Mac.getInstance("HmacSHA256").run {
		init(SecretKeySpec(secret.value.toByteArray(Charsets.UTF_8), "HmacSHA256"))
		doFinal("$random:$time".toByteArray(Charsets.ISO_8859_1))
	}
	return "$random+$time+${mac.joinToString("") { "%02x".format(it) }}"
}
