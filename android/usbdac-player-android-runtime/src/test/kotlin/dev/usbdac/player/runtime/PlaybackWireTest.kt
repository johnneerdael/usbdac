package dev.usbdac.player.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class PlaybackWireTest {
    @Test fun createRequiresExplicitOutputMode() {
        val command = ByteBuffer.allocate(10).put(PlaybackWireIds.CREATE.toByte()).putLong(1).put(1).array()
        assertEquals(1L, PlaybackWire.decode(command).value)
        assertThrows(IllegalArgumentException::class.java) { PlaybackWire.decode(command.copyOf(9)) }
    }
    @Test fun selectedCreationCannotUseLegacyReservation() {
        org.junit.Assert.assertTrue(PlaybackWire.allowsCreate(PlaybackWireIds.CREATE, 0))
        org.junit.Assert.assertFalse(PlaybackWire.allowsCreate(PlaybackWireIds.CREATE_SELECTED, 0))
        org.junit.Assert.assertTrue(PlaybackWire.allowsCreate(PlaybackWireIds.CREATE_SELECTED, 1))
        org.junit.Assert.assertFalse(PlaybackWire.allowsCreate(PlaybackWireIds.CREATE, 1))
    }
    @Test fun selectedPolicyFlagsAreBoundedAndDistinctFromLegacyCreate() {
        for (flags in 0..7) {
            val command = ByteBuffer.allocate(10).put(PlaybackWireIds.CREATE_SELECTED.toByte()).putLong(1).put(flags.toByte()).array()
            assertEquals(flags.toLong(), PlaybackWire.decode(command).value)
        }
        val invalid = ByteBuffer.allocate(10).put(PlaybackWireIds.CREATE_SELECTED.toByte()).putLong(1).put(8).array()
        assertThrows(IllegalArgumentException::class.java) { PlaybackWire.decode(invalid) }
    }
    @Test fun uriRejectsTrailingBytesAndInvalidUtf8() {
        val trailing = ByteBuffer.allocate(15).put(PlaybackWireIds.SET_URI.toByte()).putLong(2).putInt(1).put(65).put(66).array()
        assertThrows(IllegalArgumentException::class.java) { PlaybackWire.decode(trailing) }
        val invalid = ByteBuffer.allocate(14).put(PlaybackWireIds.SET_URI.toByte()).putLong(3).putInt(1).put(0xff.toByte()).array()
        assertThrows(Exception::class.java) { PlaybackWire.decode(invalid) }
    }
    @Test fun terminalReceiptKeepsSequenceAndOutcome() {
        val b = ByteBuffer.wrap(PlaybackWire.receipt(21, PlaybackWireIds.UNRESOLVED))
        assertEquals(21L, b.long)
        assertEquals(PlaybackWireIds.UNRESOLVED, b.int)
    }
}
