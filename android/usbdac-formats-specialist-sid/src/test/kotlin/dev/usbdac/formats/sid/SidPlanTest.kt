package dev.usbdac.formats.sid
import org.junit.Assert.*
import org.junit.Test
class SidPlanTest { @Test fun finitePlan(){assertEquals(96000L,SidPlan().intervalFrames);assertThrows(IllegalArgumentException::class.java){SidPlan(0)}} }
