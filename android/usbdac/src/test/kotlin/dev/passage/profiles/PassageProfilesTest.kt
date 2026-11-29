package dev.passage.profiles

import dev.usbdac.BitPerfectState
import dev.usbdac.PcmOutput
import dev.usbdac.StreamEncoding
import dev.usbdac.WriteFormat
import java.nio.ByteBuffer
import kotlin.math.pow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PassageProfilesTest {
    private lateinit var previous: ProfilesBackend
    private lateinit var fake: FakeBackend

    @Before
    fun installFake() {
        previous = PassageProfiles.backend
        fake = FakeBackend()
        PassageProfiles.backend = fake
    }

    @After
    fun restore() {
        PassageProfiles.backend = previous
    }

    @Test
    fun searchAndCorrectionAreParsed() {
        val results = PassageProfiles.search("hd650")
        assertEquals(1, results.size)
        assertEquals("Sennheiser HD 650", results[0].name)
        assertEquals(CorrectionKind.OVER_EAR, results[0].kind)
        assertEquals(48_000, results[0].designRateHz)

        val correction = PassageProfiles.correction("oratory1990/over-ear/Sennheiser HD 650")
        assertNotNull(correction)
        assertEquals(10, correction!!.summary.filterCount)
    }

    @Test
    fun templateAndDocumentRoundTrip() {
        assertFalse(PassageProfiles.defaultProfile().enabled)

        val profile = PassageProfiles.profileFromJson(
            """
            {
              "schema": "usbdac.profiles/v1",
              "id": "mine",
              "name": "My HD 650",
              "enabled": true,
              "stages": [{
                "type": "headphoneCorrection",
                "profile": "oratory1990/over-ear/Sennheiser HD 650",
                "bassBoostDb": 3.0,
                "trebleBoostDb": -1.5,
                "maxGainDb": 6.0
              }]
            }
            """.trimIndent(),
        )
        assertTrue(profile.enabled)
        assertEquals("mine", profile.id)
        assertEquals("My HD 650", profile.name)
        assertEquals(3.0f, profile.headphoneCorrection!!.bassBoostDb)
        assertEquals(6.0f, profile.headphoneCorrection!!.maxGainDb!!)
        val json = PassageProfiles.profileToJson(profile)
        assertTrue(json.contains("\"bassBoostDb\""))
        assertTrue(json.contains("\"maxGainDb\""))
    }

    @Test
    fun outputAppliesTheProcessorAndKeepsTheTransportVerdict() {
        val format = WriteFormat(48_000, 2, 2, 16, 48_000, StreamEncoding.PCM)
        val profile = enabledProfile()
        val target = FakeTarget()
        val output = PassageProfiles.wrap(target, format, profile)
        assertNotNull(output.processor)
        assertEquals(1, output.stages.size)
        assertTrue(output.bitPerfect.value is BitPerfectState.NotVerified)
        assertTrue(output.transportBitPerfect.value is BitPerfectState.Verified)

        val bytes = ByteBuffer.allocateDirect(16)
        bytes.put(ByteArray(16))
        bytes.flip()
        assertEquals(16, output.write(bytes))
        assertEquals(16, target.received)
    }

    @Test
    fun aDisabledProfileIsAPassThrough() {
        val format = WriteFormat(48_000, 2, 2, 16, 48_000, StreamEncoding.PCM)
        val profile = enabledProfile().withEnabled(false)
        val target = FakeTarget()
        val output = PassageProfiles.wrap(target, format, profile)
        assertNull(output.processor)
        assertTrue(output.bitPerfect.value is BitPerfectState.Verified)

        val bytes = ByteBuffer.allocateDirect(8)
        bytes.put(ByteArray(8))
        bytes.flip()
        assertEquals(8, output.write(bytes))
        assertEquals(8, target.received)
    }

    @Test
    fun writableCapacityPumpsAudioTheTargetRefusedEarlier() {
        val format = WriteFormat(48_000, 2, 2, 16, 48_000, StreamEncoding.PCM)
        val target = FakeTarget(room = 3)
        val output = PassageProfiles.wrap(target, format, enabledProfile())
        val input = ByteBuffer.allocateDirect(8)
        input.put(ByteArray(8))
        input.flip()
        assertEquals(8, output.write(input)) // all source consumed; five bytes wait
        assertEquals(3, target.received)
        assertEquals(1L, output.latencyFrames) // five pending bytes = one whole frame
        assertEquals(0, output.writableBytes) // the target still accepts only three at a time

        target.room = 100
        assertEquals(1 shl 20, output.writableBytes) // pumps the rest first
        assertEquals(8, target.received)
        val more = ByteBuffer.allocateDirect(4)
        more.put(ByteArray(4))
        more.flip()
        assertEquals(4, output.write(more))
        assertEquals(12, target.received)
    }

    @Test
    fun playerProfileSeparatesIngestionFromUnknownPhysicalAcceptance() {
        val target = FakeTarget(room = 3)
        val output = PassageProfiles.wrap(target, stereo16(), enabledProfile())
        output.enablePlayerControl()
        val input = silence(8)
        val result = output.processOwned(input)
        assertEquals(8, result.consumedBytes)
        assertNull(result.failure)
        assertEquals(2L, result.progress.ingestedFrames)
        assertNull(result.progress.physicallyAcceptedFrames)
        assertEquals(0, output.writableBytes)
        target.room = 100
        output.pumpOwned(2)
        assertEquals(8, target.received)
        output.close()
    }

    @Test
    fun playerProfileProcessesEachFrameOnceAcrossPartialWrites() {
        fake.changeSamples = true
        val target = FakeTarget(room = 4)
        val output = PassageProfiles.wrap(target, stereo16(), enabledProfile())
        output.enablePlayerControl()
        val input = silence(8)
        assertEquals(8, output.processOwned(input).consumedBytes)
        assertEquals(1, fake.processCalls)
        assertEquals(4, target.received)
        output.pumpOwned(2)
        assertEquals(1, fake.processCalls)
        assertEquals(List(8) { 1.toByte() }, target.bytes)
        output.close()
    }

    @Test
    fun disabledPlayerProfilePreservesBytes() {
        fake.changeSamples = true
        val target = FakeTarget()
        val output = PassageProfiles.wrap(target, stereo16(), enabledProfile().withEnabled(false))
        output.enablePlayerControl()
        val bytes = ByteBuffer.allocateDirect(8).apply { put(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)); flip() }
        assertEquals(8, output.processOwned(bytes).consumedBytes)
        assertEquals((1..8).map { it.toByte() }, target.bytes)
        assertEquals(0, fake.processCalls)
        output.close()
    }

    @Test
    fun selectedAndroidOutputPumpsProfileWithoutUsbOwner() {
        fake.changeSamples = true
        val target = FakeTarget(room = 4)
        val decision = dev.usbdac.OutputDecision(dev.usbdac.OutputKind.ANDROID_STANDARD, dev.usbdac.Guarantee.NONE,
            "test", null, null, null, null, emptyList())
        val selected = dev.usbdac.SelectedOutput(target, decision, stereo16(), null, null, null, {}, {})
        val token = Any()
        selected.reserveForPlayer(token)
        selected.installPlayerPcmProfile(token, PlayerPcmProfileBinding(enabledProfile()))
        assertEquals(8, selected.write(silence(8)))
        assertEquals(4, target.received)
        assertEquals(1, selected.playerProfileProgress()?.pendingFrames)
        selected.pumpPlayerPcm(2)
        assertEquals(List(8) { 1.toByte() }, target.bytes)
        assertEquals(1, fake.processCalls)
        selected.close()
    }

    @Test
    fun disabledSelectedProfileLeavesOutputTransparent() {
        val target = FakeTarget()
        val decision = dev.usbdac.OutputDecision(dev.usbdac.OutputKind.ANDROID_STANDARD, dev.usbdac.Guarantee.NONE,
            "test", null, null, null, null, emptyList())
        val selected = dev.usbdac.SelectedOutput(target, decision, stereo16(), null, null, null, {}, {})
        val token = Any()
        selected.reserveForPlayer(token)
        selected.installPlayerPcmProfile(token, PlayerPcmProfileBinding(enabledProfile().withEnabled(false)))
        assertFalse(selected.hasPlayerPcmProfile())
        assertEquals(8, selected.write(silence(8)))
        assertEquals(0, fake.processCalls)
        selected.close()
    }

    @Test
    fun drainWaitsForPendingAudioBeforeDrainingTheTarget() {
        val format = WriteFormat(48_000, 2, 2, 16, 48_000, StreamEncoding.PCM)
        val target = FakeTarget(room = 3)
        val output = PassageProfiles.wrap(target, format, enabledProfile())
        val input = ByteBuffer.allocateDirect(8)
        input.put(ByteArray(8))
        input.flip()
        assertEquals(8, output.write(input)) // all source consumed; five bytes wait
        target.room = 0
        output.drain()
        assertEquals(0, target.drainCalls) // do not drain with audio still pending
        assertFalse(output.isDrained)

        target.room = 100
        assertTrue(output.isDrained)
        assertEquals(1, target.drainCalls)
        assertEquals(8, target.received)
    }

    @Test
    fun processorDefaultsToTheBuffersCurrentPosition() {
        val format = WriteFormat(48_000, 2, 2, 16, 48_000, StreamEncoding.PCM)
        val processor = PassageProfiles.processor(format, enabledProfile())
        try {
            val buffer = ByteBuffer.allocateDirect(8)
            buffer.put(ByteArray(8))
            buffer.position(4)
            assertEquals(4, processor.process(buffer))
            assertEquals(4, fake.lastOffset)
            assertEquals(4, fake.lastCount)
        } finally {
            processor.close()
        }
    }

    @Test
    fun curveIsParsed() {
        val curve = PassageProfiles.curve(enabledProfile(), points = 8)
        assertEquals(8, curve.frequenciesHz.size)
        assertEquals(8, curve.magnitudeDb.size)
        assertEquals(8, curve.outputDb.size)
        assertEquals(-6.0f, curve.effectivePreampDb)
    }

    @Test
    fun dsdAndDopAreRefusedBeforeNative() {
        val format = WriteFormat(176_400, 2, 3, 24, 176_400, StreamEncoding.DOP)
        val error = runCatching { PassageProfiles.formatJson(format) }.exceptionOrNull()
        assertTrue(error is ProfileException)
        assertEquals(ProfileErrorCode.UNSUPPORTED_FORMAT, (error as ProfileException).code)
    }

    @Test
    fun anEqualizerApoImportBecomesAStoredStage() {
        val text = "Preamp: -6.2 dB\nFilter 1: ON LS 6dB Fc 100 Hz Gain 5 dB\n"
        val eq = PassageProfiles.importEqualizerApo(text, "HD 650")
        assertEquals(text, fake.importedText)
        assertEquals("HD 650", eq.name)
        assertEquals(-6.2, eq.preampDb, 0.0)
        assertEquals(3, eq.bands.size)
        assertEquals(BandType.LOW_SHELF, eq.bands[0].type)
        assertEquals(0.5, eq.bands[0].slope!!, 0.0)
        assertTrue(eq.bands[0].cornerFrequency)
        assertFalse(eq.bands[1].enabled)
        assertNull(eq.bands[2].gainDb)

        val profile = PassageProfiles.defaultProfile().withEnabled(true).withParametricEq(eq)
        assertEquals(listOf("parametric_eq"), profile.stageKinds)
        val json = profile.toJson()
        assertTrue(json.contains("\"parametricEq\""))
        val again = PassageProfiles.profileFromJson(json)
        assertEquals(eq, again.parametricEq)
    }

    @Test
    fun aStoredBandNeedsExactlyOneWidth() {
        val eq = ParametricEq(listOf(ParametricBand(BandType.PEAKING, 1_000.0, gainDb = 2.0, q = 1.0, slope = 0.5)))
        val error = runCatching {
            PassageProfiles.defaultProfile().withEnabled(true).withParametricEq(eq).toJson().let(PassageProfiles::profileFromJson)
        }.exceptionOrNull()
        assertTrue(error is ProfileException)
        assertEquals(ProfileErrorCode.INVALID_PROFILE, (error as ProfileException).code)
        val noGain = ParametricEq(listOf(ParametricBand(BandType.LOW_PASS, 1_000.0, gainDb = 3.0, q = 0.7)))
        assertTrue(runCatching { PassageProfiles.processor(stereo16(), PassageProfiles.defaultProfile().withEnabled(true).withParametricEq(noGain)) }.exceptionOrNull() is ProfileException)
    }

    @Test
    fun aProfileUpdateCrossfadesAtTheNextWrite() {
        val target = FakeTarget()
        val output = PassageProfiles.wrap(target, stereo16(), enabledProfile())
        val eq = PassageProfiles.importEqualizerApo("Filter: ON PK Fc 1000 Hz Gain 2 dB Q 1\n", "Warm")
        val updated = PassageProfiles.defaultProfile().withEnabled(true).withParametricEq(eq)
        output.updateProfile(updated)
        assertTrue(output.isCrossfading)
        assertTrue(fake.crossfades.isEmpty()) // nothing happens off the writer thread
        assertEquals(enabledProfile().stageKinds, output.profile.stageKinds)

        output.write(silence(8))
        assertEquals(listOf(Triple(7L, 8L, -1)), fake.crossfades)
        assertEquals(listOf("parametric_eq"), output.profile.stageKinds)
        val verdict = output.bitPerfect.value as BitPerfectState.NotVerified
        assertTrue(verdict.toString(), verdict.toString().contains("Warm"))
        output.close()
        assertEquals(listOf(7L), fake.closes) // 8 belongs to 7 after the hand-over
    }

    @Test
    fun updatesBeforeAWriteReplaceEachOther() {
        val output = PassageProfiles.wrap(FakeTarget(), stereo16(), enabledProfile())
        output.updateProfile(enabledProfile())
        output.updateProfile(enabledProfile())
        assertEquals(listOf(8L), fake.closes) // the first update never played
        output.write(silence(8))
        assertEquals(listOf(Triple(7L, 9L, -1)), fake.crossfades)
    }

    @Test
    fun closingReleasesAWaitingUpdate() {
        val output = PassageProfiles.wrap(FakeTarget(), stereo16(), enabledProfile())
        output.updateProfile(enabledProfile())
        output.close()
        assertTrue(fake.closes.containsAll(listOf(7L, 8L)))
        assertTrue(fake.crossfades.isEmpty())
    }

    @Test
    fun aDisabledOutputCannotBeUpdated() {
        val output = PassageProfiles.wrap(FakeTarget(), stereo16(), enabledProfile().withEnabled(false))
        val error = runCatching { output.updateProfile(enabledProfile()) }.exceptionOrNull()
        assertTrue(error is dev.usbdac.DacException)
    }

    private fun stereo16(): WriteFormat = WriteFormat(48_000, 2, 2, 16, 48_000, StreamEncoding.PCM)

    private fun silence(bytes: Int): ByteBuffer =
        ByteBuffer.allocateDirect(bytes).apply {
            put(ByteArray(bytes))
            flip()
        }

    private fun enabledProfile(): PassageProfile = PassageProfiles.profileFromJson(
        """
        {
          "schema": "usbdac.profiles/v1",
          "enabled": true,
          "stages": [{
            "type": "headphoneCorrection",
            "profile": "oratory1990/over-ear/Sennheiser HD 650"
          }]
        }
        """.trimIndent(),
    )
}

