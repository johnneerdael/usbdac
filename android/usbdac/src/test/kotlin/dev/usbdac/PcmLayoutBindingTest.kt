package dev.usbdac

import dev.usbdac.internal.parsePcmLayout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PcmLayoutBindingTest {
    private val request = StreamRequest.pcm(44100, 2, 16)
    private val constraint = PcmChannelConstraint(listOf(CaptureChannelPosition.FRONT_LEFT, CaptureChannelPosition.FRONT_RIGHT))

    private fun envelope(): JSONObject {
        val format = JSONObject(Fixtures.FORMAT).put("format_id", 0)
            .put("channel_map", JSONArray().put(JSONObject().put("index", 0).put("label", "front_right"))
                .put(JSONObject().put("index", 1).put("label", "front_left")))
        return JSONObject().put("version", 1).put("receipt_id", 7).put("format", format)
            .put("policy", "permutation").put("positions", JSONArray(listOf("front_left", "front_right")))
            .put("wire_to_source", JSONArray(listOf(1, 0)))
    }

    @Test fun snapshotsAreCopiedAndWireOrderIsProved() {
        val mutable = mutableListOf(CaptureChannelPosition.FRONT_LEFT, CaptureChannelPosition.FRONT_RIGHT)
        val source = PcmChannelConstraint(mutable)
        mutable.clear()
        assertEquals(2, source.positions.size)
        val owner = Any()
        val receipt = parsePcmLayout(envelope().toString(), owner, request, constraint)
        assertSame(owner, receipt.owner)
        receipt.requireOwner(owner)
        assertTrue(runCatching { receipt.requireOwner(Any()) }.isFailure)
        assertEquals(listOf(1, 0), receipt.wireToSource)
        assertTrue(runCatching { (receipt.wireToSource as MutableList<Int>)[0] = 0 }.isFailure)
        assertTrue(runCatching { (receipt.format.channelMap as MutableList<CaptureChannel>).clear() }.isFailure)
    }

    @Test fun malformedMapsAndChangedGeometryAreRefused() {
        val bad = envelope().apply { getJSONObject("format").remove("channel_map") }
        assertTrue(runCatching { parsePcmLayout(bad.toString(), Any(), request, constraint) }.isFailure)
        val mismatch = envelope().apply { getJSONObject("format").put("bytes_per_frame", 8) }
        assertTrue(runCatching { parsePcmLayout(mismatch.toString(), Any(), request, constraint) }.isFailure)
        val duplicate = envelope().put("wire_to_source", JSONArray(listOf(0, 0)))
        assertTrue(runCatching { parsePcmLayout(duplicate.toString(), Any(), request, constraint) }.isFailure)
        val exact = PcmChannelConstraint(constraint.positions, PcmLayoutPolicy.EXACT_ORDER)
        val reversed = envelope().put("policy", "exact_order")
        assertTrue(runCatching { parsePcmLayout(reversed.toString(), Any(), request, exact) }.isFailure)
        val ordered = envelope().put("policy", "exact_order").put("wire_to_source", JSONArray(listOf(0, 1)))
        ordered.getJSONObject("format").put("channel_map", JSONArray()
            .put(JSONObject().put("index", 0).put("label", "front_left"))
            .put(JSONObject().put("index", 1).put("label", "front_right")))
        assertEquals(listOf(0, 1), parsePcmLayout(ordered.toString(), Any(), request, exact).wireToSource)
        assertTrue(runCatching { PcmChannelConstraint(listOf(CaptureChannelPosition.UNSPECIFIED)) }.isFailure)
        assertEquals(1, PcmChannelConstraint(listOf(CaptureChannelPosition.FRONT_CENTER)).positions.size)
        assertTrue(runCatching { PcmChannelConstraint(CaptureChannelPosition.values().take(9)) }.isFailure)
    }

    @Test fun surroundPositionsKeepSideAndBackDistinct() {
        val front = listOf(CaptureChannelPosition.FRONT_LEFT, CaptureChannelPosition.FRONT_RIGHT,
            CaptureChannelPosition.FRONT_CENTER, CaptureChannelPosition.LOW_FREQUENCY)
        val back = front + listOf(CaptureChannelPosition.BACK_LEFT, CaptureChannelPosition.BACK_RIGHT)
        val side = front + listOf(CaptureChannelPosition.SIDE_LEFT, CaptureChannelPosition.SIDE_RIGHT)
        for (positions in listOf(back, side, back + side.takeLast(2))) {
            val wire = positions.reversed()
            val format = JSONObject(Fixtures.FORMAT).put("format_id", 0).put("channels", positions.size)
                .put("bytes_per_frame", positions.size * 2)
                .put("channel_map", JSONArray(wire.mapIndexed { index, position ->
                    JSONObject().put("index", index).put("label", position.name.lowercase(java.util.Locale.ROOT))
                }))
            val payload = JSONObject().put("version", 1).put("receipt_id", 11).put("format", format)
                .put("policy", "permutation")
                .put("positions", JSONArray(positions.map { it.name.lowercase(java.util.Locale.ROOT) }))
                .put("wire_to_source", JSONArray(positions.indices.reversed().toList()))
            val receipt = parsePcmLayout(payload.toString(), Any(), StreamRequest.pcm(44100, positions.size, 16), PcmChannelConstraint(positions))
            assertEquals(wire, receipt.format.channelMap.map { it.position })
        }
    }
}
