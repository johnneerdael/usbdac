package dev.usbdac.validator

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Validator-only provenance and rendered references; never consulted by production admission. */
internal object OpenMptCorpus {
    const val SOURCE_MANIFEST = "76dba34ccc12cf5dc070920fc198eb1fb5d3734131c4225c7f511bf15019e430"
    const val SETTINGS = "ff694e4327ac657061b6b8003fca7465f4e216167525d1880a158b6315844c11"
    const val REPEAT_SETTINGS = "fc63007333b0f4d74acb8c01341b7117f8eaaf98421eccd8c510492ebcf48fa1"
    data class Imported(val manifest: ByteArray, val sourceLedger: ByteArray, val ordinaryLedger: ByteArray, val cases: List<ReferenceCorpus.Case>, val negativeFiles: Map<String, File>)
    private val expected = mapOf(
        "cc0-mod-simple.mod" to "5893e382c11bfd11e0752e6a764b18fc8bb340f605c0474b77a65f67036b418c",
        "cc0-xm-simple.xm" to "3bb4d088a2d8264d8b52cdaf7660c7c6bf0e7753b519a7a048c43fc9302c75a2",
        "cc0-it-simple.it" to "6a54aac7076f2666bea16a436e1d9a878786ed7ed60959b10c685141b4430f84",
        "cc0-mod-simple.host-render.f32" to "f478853da2809f85499a4232e3b2710d3bd805170918b6958eda99693207dde1",
        "cc0-xm-simple.host-render.f32" to "4d8e3083081ea871eea0c0b99549179571a9a0a44a79e766847733e64c79ac98",
        "cc0-it-simple.host-render.f32" to "6025c0f16a144b69e3bab34496f96640325cc4f5bbe6f98bbe66541c8cbba9dc",
        "cc0-mod-plain.mod" to "dc8de8c59a3c24ca20d0d21f3e82a9b1935fee181c163688fdc5d55417ad6d9b",
        "cc0-xm-loop.xm" to "c7bf07805b53823e4d09b7c30d9f1dad971d2147671e7fdf3ac53d8ecb3b6c6b",
        "cc0-it-jump.it" to "95b1a95b68b704c8c6d875c1bae9f6f9aba00aeb52ab41f3e2e712d95c9d9ea7",
    )
    fun load(context: Context, destination: File): Imported {
        val mapping = context.assets.open("openmpt-corpus/verified-assets.json").use { ReferenceCorpus.readBounded(it, 262144) }
        val json = JSONObject(mapping.toString(Charsets.UTF_8))
        require(json.getInt("schema_version") == 1 && json.getString("source_manifest_sha256") == SOURCE_MANIFEST &&
            json.getString("settings_sha256") == SETTINGS && json.getString("reference_kind") == "same_lineage_host_render")
        val files = json.getJSONObject("files")
        fun asset(name: String, limit: Int): ByteArray {
            require(files.getString(name) == expected.getValue(name))
            return context.assets.open("openmpt-corpus/$name").use { ReferenceCorpus.readBounded(it, limit) }.also {
                require(ReferenceCorpus.sha256(it) == expected.getValue(name)) { "OpenMPT asset identity mismatch" }
            }
        }
        val sourceManifest = context.assets.open("openmpt-corpus/manifest.json").use { ReferenceCorpus.readBounded(it, 262144) }
        require(ReferenceCorpus.sha256(sourceManifest) == SOURCE_MANIFEST)
        fun windows(secondStart: Int): List<ReferenceCorpus.EnergyWindow> = listOf(
            ReferenceCorpus.EnergyWindow(2*5760, 7*5760, ReferenceCorpus.EnergyExpectation.LEFT_DOMINANT),
            ReferenceCorpus.EnergyWindow(10*5760, 15*5760, ReferenceCorpus.EnergyExpectation.SILENCE),
            ReferenceCorpus.EnergyWindow((secondStart+2)*5760, (secondStart+7)*5760, ReferenceCorpus.EnergyExpectation.RIGHT_DOMINANT),
            ReferenceCorpus.EnergyWindow((secondStart+10)*5760, 39*5760, ReferenceCorpus.EnergyExpectation.SILENCE),
            ReferenceCorpus.EnergyWindow(42*5760, 47*5760, ReferenceCorpus.EnergyExpectation.LEFT_DOMINANT),
            ReferenceCorpus.EnergyWindow(50*5760, 63*5760, ReferenceCorpus.EnergyExpectation.SILENCE))
        val cases = listOf("mod", "xm", "it").map { kind ->
            val name="cc0-$kind-simple.$kind"; val referenceName="cc0-$kind-simple.host-render.f32"
            val media=asset(name,1048576); val pcm=asset(referenceName,4*1024*1024); require(pcm.size == 368640*8)
            val file=File(destination,"openmpt-$name").also { it.writeBytes(media) }
            ReferenceCorpus.Case("openmpt-$kind",2,368640,file,ReferenceCorpus.sha256(media),ReferenceCorpus.sha256(pcm),
                sampleRate=48000, sourceValidBits=32, codec=kind.uppercase(), container=kind.uppercase(), expectedPcm=pcm,
                seekMs=250, pauseApplicable=true, channelOrderEvidence="engine_stereo_fl_fr", numericKind=ReferenceCorpus.NumericKind.IEEE_FLOAT32,
                fidelity="rendered", renderedTracker=true, referenceKind="same_lineage_host_render_plus_independent_energy", energyWindows=windows(16), trackerTitle="CC0 TRACKER CONTROL")
        }
        val ordinary = context.assets.open("openmpt-corpus/ordinary/ordinary-mod.mod").use { ReferenceCorpus.readBounded(it,1048576) }
        val ledger = context.assets.open("openmpt-corpus/ordinary/ordinary-mod-ledger.json").use { ReferenceCorpus.readBounded(it,262144) }
        val evidence=JSONObject(ledger.toString(Charsets.UTF_8))
        require(evidence.getInt("schema")==1 && evidence.getString("media_sha256")==ReferenceCorpus.sha256(ordinary) &&
            evidence.getInt("expected_nominal_frames")==368640 && evidence.getInt("frames_per_row")==5760 &&
            evidence.getString("termination")=="actual_engine_eos_required")
        verifyOrdinary(ordinary, evidence)
        val ordinaryFile=File(destination,"openmpt-ordinary.mod").also { it.writeBytes(ordinary) }
        val ordinaryCase=ReferenceCorpus.Case("openmpt-ordinary",2,368640,ordinaryFile,ReferenceCorpus.sha256(ordinary),"",
            sampleRate=48000,sourceValidBits=32,codec="MOD",container="MOD",expectedPcm=null,seekMs=250,pauseApplicable=true,
            channelOrderEvidence="engine_stereo_fl_fr",numericKind=ReferenceCorpus.NumericKind.IEEE_FLOAT32,fidelity="rendered",
            renderedTracker=true,referenceKind="independent_energy_and_exact_handoff",energyWindows=windows(20),trackerTitle="ID3 ordinary CC0")
        val base = cases.single { it.id == "openmpt-mod" }
        val repeatedWindows = windows(16) + windows(16).map { it.copy(startFrame = it.startFrame + 368640, endFrame = it.endFrame + 368640) }
        val repeated = base.copy(id = "openmpt-mod-repeat", frames = 737280, referenceSha256 = "", expectedPcm = null,
            referenceKind = "independent_energy_and_exact_handoff", energyWindows = repeatedWindows, trackerRepeatCount = 1, trackerSettingsIdentity = REPEAT_SETTINGS)
        val negatives = listOf("cc0-mod-plain.mod", "cc0-xm-loop.xm", "cc0-it-jump.it").associateWith { name ->
            File(destination, "openmpt-negative-$name").also { it.writeBytes(asset(name,1048576)) }
        }
        return Imported(mapping,sourceManifest,ledger,cases+ordinaryCase+repeated,negatives)
    }

