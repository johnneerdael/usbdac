package dev.usbdac.formats.sid
public class SidException(message:String,cause:Throwable?=null):IllegalStateException(message,cause)
/** Experimental PSIDv2 PAL/8580 VBI single-chip structural profile; ROM independence is not established by admission. */
public data class SidPlan(val intervalFrames:Long=96000,val callerAttestsRomIndependent:Boolean=false) { init { require(intervalFrames>0) } }
public data class SidInfo(val songs:Int,val selectedSong:Int,val installedSids:Int,val frame:Long,val generated:Long,val discarded:Long,val cycles:Long,val interval:Long,val epoch:Long,val sourceSha256:String,val sourceToken:String,val sourceOffset:Long,val sourceLength:Long)
