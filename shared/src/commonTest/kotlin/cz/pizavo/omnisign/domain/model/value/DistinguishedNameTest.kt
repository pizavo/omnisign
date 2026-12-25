package cz.pizavo.omnisign.domain.model.value

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Verifies [commonNameOf] — the CN-from-DN extraction shared by certificate display and
 * the signing-critical alias derivation.  A name without a common name to show is `null`,
 * for which each caller has a fallback of its own, and the value has to come back as the
 * certificate holds it, however RFC 4514 or RFC 2253 escape, quote or encode it, since the
 * alias and the displayed name are both made of it.  Also verifies [earlierCommonNameOf],
 * which reads a blank or encoded name as aliases saved earlier hold it.
 */
class DistinguishedNameTest : FunSpec({

    test("extracts the CN value from a typical RFC 2253 DN") {
        commonNameOf("CN=Jane Doe,O=Acme,C=CZ") shouldBe "Jane Doe"
    }

    test("trims whitespace around the CN value and its RDN") {
        commonNameOf("O=Acme, CN= Jane Doe ,C=CZ") shouldBe "Jane Doe"
    }

    test("finds the CN even when it is not the first RDN") {
        commonNameOf("O=Acme,CN=Bob,C=CZ") shouldBe "Bob"
    }

    test("returns null when no CN RDN is present") {
        commonNameOf("O=Acme,C=CZ") shouldBe null
    }

    test("returns null for a CN that is empty or blank") {
        commonNameOf("CN=,O=Acme") shouldBe null
        commonNameOf("""CN=\ ,O=Acme""") shouldBe null
        commonNameOf("CN=#0c00,O=Acme") shouldBe null
    }

    test("handles a DN consisting solely of the CN") {
        commonNameOf("CN=Solo") shouldBe "Solo"
    }

    test("ignores OID-form RDNs and returns the CN unchanged") {
        commonNameOf("CN=Píža Vojtěch,2.5.4.97=#160b56") shouldBe "Píža Vojtěch"
    }

    test("reads an escaped comma as part of the CN, where splitting at every comma cut it short") {
        commonNameOf("""CN=ACME\, s.r.o.,O=ACME,C=CZ""") shouldBe "ACME, s.r.o."
    }

    test("reads a quoted CN whole and without its quotes") {
        commonNameOf("""CN="Seznam.cz, a.s.", O=Seznam.cz, C=CZ""") shouldBe "Seznam.cz, a.s."
    }

    test("keeps the spaces inside a quoted CN") {
        commonNameOf("""CN=" Jane Doe ",C=CZ""") shouldBe " Jane Doe "
    }

    test("reads an escaped quote inside a quoted CN") {
        commonNameOf("""CN="Say \"hi\"",C=CZ""") shouldBe "Say \"hi\""
    }

    test("reads the CN of a multi-valued RDN on either side of its plus sign") {
        commonNameOf("CN=Jane Doe+2.5.4.5=#1303313233,O=Acme") shouldBe "Jane Doe"
        commonNameOf("SERIALNUMBER=123 + CN=Jane Doe, O=Acme") shouldBe "Jane Doe"
    }

    test("compares the attribute type regardless of case") {
        commonNameOf("cn=Jane Doe,o=Acme") shouldBe "Jane Doe"
        commonNameOf("O=Acme,Cn=Bob") shouldBe "Bob"
    }

    test("reads every character RFC 2253 escapes as itself") {
        commonNameOf("""CN=a\+b\=c\<d\>e\#f\;g\"h\\i\,j,O=Acme""") shouldBe """a+b=c<d>e#f;g"h\i,j"""
    }

    test("reads a run of hex pairs as the UTF-8 bytes it writes, in either case and at the end of the value") {
        commonNameOf("""CN=Nov\C3\A1k,C=CZ""") shouldBe "Novák"
        commonNameOf("""CN=Nov\c3\a1,C=CZ""") shouldBe "Nová"
        commonNameOf("""CN=a\2Cb\5Cc""") shouldBe """a,b\c"""
    }

    test("reads the NUL RFC 2253 writes as a hex pair") {
        commonNameOf("""CN=a\00b,O=Acme""") shouldBe "a${Char(0)}b"
    }

    test("keeps a space written as an escape at either end of the CN") {
        commonNameOf("""CN=\ Jane Doe\ ,O=Acme""") shouldBe " Jane Doe "
    }

    test("drops the whitespace the name leaves unescaped at the ends of the CN") {
        commonNameOf("CN=\tJane Doe\n,O=Acme") shouldBe "Jane Doe"
        commonNameOf("CN=\"Jane Doe\"  ,O=Acme") shouldBe "Jane Doe"
    }

    test("finds no CN inside the value of another attribute") {
        commonNameOf("""O=Foo\,CN=Bank,C=CZ""") shouldBe null
        commonNameOf("""O="Foo,CN=Bank", C=CZ""") shouldBe null
    }

    test("accepts a semicolon between RDNs") {
        commonNameOf("O=Acme;CN=Office 101") shouldBe "Office 101"
    }

    test("returns a value in the hex form that is no string as written") {
        commonNameOf("CN=#030204f0 ,O=Acme") shouldBe "#030204f0"
        commonNameOf("CN=#0c094a616e6520446f65,O=Acme") shouldBe "#0c094a616e6520446f65"
        commonNameOf("CN=#1 Seal,O=Acme") shouldBe "#1 Seal"
        commonNameOf("CN=#,O=Acme") shouldBe "#"
    }

    test("reads the text of a string written in the #hex form") {
        commonNameOf("CN=#0c084a616e6520446f65 ,O=Acme") shouldBe "Jane Doe"
        commonNameOf("CN=#1C100000004A0000006100000069000000ED,O=Acme") shouldBe "Jaií"
    }

    test("a value that only starts with a hash sign stays as it is") {
        commonNameOf("""CN=\#0c024a61,O=Acme""") shouldBe "#0c024a61"
        commonNameOf("""CN="#0c024a61",O=Acme""") shouldBe "#0c024a61"
    }

    test("passes over a blank CN for one that has a value") {
        commonNameOf("CN=,CN=Jane Doe,O=Acme") shouldBe "Jane Doe"
    }

    test("reads the first CN as earlier versions did, a blank or encoded one included") {
        earlierCommonNameOf("CN=,CN=Jane Doe,O=Acme") shouldBe ""
        earlierCommonNameOf("CN=#0c084a616e6520446f65 ,O=Acme") shouldBe "#0c084a616e6520446f65"
        earlierCommonNameOf("""O=Acme,CN=ACME\, s.r.o.""") shouldBe "ACME, s.r.o."
        earlierCommonNameOf("O=Acme,C=CZ") shouldBe null
    }

    test("keeps a lone backslash at the end of the name") {
        commonNameOf("""O=Acme,CN=Jane\""") shouldBe """Jane\"""
    }

    test("allows spaces around the equals sign") {
        commonNameOf("O = Acme , CN = Jane Doe") shouldBe "Jane Doe"
    }

    test("takes the first of several CNs") {
        commonNameOf("CN=Leaf,CN=Users,DC=example") shouldBe "Leaf"
    }

    test("reads an attribute without an equals sign as no CN") {
        commonNameOf("CN,O=Acme") shouldBe null
    }
})
