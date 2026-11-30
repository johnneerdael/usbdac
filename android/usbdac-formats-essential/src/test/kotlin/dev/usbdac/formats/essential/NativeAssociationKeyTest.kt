package dev.usbdac.formats.essential

import org.junit.Assert.*
import org.junit.Test

class NativeAssociationKeyTest {
    @Test fun unrelatedCacheKeysArePreservedOutsideTheOptionalAssociationProjection() {
        assertNull(NativeAssociationKey.project(null)); assertNull(NativeAssociationKey.project(" "))
        val longKey = "x".repeat(257); assertNull(NativeAssociationKey.project(longKey)); assertEquals(257, longKey.length)
        assertEquals("pair-a", NativeAssociationKey.project("pair-a"))
        assertEquals("x".repeat(256), NativeAssociationKey.project("x".repeat(256)))
    }
}
