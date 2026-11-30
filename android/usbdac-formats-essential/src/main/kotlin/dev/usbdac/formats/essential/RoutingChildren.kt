package dev.usbdac.formats.essential

/** Child IDs are owned by periods, including concurrent periods of the same MediaSource. */
internal class RoutingChildren<T : Any> {
    private val owners = mutableMapOf<Int, T>()
    private var next = 0
    fun add(owner: T): Int {
        check(next < Int.MAX_VALUE) { "Routed child ID space exhausted" }
        val key = ++next
        check(owners.put(key, owner) == null)
        return key
    }
    operator fun get(key: Int): T? = owners[key]
    val size: Int get() = owners.size
    fun remove(key: Int): T? = owners.remove(key)
}
