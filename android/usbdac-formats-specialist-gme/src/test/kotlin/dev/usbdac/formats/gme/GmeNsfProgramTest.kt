package dev.usbdac.formats.gme

import org.junit.Assert.*
import org.junit.Test

class GmeNsfProgramTest {
    @Test fun tableCopiesHeaderAndRetainsExplicitSourceDefault() {
        val raw=ByteArray(96){it.toByte()};val auth=mutableListOf("title","author")
        val table=GmeProgramTable(GmeSourceProfile.NSF1_NTSC_APU,2,2,1,"map",raw,auth)
        raw[0]=99;auth.clear();val snapshot=table.rawNsfHeaderFields;snapshot[1]=99
        assertEquals(0,table.rawNsfHeaderFields[0].toInt());assertEquals(1,table.rawNsfHeaderFields[1].toInt())
        assertEquals(1,table.defaultPhysical);assertEquals(listOf("title","author"),table.sourceAuth)
        assertTrue(runCatching { (table.sourceAuth as MutableList<String>).clear() }.isFailure)
    }
}