private class FakeBackend : ProfilesBackend {
    var lastOffset: Int = -1
    var lastCount: Int = -1
    var changeSamples = false
    var processCalls = 0

    override fun catalogVersion(): String = "test-1"
    override fun catalogCount(): Int = 1

    override fun search(query: String, limit: Int): String = summaryArray()
    override fun browse(offset: Int, limit: Int): String = summaryArray()
    override fun correction(id: String): String? = summary()

    override fun profileTemplate(): String =
        """{"schema":"usbdac.profiles/v1","enabled":false,"stages":[]}"""

    override fun profileParse(json: String): String = json

    override fun curve(profileJson: String, sampleRate: Int, points: Int): String = curveJson(points)

    var nextHandle: Long = 7L
    val crossfades = mutableListOf<Triple<Long, Long, Int>>()
    val closes = mutableListOf<Long>()
    var importedText: String? = null

    override fun processorCreate(formatJson: String, profileJson: String): Long = nextHandle++
    override fun processorProcess(handle: Long, buffer: ByteBuffer, offset: Int, count: Int): Int {
        lastOffset = offset
        lastCount = count
        processCalls++
        if (changeSamples) repeat(count) { buffer.put(offset + it, (buffer.get(offset + it) + 1).toByte()) }
        return count
    }
    override fun processorReset(handle: Long): Unit = Unit
    override fun processorStats(handle: Long): String = statsJson()
    override fun processorCurve(handle: Long, points: Int): String = curveJson(points)
    override fun processorClose(handle: Long) {
        closes += handle
    }
    override fun importEqualizerApo(text: String, name: String?): String {
        importedText = text
        return """{"type":"parametricEq","name":"$name","source":"Equalizer APO","preampDb":-6.2,"bands":[""" +
            """{"type":"lowShelf","enabled":true,"frequencyHz":100.0,"gainDb":5.0,"slope":0.5,"cornerFrequency":true},""" +
            """{"type":"peaking","enabled":false,"frequencyHz":240.0,"gainDb":-2.1,"q":1.41},""" +
            """{"type":"lowPass","enabled":true,"frequencyHz":18000.0,"q":0.7071067811865476}]}"""
    }
    override fun processorCrossfade(handle: Long, next: Long, fadeFrames: Int) {
        crossfades += Triple(handle, next, fadeFrames)
    }