    /** Independent Validator-side check of the authored bytes and fixed event ledger. */
    internal fun verifyOrdinary(bytes: ByteArray, ledger: JSONObject) {
        require(bytes.size == 2172 && String(bytes,0,3,Charsets.US_ASCII)=="ID3" &&
            String(bytes,1080,4,Charsets.US_ASCII)=="M.K." && (bytes[950].toInt() and 255)==1 && bytes[952]==0.toByte())
        fun u8(at:Int)=bytes[at].toInt() and 255
        fun be16(at:Int)=(u8(at) shl 8) or u8(at+1)
        for (i in 0 until 31) {
            val h=20+i*30
            if (i<2) require(be16(h+22)==16 && u8(h+24)==0 && u8(h+25)==48 && be16(h+26)==0 && be16(h+28)==16)
            else require(be16(h+22)==0 && be16(h+26)==0 && be16(h+28)==0)
        }
        val first=ByteArray(32) { i -> when(i/8) { 0 -> 12; 1 -> 36; 2 -> 244; else -> 220 }.toByte() }
        val second=ByteArray(32) { i -> ((i%8+1)*8).toByte() }
        require(bytes.copyOfRange(2108,2140).contentEquals(first) && bytes.copyOfRange(2140,2172).contentEquals(second))
        val expected=mapOf(0 to Triple(0,1,381), 8 to Triple(0,0,0), 20 to Triple(1,2,339),
            28 to Triple(1,0,0), 40 to Triple(0,1,381), 48 to Triple(0,0,0))
        for (row in 0 until 64) for (channel in 0 until 4) {
            val at=1084+(row*4+channel)*4; val a=u8(at); val b=u8(at+1); val c=u8(at+2); val d=u8(at+3)
            val event=expected[row]?.takeIf { it.first==channel }
            if (event==null) require(a==0 && b==0 && c==0 && d==0)
            else if (event.second==0) require(a==0 && b==0 && c==12 && d==0)
            else require(((a and 0xf0) or (c ushr 4))==event.second && (((a and 15) shl 8) or b)==event.third && (c and 15)==0 && d==0)
        }
        val events=ledger.getJSONArray("events"); require(events.length()==expected.size)
        expected.entries.sortedBy { it.key }.forEachIndexed { index, (row,event) ->
            val value=events.getJSONObject(index)
            require(value.getInt("row")==row && value.getInt("channel")==event.first && value.getInt("frame")==row*5760 &&
                value.getString("kind")== (if(event.second==0) "cut" else "note") && value.getInt("sample")==event.second && value.getInt("period")==event.third)
        }
        val hashes=ledger.getJSONArray("sample_sha256"); require(hashes.length()==2 && hashes.getString(0)==ReferenceCorpus.sha256(first) && hashes.getString(1)==ReferenceCorpus.sha256(second))
    }
}
