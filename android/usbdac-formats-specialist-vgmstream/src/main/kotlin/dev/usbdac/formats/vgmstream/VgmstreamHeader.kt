package dev.usbdac.formats.vgmstream

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.formats.essential.NativeBackendFailure
import dev.usbdac.formats.essential.NativeBackendRequest
import dev.usbdac.sourceio.LocalResourceReceipt

/** Immutable bounded structural evidence; no native engine is opened here. */
@OptIn(UnstableApi::class)
internal data class VgmstreamHeader(val name: String, val profile: Int, val codec: String,
    val rate: Int, val channels: Int, val frames: Long, val program: Int, val programCount: Int,
    val selectedProgram: Int, val receipt: LocalResourceReceipt)

@OptIn(UnstableApi::class)
internal object VgmstreamHeaders {
    private fun fail(reason: String): Nothing = throw NativeBackendFailure(reason, false)
    fun inspect(request: NativeBackendRequest, requestedProgram: Int): VgmstreamHeader {
        val root = request.input
        if (request.cancelled()) fail("cancelled")
        root.validateIdentity()
        val receipt = root.resourceReceipt()
        val length = root.grantedLength()
        if (receipt.grantLength != length || length !in 1L..(64L * 1024 * 1024)) fail("resource_limit")
        val data = ByteArray(minOf(length, 256).toInt()); var offset = 0
        while (offset < data.size) {
            if (request.cancelled()) fail("cancelled")
            val n = root.readAt(offset.toLong(), data, offset, data.size - offset)
            if (n <= 0 || n > data.size - offset) fail("source_io")
            offset += n
        }
        root.validateIdentity()
        if (root.resourceReceipt() != receipt) fail("source_changed")
        fun u8(p: Int): Int { if (p !in data.indices) fail("invalid_or_unsupported"); return data[p].toInt() and 255 }
        fun u16(p: Int, big: Boolean): Int = if (big) (u8(p) shl 8) or u8(p+1) else u8(p) or (u8(p+1) shl 8)
        fun u32(p: Int, big: Boolean): Long = if (big) (u16(p,true).toLong() shl 16) or u16(p+2,true).toLong() else u16(p,false).toLong() or (u16(p+2,false).toLong() shl 16)
        fun magic(p: Int, value: String): Boolean = p >= 0 && p <= data.size - value.length && value.indices.all { data[p+it] == value[it].code.toByte() }
        fun intAt(v: Long): Int { if (v < 0 || v > Int.MAX_VALUE) fail("invalid_or_unsupported"); return v.toInt() }
        fun bounded(rate: Long, channels: Int, frames: Long) {
            if (rate !in 1L..192000L || channels !in 1..2 || frames !in 1L..Int.MAX_VALUE.toLong()) fail("profile_unqualified")
        }
        if(data.size >= 4 && (0..3).all { (u8(it) and 0x7f) == intArrayOf(0x48,0x43,0x41,0)[it] }) {
            if ((0..3).any { (u8(it) and 0x80) != 0 }) fail("encrypted_not_admitted")
            fail("profile_unqualified")
        }
        if (magic(0,"RSTM")) {
            val version=u16(6,true); if (u16(4,true)!=0xfeff || version !in setOf(1,0x100) || u32(8,true)!=length) fail("invalid_or_unsupported")
            val head=intAt(if(version==1)u16(12,true).toLong() else u32(16,true))
            val relative=if(version==1)8 else 0x20
            if(head>data.size-relative) fail("invalid_or_unsupported")
            val info=head+relative
            if(info>data.size-0x2c) fail("invalid_or_unsupported")
            if (!magic(head,"HEAD") || u8(info)!=1) fail("profile_unqualified")
            val channels=u8(info+2);val rate=u16(info+4,true).toLong();val frames=u32(info+12,true);val start=u32(info+16,true)
            bounded(rate,channels,frames)
            if(start>length || frames*channels*2>length-start) fail("invalid_or_unsupported")
            if(requestedProgram!=0) fail("profile_unqualified")
            return VgmstreamHeader("main.brstm",1,"BRSTM",rate.toInt(),channels,frames,0,0,0,receipt)
        }
        if (magic(0,"CSTM") || magic(0,"FSTM")) {
            val cstm=magic(0,"CSTM");val big=when(u16(4,true)){0xfeff->true;0xfffe->false;else->fail("invalid_or_unsupported")}
            if(cstm&&big || u32(12,big)!=length) fail("profile_unqualified")
            val count=u16(0x10,big);if(count !in 1..16 || 0x14L+count*12>data.size) fail("invalid_or_unsupported")
            var info=0;var pcm=0
            repeat(count){i->val at=0x14+i*12;val id=u16(at,big);val pos=intAt(u32(at+4,big));when(id){0x4000->if(info==0)info=pos else fail("invalid_or_unsupported");0x4002->if(pcm==0)pcm=pos else fail("invalid_or_unsupported");else->fail("profile_unqualified")}}
            if(info==0 || info>data.size-0x48 || pcm==0 || !magic(info,"INFO") || !magic(pcm,"DATA") || u8(info+0x20)!=1 || u8(info+0x23)!=0) fail("profile_unqualified")
            val channels=u8(info+0x22);val rate=u32(info+0x24,big);val frames=u32(info+0x2c,big);bounded(rate,channels,frames)
            if(pcm.toLong()+0x20>length || frames*channels*2>length-pcm-0x20) fail("invalid_or_unsupported")
            if(requestedProgram!=0) fail("profile_unqualified")
            val profile=if(cstm)3 else if(big)5 else 4
            return VgmstreamHeader(if(cstm)"main.bcstm" else "main.bfstm",profile,if(cstm)"BCSTM" else "BFSTM",rate.toInt(),channels,frames,0,0,0,receipt)
        }
        if (magic(0,"FSB1") || magic(0,"FSB2")) {
            val first=magic(0,"FSB1");val count=intAt(u32(4,false));if(count !in 1..3 || first&&count!=1) fail("profile_unqualified")
            val selected=if(requestedProgram==0)1 else requestedProgram
            if(selected !in 1..count) fail("profile_unqualified")
            val headerSize=if(first)0x40 else intAt(u32(8,false));if(headerSize>data.size-16 || 16L+headerSize>length) fail("invalid_or_unsupported")
            var pos=16;var sum=0L;var rate=0L;var frames=0L;var channels=0
            repeat(count){index->
                val step=if(first)0x40 else u16(pos,false);if(step<0x40 || pos>data.size-step) fail("invalid_or_unsupported")
                val mode=u32(pos+if(first)0x34 else 0x30,false)
                if((mode and 0x10L) == 0L || (mode and 0x177L.inv())!=0L) fail("profile_unqualified")
                val c=if(first){if((mode and 0x40L)!=0L)2 else 1}else u16(pos+0x3e,false)
                val f=u32(pos+0x20,false);val bytes=u32(pos+0x24,false);val sr=u32(pos+if(first)0x28 else 0x34,false)
                bounded(sr,c,f);if(f*c*2>bytes)fail("invalid_or_unsupported")
                if(c==2 && (mode and 0x40L)==0L)fail("profile_unqualified")
                sum+=bytes;if(index+1==selected){rate=sr;frames=f;channels=c};pos+=step
            }
            if(!first && (pos!=16+headerSize || sum!=u32(12,false)) || sum>length-16-headerSize)fail("invalid_or_unsupported")
            return VgmstreamHeader("main.fsb",2,"FSB",rate.toInt(),channels,frames,requestedProgram,count,selected,receipt)
        }
        if(data.size>=4 && u8(0)==0x80 && u8(1)==0) {
            if(data.size<0x20)fail("invalid_or_unsupported")
            val encoding=u8(4);val version=u16(18,true)
            if(version==0x0408||version==0x0409)fail("encrypted_not_admitted")
            if(encoding !in 2..3 || version!=0x0300 || u8(5)!=0x12 || u8(6)!=4)fail("profile_unqualified")
            val channels=u8(7);val rate=u32(8,true);val frames=u32(12,true);val start=u16(2,true)+4;bounded(rate,channels,frames)
            if(start<0x1a || start>data.size || start>length || !magic(start-6,"(c)CRI") || ((frames+31)/32)*0x12*channels>length-start)fail("invalid_or_unsupported")
            if(requestedProgram!=0)fail("profile_unqualified")
            return VgmstreamHeader("main.adx",if(encoding==2)8 else 9,"ADX",rate.toInt(),channels,frames,0,0,0,receipt)
        }
        fail("profile_unqualified")
    }
}