    private fun summaryArray(): String = "[${summary()}]"

    private fun summary(): String =
        """{"id":"oratory1990/over-ear/Sennheiser HD 650","name":"Sennheiser HD 650","source":"oratory1990","rig":"over-ear","kind":"over_ear","preampDb":-6.1,"filterCount":10,"designRateHz":48000,"peakGainDb":6.1}"""

    private fun curveJson(points: Int): String {
        val frequencies = (0 until points).joinToString(",") { (20.0 * 1000.0.pow(it.toDouble() / (points - 1))).toString() }
        val zeros = List(points) { "0.0" }.joinToString(",")
        return """{"frequencies":[$frequencies],"magnitudeDb":[$zeros],"outputDb":[$zeros],"effectivePreampDb":-6.0,"peakGainDb":6.0}"""
    }

    private fun statsJson(): String =
        """{"effectivePreampDb":-6.0,"peakGainDb":6.0,"bassBoostDb":0.0,"trebleBoostDb":0.0,"requestedMaxGainDb":null,"customized":false,"clampedBands":0,"clippedSamples":0,"invalidSamples":0,"addedLatencyFrames":0,"stages":[{"kind":"headphone_correction","profileId":"oratory1990/over-ear/Sennheiser HD 650","name":"Sennheiser HD 650","label":"Headphone correction · Sennheiser HD 650","customized":false}]}"""
}

private class FakeTarget(var room: Int = Int.MAX_VALUE) : PcmOutput {
    var received: Int = 0
    val bytes = mutableListOf<Byte>()
    var drainCalls: Int = 0
    var drained: Boolean = true
    private var closed = false
    override val bitPerfect: StateFlow<BitPerfectState> = MutableStateFlow<BitPerfectState>(BitPerfectState.Verified)

    override fun write(buffer: ByteBuffer): Int {
        if (closed || room <= 0) return 0
        val count = minOf(buffer.remaining(), room)
        val copy = buffer.duplicate()
        repeat(count) { bytes.add(copy.get()) }
        buffer.position(buffer.position() + count)
        received += count
        return count
    }

    override val writableBytes: Int get() = 1 shl 20
    override fun play(): Unit = Unit
    override fun pause(): Unit = Unit
    override fun flush(): Unit = Unit
    override fun drain(): Unit { drainCalls++ }
    override val isDrained: Boolean get() = drained
    override val playedFrames: Long get() = 0
    override val latencyFrames: Long get() = 0

    override fun close() {
        closed = true
    }
}
