package dev.usbdac.player

/** Conservative public playback-head accounting. Uncertain reset/regression never becomes a drain. */
internal class IecCarrierClock(private val rate: Int) {
    init { require(rate>0) }
    private var accepted=0L
    private var previous=0L
    private var wraps=0L
    private var played=0L
    private var waitingForZero=true
    var reliable=true; private set
    fun acceptedBytes(bytes: Long) {
        require(bytes>=0 && bytes%4L==0L && accepted<=Long.MAX_VALUE-bytes/4)
        accepted+=bytes/4
    }
    fun observe(rawHead: Long): Long {
        val raw=rawHead and 0xffffffffL
        if(waitingForZero) { if(raw!=0L) return played; waitingForZero=false; previous=0 }
        if(!reliable) return played
        if(raw<previous) {
            if(previous>=0xf0000000L && raw<=0x0fffffffL && wraps<Long.MAX_VALUE/(1L shl 32)) wraps++
            else { reliable=false; return played }
        }
        val candidate=wraps*(1L shl 32)+raw
        if(candidate<played || candidate>accepted) { reliable=false; return played }
        previous=raw; played=candidate; return played
    }
    fun reset() { accepted=0; previous=0; wraps=0; played=0; waitingForZero=true; reliable=true }
    fun positionUs(): Long {
        val seconds=played/rate
        if(seconds>Long.MAX_VALUE/1_000_000L) return Long.MAX_VALUE
        val base=seconds*1_000_000L
        val fraction=(played%rate)*1_000_000L/rate
        return if(base>Long.MAX_VALUE-fraction) Long.MAX_VALUE else base+fraction
    }
    fun playedFrames()=played
    fun acceptedFrames()=accepted
}
