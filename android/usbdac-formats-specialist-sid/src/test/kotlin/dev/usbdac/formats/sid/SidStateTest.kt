package dev.usbdac.formats.sid
import org.junit.Assert.*
import org.junit.Test
class SidStateTest { @Test fun intervalIsExplicit(){assertNotEquals(SidPlan(48000),SidPlan(96000))} }
