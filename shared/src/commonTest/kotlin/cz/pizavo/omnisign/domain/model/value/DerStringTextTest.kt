package cz.pizavo.omnisign.domain.model.value

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies [derStringText]: the text of each ASN.1 string type a name can hold, and `null` for a value that is no
 * string, is cut short or goes on too long, or whose characters do not exist.
 */
class DerStringTextTest : FunSpec({

    /** The DER encoding with the tag [tag] and the content [content], both in hexadecimal digits. */
    fun der(tag: String, content: String): ByteArray =
        (tag + (content.length / 2).toByte().toHexString() + content).hexToByteArray()

    val strings = listOf(
        Triple("UTF8String", der("0c", "4a69c599c3ad"), "Jiří"),
        Triple("UTF8String with an emoji", der("0c", "f09f9880"), "😀"),
        Triple("NumericString", der("12", "3130312032"), "101 2"),
        Triple("PrintableString", der("13", "4a616e65"), "Jane"),
        Triple("TeletexString", der("14", "4a69ed"), "Jií"),
        Triple("IA5String", der("16", "6a40612e637a"), "j@a.cz"),
        Triple("VisibleString", der("1a", "4a616e65"), "Jane"),
        Triple("GeneralString", der("1b", "4a616e65"), "Jane"),
        Triple("UniversalString", der("1c", "0000004a000000690000015900" + "0000ed"), "Jiří"),
        Triple("UniversalString with an emoji", der("1c", "0001f6000010ffff"), "😀\uDBFF\uDFFF"),
        Triple("UniversalString at the edge of the surrogate pairs", der("1c", "0000ffff00010000"), "\uFFFF\uD800\uDC00"),
        Triple("UniversalString with a null character", der("1c", "0000004a00000000"), "J" + Char(0)),
        Triple("BMPString", der("1e", "004a0069015900ed"), "Jiří"),
        Triple("empty UTF8String", der("0c", ""), ""),
    )

    strings.forEach { (type, encoding, text) ->
        test("reads the text of a value of the type $type") {
            derStringText(encoding) shouldBe text
        }
    }

    test("reads a text whose length takes one or two bytes of its own") {
        val hundredAndThirty = "a".repeat(130)
        val threeHundred = "a".repeat(300)

        derStringText("0c8182".hexToByteArray() + hundredAndThirty.encodeToByteArray()) shouldBe hundredAndThirty
        derStringText("0c82012c".hexToByteArray() + threeHundred.encodeToByteArray()) shouldBe threeHundred
    }

    val others = mapOf(
        "a BIT STRING" to der("03", "04f0"),
        "a SEQUENCE" to der("30", "0c014a"),
        "no value at all" to ByteArray(0),
        "a tag alone" to "0c".hexToByteArray(),
        "a value cut short" to "0c024a".hexToByteArray(),
        "a value followed by another byte" to "0c014a00".hexToByteArray(),
        "a length whose bytes are missing" to "0c82".hexToByteArray(),
        "a length written in three bytes" to "0c830000014a".hexToByteArray(),
        "a value without a length" to "0c804a0000".hexToByteArray(),
        "bytes that are no UTF-8" to der("0c", "ff"),
        "half a character of a BMPString" to der("1e", "004a00"),
        "part of a character of a UniversalString" to der("1c", "0000004a0000"),
        "a character after the last there is" to der("1c", "00110000"),
        "a character with a negative number" to der("1c", "ffffffff"),
    )

    others.forEach { (what, encoding) ->
        test("reads no text from $what") {
            derStringText(encoding) shouldBe null
        }
    }
})
