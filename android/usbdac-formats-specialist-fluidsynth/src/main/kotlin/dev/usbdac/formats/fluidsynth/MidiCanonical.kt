package dev.usbdac.formats.fluidsynth

import dev.usbdac.formats.essential.NativeBackendFailure
import java.io.ByteArrayOutputStream

/** Bounded container/track normalization; native smf0 remains the sole timing scheduler. */
internal object MidiCanonical {
    data class Score(val bytes:ByteArray,val format:Int,val tracks:Int,val programs:Int,val selected:Int,val container:String,
                     val metadata:List<FluidSynthMetaEvent>)
    private data class Event(val tick:Long,val track:Int,val order:Int,val bytes:ByteArray)
    private fun fail(reason:String):Nothing=throw NativeBackendFailure(reason,false)
    fun convert(input:ByteArray,program:Int):Score {
        fun u8(b:ByteArray,p:Int):Int { if(p !in b.indices)fail("invalid_midi");return b[p].toInt() and 255 }
        fun u16(b:ByteArray,p:Int)=u8(b,p)*256+u8(b,p+1)
        fun u32be(b:ByteArray,p:Int)=((u16(b,p).toLong() shl 16) or u16(b,p+2).toLong())
        fun u32le(b:ByteArray,p:Int)=(0..3).fold(0L){v,i->v or (u8(b,p+i).toLong() shl (8*i))}
        fun tag(b:ByteArray,p:Int,s:String)=p>=0 && p<=b.size-s.length && s.indices.all{b[p+it]==s[it].code.toByte()}
        var source=input;var container="SMF"
        if(tag(input,0,"RIFF") && tag(input,8,"RMID")) {
            if(input.size<12 || u32le(input,4)+8 != input.size.toLong())fail("invalid_midi")
            var at=12;var found:ByteArray?=null;var chunks=0
            while(at<input.size){if(++chunks>1024 || at>input.size-8)fail("invalid_midi")
                val n=u32le(input,at+4);val start=at+8;if(n>input.size-start)fail("invalid_midi")
                if(tag(input,at,"data")){if(found!=null)fail("invalid_midi");found=input.copyOfRange(start,start+n.toInt())}
                val next=start.toLong()+n+(n and 1);if(next>input.size)fail("invalid_midi");at=next.toInt()
            }
            source=found?:fail("invalid_midi");container="RMID"
        }
        if(source.size !in 22..1048576 || !tag(source,0,"MThd") || u32be(source,4)!=6L)fail("invalid_midi")
        val format=u16(source,8);val count=u16(source,10);val ppqn=u16(source,12)
        if(format !in 0..2 || count !in 1..1024 || format==0 && count!=1 || ppqn==0 || (ppqn and 0x8000)!=0)fail("profile_unqualified")
        val selected=if(format==2)program else 0
        if(program<0 || format!=2 && program!=0 || selected>=count)fail("invalid_subsong")
        val events=ArrayList<Event>();val metadata=ArrayList<FluidSynthMetaEvent>();var finalTick=0L;var pos=14;var totalEvents=0
        repeat(count){track->
            if(!tag(source,pos,"MTrk") || pos>source.size-8)fail("invalid_midi")
            val len=u32be(source,pos+4);pos+=8;if(len>source.size-pos)fail("invalid_midi")
            val end=pos+len.toInt();var tick=0L;var running=0;var order=0;var ended=false
            fun vlq():Int { var value=0;repeat(4){if(pos>=end)fail("invalid_midi");val b=u8(source,pos++);value=(value shl 7) or (b and 127);if((b and 128)==0)return value};fail("invalid_midi") }
            while(pos<end){if(++totalEvents>8192)fail("resource_limit");tick=Math.addExact(tick,vlq().toLong());if(pos>=end)fail("invalid_midi")
                var status=u8(source,pos)
                if((status and 0x80)!=0){pos++;running=if(status<0xf0)status else 0}
                else {if(running==0)fail("invalid_midi");status=running}
                val keep=format!=2 || track==selected
                if(status==0xff){if(pos>=end)fail("invalid_midi");val type=u8(source,pos++);val n=vlq();if(n>end-pos)fail("invalid_midi")
                    metadata.add(FluidSynthMetaEvent(track,tick,type,source.copyOfRange(pos,pos+n)))
                    if(type==0x2f){if(n!=0 || pos!=end)fail("invalid_midi");ended=true;if(keep)finalTick=maxOf(finalTick,tick);break}
                    val fixedLength=when(type) { 0x00 -> 2; 0x20,0x21 -> 1; 0x51 -> 3; 0x54 -> 5; 0x58 -> 4; 0x59 -> 2; else -> null }
                    if(fixedLength!=null && n!=fixedLength)fail("invalid_midi")
                    if(keep && type in setOf(0x20,0x21))fail(if(type==0x20)"midi_channel_routing_unqualified" else "midi_port_unqualified")
                    // Sequence numbers, text, SMPTE offset, time/key signatures
                    // are retained above; only tempo affects this relative-time scheduler.
                    // SMPTE offset is metadata here; absolute external synchronization is not offered.
                    if(keep && type==0x7f)fail("midi_sequencer_specific_unqualified")
                    if(keep && type !in (0x00..0x07) && type !in setOf(0x51,0x54,0x58,0x59))fail("midi_meta_unqualified")
                    if(keep && type==0x51){val payload=ByteArrayOutputStream();payload.write(0xff);payload.write(type);writeVlq(payload,n);payload.write(source,pos,n);events.add(Event(tick,track,order++,payload.toByteArray()))};pos+=n
                } else if(status==0xf0 || status==0xf7) {
                    val n=vlq();if(n>end-pos)fail("invalid_midi")
                    if(keep)fail("midi_system_message_unqualified")
                    pos+=n // unselected SMF2 pattern: frame it but do not apply its render policy
                } else if(status>=0xf0) fail("invalid_midi")
                else {val kind=status and 0xf0;val countData=if(kind==0xc0||kind==0xd0)1 else 2
                    if(kind !in 0x80..0xe0 || pos+countData>end)fail("invalid_midi")
                    val event=ByteArray(countData+1);event[0]=status.toByte()
                    repeat(countData){i->val value=u8(source,pos++);if(value>=128)fail("invalid_midi");event[i+1]=value.toByte()}
                    if(keep)events.add(Event(tick,track,order++,event))
                }
            }
            if(!ended)fail("invalid_midi");pos=end
        }
        if(pos!=source.size)fail("invalid_midi")
        events.sortWith(compareBy<Event>({it.tick},{it.track},{it.order}))
        val track=ByteArrayOutputStream();var previous=0L
        for(event in events){val delta=event.tick-previous;if(delta !in 0..0x0fffffffL)fail("resource_limit");writeVlq(track,delta.toInt());track.write(event.bytes);previous=event.tick}
        val tail=finalTick-previous;if(tail !in 0..0x0fffffffL)fail("resource_limit");writeVlq(track,tail.toInt());track.write(byteArrayOf(0xff.toByte(),0x2f,0))
        val payload=track.toByteArray();if(payload.size>1048576-22)fail("resource_limit")
        val out=ByteArrayOutputStream();out.write("MThd".toByteArray());writeBe32(out,6);writeBe16(out,0);writeBe16(out,1);writeBe16(out,ppqn)
        out.write("MTrk".toByteArray());writeBe32(out,payload.size);out.write(payload)
        return Score(out.toByteArray(),format,count,if(format==2)count else 1,selected,container,metadata.toList())
    }
    private fun writeBe16(out:ByteArrayOutputStream,v:Int){out.write(v ushr 8);out.write(v)}
    private fun writeBe32(out:ByteArrayOutputStream,v:Int){writeBe16(out,v ushr 16);writeBe16(out,v)}
    private fun writeVlq(out:ByteArrayOutputStream,value:Int){var v=value;val b=IntArray(4);var n=0;b[n++]=v and 127;v=v ushr 7;while(v>0){b[n++]=(v and 127) or 128;v=v ushr 7};for(i in n-1 downTo 0)out.write(b[i])}
}
