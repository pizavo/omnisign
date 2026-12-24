package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The setting that tells one of several objects in a list from the others, such as one trusted list. */
private const val NAME = "name"

/** The setting with the address of a timestamp server. */
private const val URL = "url"

/** The setting with the host of a proxy, whose address it makes with [PORT]. */
private const val HOST = "host"

/** The setting with the port of a proxy. */
private const val PORT = "port"

/** The setting with the address of a trusted list, a URL or a file. */
private const val SOURCE = "source"

/** The settings that say which server, proxy or trusted list a block is about. */
private val ADDRESS = listOf(URL, HOST, PORT, SOURCE)

/**
 * This configuration, as it is about to be written over the file that holds [stored], with every setting of that
 * file which this version of OmniSign does not know, as a newer version wrote it, put back into the block it was
 * in: the whole configuration, the global settings, a profile, or any block in them.
 *
 * A setting is unknown when [stored] holds it and [read], which has every setting this version read from the file,
 * does not. It is kept as long as [saved] still has the block it belongs to, so whatever the user removed goes with
 * everything in it. An entry of a map, such as a profile or a renewal job, is the same block under the same key,
 * and an object in a list is the same one with the same settings, or else under the same `name`. A block with the
 * address of a timestamp server, a proxy or a trusted list is another one once that address changes
 * ([sameAddress]): what a newer version keeps there, such as an account or a certificate, may be meant for the old
 * address alone. A setting this version once knew and has retired cannot be told from one of a newer version, and
 * is kept too.
 *
 * @param stored What the file holds.
 * @param read The configuration this version read from [stored], with the settings that have their default.
 * @param saved The configuration this one writes, with the settings that have their default, which this one lacks.
 */
internal fun JsonObject.withUnknownSettingsOf(stored: JsonObject, read: JsonObject, saved: JsonObject): JsonObject {
	val merged = toMutableMap()
	for ((setting, storedValue) in stored) {
		val readValue = read[setting]
		val savedValue = saved[setting]
		if (readValue == null) {
			merged.getOrPut(setting) { storedValue }
		} else if (savedValue != null && savedValue != JsonNull) {
			mergedValue(merged[setting], storedValue, readValue, savedValue)?.let { merged[setting] = it }
		}
	}
	return JsonObject(merged)
}

/**
 * What to write for a setting that [written] writes, or leaves out when it is `null`, because the setting has its
 * default: a block that holds no setting but unknown ones is written for them, and nothing for one without any. A
 * block whose address changed takes none.
 */
private fun mergedValue(
	written: JsonElement?,
	stored: JsonElement,
	read: JsonElement,
	saved: JsonElement,
): JsonElement? = when {
	stored is JsonObject && read is JsonObject && saved is JsonObject ->
		if (sameAddress(read, saved)) {
			(written as? JsonObject ?: JsonObject(emptyMap())).withUnknownSettingsOf(stored, read, saved)
				.takeIf { written != null || it.isNotEmpty() }
		} else {
			written
		}

	written is JsonArray && stored is JsonArray && read is JsonArray && saved is JsonArray ->
		mergedItems(written, stored, read, saved)

	else -> written
}

/**
 * The items of [written], each with the unknown settings of the item of [stored] it is the same as: the one whose
 * known settings are all the same, or else, among those no other item is the same as, the one of the same name
 * ([sameNamed]). Several may have one name, as two services of a trusted list may. Of several that fit an item,
 * the first is taken, so items that cannot be told apart keep their order.
 */
private fun mergedItems(written: JsonArray, stored: JsonArray, read: JsonArray, saved: JsonArray): JsonArray {
	val left = read.indices.toMutableList()
	val matches = mutableMapOf<Int, Int>()
	for (isSame in listOf<(JsonElement, JsonElement) -> Boolean>({ item, other -> item == other }, ::sameNamed)) {
		for (index in saved.indices - matches.keys) {
			val same = left.firstOrNull { isSame(read[it], saved[index]) } ?: continue
			left.remove(same)
			matches[index] = same
		}
	}
	return JsonArray(
		written.mapIndexed { index, item ->
			val same = matches[index]
			if (same == null) item else mergedValue(item, stored[same], read[same], saved[index]) ?: item
		},
	)
}

/** Whether [item] and [other], of two states of a list, are the same block, though changed: by name and address. */
private fun sameNamed(item: JsonElement, other: JsonElement): Boolean =
	item is JsonObject && other is JsonObject &&
		NAME in item && item[NAME] == other[NAME] && sameAddress(item, other)

/**
 * Whether two states of a block, [before] and [after], name the same address, or neither names one. A stored
 * password stays with its server by the same rule: a URL may change as long as it points at the same server
 * ([TimestampServerConfig.sameServer]), and a proxy's host in the case of its letters ([HttpProxyConfig.sameHost]).
 * An object is no address, but a profile, a renewal job or a draft that the user gave the name of such a setting.
 */
private fun sameAddress(before: JsonObject, after: JsonObject): Boolean = ADDRESS.all { setting ->
	val old = before[setting]
	val new = after[setting]
	when {
		old == new || old is JsonObject || new is JsonObject -> true
		old !is JsonPrimitive || new !is JsonPrimitive -> false
		setting == URL -> TimestampServerConfig.sameServer(old.content, new.content)
		setting == HOST -> HttpProxyConfig.sameHost(old.content, new.content)
		else -> false
	}
}
