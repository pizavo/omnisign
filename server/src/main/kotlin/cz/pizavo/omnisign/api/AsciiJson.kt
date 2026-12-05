package cz.pizavo.omnisign.api

/**
 * [json] with every character from U+007F up written as a JSON `\uXXXX` escape, so that it can be
 * sent as the value of a response header.
 *
 * Netty writes a header's value one byte per character and turns each character above U+00FF into
 * `?`, so a certificate holder's name such as `Jiří Dvořák` would reach the client as `Ji?í Dvo?ák`.
 * The escapes keep the value to printable ASCII, and a JSON parser reads them back as the characters
 * they stand for, so a client gets the same document. A character outside the Basic Multilingual
 * Plane becomes the escapes of its two UTF-16 surrogates, as JSON writes it. [json] needs no escape
 * below U+0020, since a serializer escapes such characters within strings and writes none between.
 */
fun asciiJson(json: String): String = buildString(json.length) {
	for (char in json) {
		if (char.code < 0x7F) append(char) else append("\\u").append(char.code.toString(16).padStart(4, '0'))
	}
}
