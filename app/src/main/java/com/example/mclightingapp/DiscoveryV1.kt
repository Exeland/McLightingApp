package com.example.mclightingapp

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader

private val deviceIdPattern = Regex("mclighting-[0-9a-f]{12}")
private val textFields = setOf("type", "name", "id", "firmware", "version")

internal fun parseDiscovery(body: String, address: String): DevListItem? {
    val fields = mutableMapOf<String, String>()
    val seen = mutableSetOf<String>()
    try {
        JsonReader(StringReader(body)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                if (!seen.add(key)) return null
                when {
                    key in textFields && reader.peek() == JsonToken.STRING -> fields[key] = reader.nextString()
                    key == "api_version" && reader.peek() == JsonToken.NUMBER -> fields[key] = reader.nextString()
                    key in textFields || key == "api_version" -> return null
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) return null
        }
    } catch (_: IOException) {
        return null
    } catch (_: IllegalStateException) {
        return null
    }
    val name = fields["name"] ?: return null
    val id = fields["id"] ?: return null
    val version = fields["version"] ?: return null
    val firmware = fields["firmware"] ?: return null
    if (fields["type"] != "McLighting" || fields["api_version"] != "1" ||
        !deviceIdPattern.matches(id) || !validMetadata(name) ||
        !validMetadata(version) || firmware != "McLightingIDF") return null
    return DevListItem(name, address, "", id, firmware = firmware,
        firmwareVersion = version, discoveryApi = 1, lastSeen = System.currentTimeMillis())
}

private fun validMetadata(text: String) =
    text.isNotEmpty() && text.toByteArray(Charsets.UTF_8).size <= 31 && text.none { it.isISOControl() }
