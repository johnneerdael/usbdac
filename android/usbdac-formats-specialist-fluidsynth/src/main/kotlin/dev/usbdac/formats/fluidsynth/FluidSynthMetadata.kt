package dev.usbdac.formats.fluidsynth

/** Original MIDI meta payload retained independently of the rendered scheduler. */
public class FluidSynthMetaEvent internal constructor(public val track:Int,public val tick:Long,public val type:Int,payload:ByteArray) {
    private val owned=payload.copyOf()
    public fun payload():ByteArray=owned.copyOf()
}
public data class FluidSynthScoreMetadata(val format:Int,val tracks:Int,val programs:Int,val selectedProgram:Int,
                                          val container:String,val events:List<FluidSynthMetaEvent>)
public object FluidSynthMetadata {
    /** Inspect a bounded caller-provided score without constructing a synth or opening a SoundFont. */
    public fun inspect(bytes:ByteArray,pattern:Int=0):FluidSynthScoreMetadata {
        require(bytes.size<=1048576)
        val score=MidiCanonical.convert(bytes.copyOf(),pattern)
        return FluidSynthScoreMetadata(score.format,score.tracks,score.programs,score.selected,score.container,
            java.util.Collections.unmodifiableList(score.metadata.toList()))
    }
}
