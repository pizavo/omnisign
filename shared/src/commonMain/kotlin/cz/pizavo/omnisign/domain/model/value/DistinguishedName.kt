package cz.pizavo.omnisign.domain.model.value

/**
 * The attribute type of a common name, which a distinguished name may write in any case.
 */
private const val COMMON_NAME_TYPE = "CN"

/**
 * The characters that end an attribute of a distinguished name where they are neither escaped
 * nor quoted: `,` between RDNs, `;` in its place as RFC 2253 lets older writers put it, and `+`
 * between the attributes of a multi-valued RDN.
 */
private const val ATTRIBUTE_SEPARATORS = ",;+"

/**
 * The hexadecimal digits, by value, that a `\hh` pair is written in.
 */
private const val HEX_DIGITS = "0123456789abcdef"

/**
 * The length of a `\hh` pair.
 */
private const val HEX_PAIR_LENGTH = 3

/**
 * The radix of a `\hh` pair's digits.
 */
private const val HEX_RADIX = 16

/**
 * Extracts the value of the first `CN` attribute that has one from a distinguished name in
 * the string form RFC 4514 (and RFC 2253 before it) defines, the form `X500Principal.getName()` gives.
 *
 * Single source of truth shared by the certificate-dropdown display
 * ([cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo] common-name rendering)
 * and the signing-critical certificate-alias derivation in the JVM data layer, which both
 * read it from the same RFC 2253 rendering of the subject, so the common name a user sees
 * and the one baked into the resolution alias are always computed identically.  Pure
 * string handling — deliberately in `commonMain` so the Compose UI module and the JVM token
 * service share one implementation instead of each re-implementing the parse.
 *
 * The name is read as the RFCs define it. Attributes end at a `,`, at the `;` RFC 2253
 * accepts in its place, and at the `+` between the attributes of a multi-valued RDN, but
 * not where that character is escaped with a backslash or stands inside a quoted value.
 * The attribute type is compared regardless of case. The value comes back as the
 * certificate holds it: quotes removed, `\c` read as `c`, and a run of `\hh` pairs read as
 * the UTF-8 bytes it writes. So `CN=ACME\, s.r.o.,C=CZ` and `CN="ACME, s.r.o.", C=CZ` both
 * give `ACME, s.r.o.`, and `O=Foo\,CN=Bank,C=CZ` has no common name. A name writes a value it
 * has no string form for as `#` and its DER encoding in hexadecimal digits, and
 * `X500Principal` writes a UniversalString so too. Such a value comes back as its text where
 * it is a string ([derStringText]), and as written where it is not.
 *
 * Whitespace left unescaped and unquoted at either end of the value is dropped, as are the
 * spaces RFC 2253 allows around the separators and the `=`; a space written as `\ ` stays.
 * A `CN` whose value is empty, or white space alone, counts as none, so a name with no other
 * one yields `null`, as a name without a `CN` attribute does.  Callers apply their own
 * fallback (the full DN, a placeholder, …) so this function imposes no display policy.
 *
 * @param dn The distinguished name, e.g. `CN=Jane Doe,O=Acme,C=CZ`.
 * @return The first `CN` value that is not blank, or `null` when there is none.
 */
fun commonNameOf(dn: String): String? =
    commonNameTextsOf(dn).firstNotNullOfOrNull { text ->
        (hexStringOf(text) ?: attributeValueOf(text)).takeIf { it.isNotBlank() }
    }

/**
 * The value of the first `CN` attribute of [dn] as [commonNameOf] read it before it decoded a
 * `#hex` value and passed over a blank one: a `#hex` value as written, and a blank one as it is.
 * The aliases of certificates that were saved then hold it.
 *
 * @param dn The distinguished name, as [commonNameOf] takes it.
 * @return The first `CN` value, or `null` when no `CN` attribute is present.
 */
internal fun earlierCommonNameOf(dn: String): String? =
    commonNameTextsOf(dn).firstOrNull()?.let(::attributeValueOf)

