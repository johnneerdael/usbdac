package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class RoutingChildrenTest {
    @Test fun concurrentPeriodsOfOneSourceKeepDistinctOwnersAcrossRelease() {
        data class Period(val source: String, val occurrence: String)
        val children = RoutingChildren<Period>()
        val first = Period("same-source", "period-1")
        val next = Period("same-source", "period-2")
        val firstKey = children.add(first)
        val nextKey = children.add(next)
        assertNotEquals(firstKey, nextKey)
        assertSame(first, children[firstKey])
        assertSame(next, children[nextKey])
        assertSame(first, children.remove(firstKey))
        assertNull(children[firstKey])
        assertSame(next, children[nextKey])
        val replacement = Period("same-source", "period-3")
        val replacementKey = children.add(replacement)
        assertNotEquals(firstKey, replacementKey)
        assertSame(replacement, children[replacementKey])
        assertSame(next, children[nextKey])
    }
}
