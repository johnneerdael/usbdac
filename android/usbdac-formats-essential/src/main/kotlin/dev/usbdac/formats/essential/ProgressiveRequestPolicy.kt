package dev.usbdac.formats.essential

import java.io.IOException
import java.util.Locale

/** Only Media3's stable representation headers and a matching strong If-Range are accepted. */
internal object ProgressiveRequestPolicy {
    const val ICY_HEADER = "Icy-MetaData"
    const val ICY_VALUE = "1"
    private fun normalized(headers: Map<String, String>): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for ((name, value) in headers) {
            val key = name.lowercase(Locale.ROOT)
            if (result.put(key, value) != null) throw IOException("Duplicate request header")
        }
        return result
    }
    fun validateHeaders(expected: Map<String, String>, requested: Map<String, String>, strongEtag: String?) {
        val base = normalized(expected)
        val candidate = normalized(requested).toMutableMap()
        val ifRange = candidate.remove("if-range")
        if (candidate != base) throw IOException("Changed source representation headers")
        if (ifRange != null && (strongEtag.isNullOrBlank() || strongEtag.startsWith("W/", ignoreCase = true) || ifRange != strongEtag))
            throw IOException("Unverified If-Range")
    }
    fun strongEtag(headers: Map<String, List<String>>): String? {
        val matches = headers.filterKeys { it.equals("etag", ignoreCase = true) }.values.flatten()
        return matches.singleOrNull()?.takeIf { it.isNotBlank() && !it.startsWith("W/", ignoreCase = true) }
    }
    fun hasIcyMetadata(headers: Map<String, List<String>>): Boolean =
        headers.any { (name, values) -> name.equals("icy-metaint", ignoreCase = true) && values.any { it.isNotBlank() } }
}