/**
 * The values of the `CN` attributes of [dn] as it writes them, each the text after the `=`.
 *
 * @param dn The distinguished name.
 * @return The texts, in the order [dn] writes them.
 */
private fun commonNameTextsOf(dn: String): List<String> =
    attributesOf(dn)
        .filter { attributeTypeOf(it).equals(COMMON_NAME_TYPE, ignoreCase = true) }
        .map { it.substringAfter('=') }

/**
 * The text of the string that [text], what follows the `=` of an attribute, writes in the `#hex`
 * form.
 *
 * @param text The text after the attribute's `=`.
 * @return The string, or `null` when [text] is not in that form or its value is no string.
 */
private fun hexStringOf(text: String): String? {
    val written = text.trim()
    if (!written.startsWith('#')) return null
    return runCatching { written.substring(1).hexToByteArray() }.getOrNull()?.let(::derStringText)
}

/**
 * Splits [dn] into its attributes, as `type=value` texts with the whitespace around them
 * left in place, at every [ATTRIBUTE_SEPARATORS] character that is neither escaped with a
 * backslash nor inside a quoted value.
 *
 * @param dn The distinguished name to split.
 * @return The attributes of [dn], in the order it writes them.
 */
private fun attributesOf(dn: String): List<String> {
    val attributes = mutableListOf<String>()
    var start = 0
    var quoted = false
    var index = 0
    while (index < dn.length) {
        when (dn[index]) {
            '\\' -> index++
            '"' -> quoted = !quoted
            in ATTRIBUTE_SEPARATORS -> if (!quoted) {
                attributes += dn.substring(start, index)
                start = index + 1
            }
        }
        index++
    }
    attributes += dn.substring(start)
    return attributes
}

/**
 * The type of [attribute], the text before its first `=` without the spaces around it, or an
 * empty text when [attribute] has no `=`.
 *
 * @param attribute An attribute as [attributesOf] splits it off.
 * @return The attribute type as [attribute] writes it.
 */
private fun attributeTypeOf(attribute: String): String =
    attribute.substringBefore('=', missingDelimiterValue = "").trim()

/**
 * Reads [text], what follows the `=` of an attribute, as the value it writes, as
 * [commonNameOf] describes, save that a `#hex` value stays as written: any other with its quotes
 * removed, its escapes read, and the whitespace that is neither escaped nor quoted dropped from
 * both ends.
 *
 * @param text The text after the attribute's `=`.
 * @return The attribute value.
 */
private fun attributeValueOf(text: String): String {
    val written = text.trimStart()
    if (written.startsWith('#')) return written.trimEnd()
    val value = StringBuilder()
    var kept = 0
    var index = 0
    while (index < written.length) {
        val char = written[index]
        val bytes = hexPairsAt(written, index)
        when {
            bytes.isNotEmpty() -> {
                value.append(bytes.decodeToString())
                index += bytes.size * HEX_PAIR_LENGTH
            }
            char == '\\' && index + 1 < written.length -> {
                value.append(written[index + 1])
                index += 2
            }
            else -> {
                if (char != '"') value.append(char)
                index++
            }
        }
        if (!char.isWhitespace()) kept = value.length
    }
    return value.substring(0, kept)
}

/**
 * The bytes that a run of `\hh` pairs starting at [start] of [text] writes, each pair a
 * backslash followed by two hexadecimal digits.
 *
 * @param text The text to read the pairs from.
 * @param start Where the first pair would start.
 * @return The bytes of the pairs, in order, or none when no pair starts at [start].
 */
private fun hexPairsAt(text: String, start: Int): ByteArray {
    val bytes = mutableListOf<Byte>()
    var index = start
    while (index + HEX_PAIR_LENGTH <= text.length && text[index] == '\\') {
        val high = HEX_DIGITS.indexOf(text[index + 1].lowercaseChar())
        val low = HEX_DIGITS.indexOf(text[index + 2].lowercaseChar())
        if (high < 0 || low < 0) break
        bytes += (high * HEX_RADIX + low).toByte()
        index += HEX_PAIR_LENGTH
    }
    return bytes.toByteArray()
}
