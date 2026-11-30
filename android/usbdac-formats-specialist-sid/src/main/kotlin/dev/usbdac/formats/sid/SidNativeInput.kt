package dev.usbdac.formats.sid
import java.io.Closeable
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
internal class SidNativeInput private constructor(private var handle: Long): Closeable {
 private val lifetime=ReentrantReadWriteLock()
 private fun current()=handle.takeIf { it!=0L } ?: throw SidException("closed")
 fun info()=lifetime.read { nativeInfo(current()) }
 fun hash()=lifetime.read { nativeHash(current()) }
 fun registers()=lifetime.read { nativeRegisters(current()) }
 fun render(frames:Int)=lifetime.read { nativeRender(current(),frames) }
 fun consume(frames:Int)=lifetime.read { nativeConsume(current(),frames) }
 fun select(song:Int,epoch:Long)=lifetime.read { nativeSelect(current(),song,epoch) }
 fun seek(frame:Long,epoch:Long)=lifetime.read { nativeSeek(current(),frame,epoch) }
 fun requestEpoch(epoch:Long)=lifetime.read { nativeRequestEpoch(current(),epoch) }
 fun cancel()=lifetime.read { if(handle!=0L)nativeCancel(handle) }
 override fun close()=lifetime.write { val old=handle;if(old!=0L){nativeClose(old);handle=0} }
 companion object {
  init { System.loadLibrary("usbdac_sid") }
  @JvmStatic private external fun nativePrepare(io:SidNativeIo,length:Long,interval:Long,attested:Boolean):Long
  @JvmStatic private external fun nativePrepareWithRoms(io:SidNativeIo,length:Long,interval:Long,kernal:ByteArray,basic:ByteArray,character:ByteArray):Long
  @JvmStatic private external fun nativeInfo(h:Long):LongArray
  @JvmStatic private external fun nativeHash(h:Long):ByteArray
  @JvmStatic private external fun nativeRegisters(h:Long):ByteArray
  @JvmStatic private external fun nativeRender(h:Long,frames:Int):ShortArray?
  @JvmStatic private external fun nativeConsume(h:Long,frames:Int)
  @JvmStatic private external fun nativeSelect(h:Long,song:Int,epoch:Long)
  @JvmStatic private external fun nativeSeek(h:Long,frame:Long,epoch:Long)
  @JvmStatic private external fun nativeRequestEpoch(h:Long,epoch:Long)
  @JvmStatic private external fun nativeCancel(h:Long)
  @JvmStatic private external fun nativeClose(h:Long)
  fun prepare(io:SidNativeIo,interval:Long,attested:Boolean)=SidNativeInput(nativePrepare(io,io.owner.grantedLength(),interval,attested).also { if(it==0L)throw SidException("prepare_failed") })
  fun prepareWithRoms(io:SidNativeIo,interval:Long,roms:Array<ByteArray>)=SidNativeInput(nativePrepareWithRoms(io,io.owner.grantedLength(),interval,roms[0],roms[1],roms[2]).also { if(it==0L)throw SidException("prepare_failed") })
 }
}
