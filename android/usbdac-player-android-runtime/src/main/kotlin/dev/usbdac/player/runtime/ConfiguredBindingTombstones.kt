package dev.usbdac.player.runtime

import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/** Weak identity tombstones reject reuse while allowing retired capabilities to be collected. */
internal class ConfiguredBindingTombstones<T : Any> {
    private val queue = ReferenceQueue<T>()
    private class Key<T : Any>(value: T, queue: ReferenceQueue<T>? = null) : WeakReference<T>(value, queue) {
        private val hash = System.identityHashCode(value)
        override fun hashCode() = hash
        override fun equals(other: Any?): Boolean = this === other || other is Key<*> && get()?.let { it === other.get() } == true
    }
    private val used = HashSet<Key<T>>()
    private fun reap() { while (true) { val ref = queue.poll() ?: return; used.remove(ref) } }
    fun contains(value: T): Boolean { reap(); return used.contains(Key(value)) }
    fun remove(value: T) { reap(); used.remove(Key(value)) }
    fun add(value: T): Boolean { reap(); if (used.size >= 4096) return false; return used.add(Key(value, queue)) }
}
