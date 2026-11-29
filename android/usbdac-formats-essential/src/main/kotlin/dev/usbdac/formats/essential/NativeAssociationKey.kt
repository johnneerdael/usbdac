package dev.usbdac.formats.essential

/** A source cache key is unchanged; only its optional resolver projection is bounded. */
internal object NativeAssociationKey {
    fun project(cacheKey: String?): String? = cacheKey?.takeIf { it.isNotBlank() && it.length <= 256 }
}
