package dev.usbdac.formats.fluidsynth

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FluidSynthScheduleTest {
    @Test fun originalAnalyticalEventsPreserveRationalScheduleAndOrder() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val manifest = JSONObject(assets.open("fluid-accepted/manifest.json").bufferedReader().use { it.readText() })
        val cases = manifest.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val data = assets.open("fluid-accepted/${case.getString("name")}.mid").use { it.readBytes() }
            val actual = FluidSynthProbe.parse(data)
            assertNotNull(actual)
            val parsed = actual!!
            val events = case.getJSONArray("events")
            assertEquals(events.length() * 6, parsed.size)
            for (eventIndex in 0 until events.length()) {
                val expected = events.getJSONObject(eventIndex)
                val numerator = expected.getLong("numerator")
                val denominator = expected.getLong("denominator")
                val desired = numerator / denominator + if (numerator % denominator == 0L) 0 else 1
                val effective = ((desired + 63) / 64) * 64
                val decoded = expected.getJSONArray("decoded")
                val packed = decoded.getInt(0) or (decoded.getInt(1) shl 8) or
                    (if (decoded.length() > 2) decoded.getInt(2) shl 16 else 0)
                val offset = eventIndex * 6
                assertEquals(expected.getLong("tick"), parsed[offset])
                assertEquals(numerator, parsed[offset + 1])
                assertEquals(denominator, parsed[offset + 2])
                assertEquals(desired, parsed[offset + 3])
                assertEquals(effective, parsed[offset + 4])
                assertEquals(packed.toLong(), parsed[offset + 5])
            }
        }
    }
}
