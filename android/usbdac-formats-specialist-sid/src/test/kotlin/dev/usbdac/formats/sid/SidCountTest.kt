package dev.usbdac.formats.sid
import org.junit.Assert.*
import org.junit.Test
class SidCountTest { @Test fun frameUnit(){assertEquals(192000L,SidPlan().intervalFrames*2);assertEquals(384000L,SidPlan().intervalFrames*4)} }
