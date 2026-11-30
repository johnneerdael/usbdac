package dev.usbdac.formats.fluidsynth

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.ErrnoException
import android.system.OsConstants
import java.security.MessageDigest
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong

internal class BundledSoundFont private constructor(val descriptor: AssetFileDescriptor, val generation: Long) {
    lateinit var identity: LongArray
        private set
    val fd: Int get() = descriptor.parcelFileDescriptor.fd
    val base: Long get() = descriptor.startOffset
    val length: Long get() = descriptor.declaredLength
    fun close() = descriptor.close()

    /** The worker must own this lease before verification starts, including on failure. */
    fun verify(cancelled: () -> Boolean) {
        if (base < 0 || length != LENGTH || base > Long.MAX_VALUE - LENGTH) throw FluidSynthFailure.Asset("Invalid SoundFont subrange")
        val before = FluidSynthNativeInput.identity(fd) ?: throw FluidSynthFailure.Asset("Unable to stat asset descriptor")
        if (before[2] < base + LENGTH) throw FluidSynthFailure.Asset("SoundFont exceeds APK descriptor")
        val digest = MessageDigest.getInstance("SHA-256")
        val data = ByteArray(65536)
        var position = 0L
        val deadline = SystemClock.elapsedRealtime() + 60000L
        while (position < LENGTH) {
            if (cancelled()) throw FluidSynthFailure.Cancelled()
            if (SystemClock.elapsedRealtime() > deadline) throw FluidSynthFailure.Asset("SoundFont identity deadline exceeded")
            val count = minOf(data.size.toLong(), LENGTH - position).toInt()
            val n = try { Os.pread(descriptor.fileDescriptor, data, 0, count, base + position) }
            catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                throw FluidSynthFailure.Asset("SoundFont descriptor read failed: ${e.errno}")
            }
            if (n <= 0) throw FluidSynthFailure.Asset("SoundFont descriptor read failed")
            digest.update(data, 0, n)
            position += n
            if (cancelled()) throw FluidSynthFailure.Cancelled()
            if (!FluidSynthNativeInput.resourceOk()) throw FluidSynthFailure.ResourceLimit()
        }
        val after = FluidSynthNativeInput.identity(fd) ?: throw FluidSynthFailure.Asset("Unable to re-stat asset descriptor")
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if (cancelled()) throw FluidSynthFailure.Cancelled()
        if (!before.contentEquals(after) || hash != SHA256) throw FluidSynthFailure.Asset("SoundFont identity changed or digest mismatch")
        identity = after
    }
    companion object {
        const val PATH = "usbdac/soundfonts/MuseScore_General.sf2"
        const val SHA256 = "ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3"
        const val LENGTH = 215614036L
        private val serial = AtomicLong(0)
        fun open(context: Context, cancelled: () -> Boolean = { false }): BundledSoundFont {
            val afd = try { context.assets.openFd(PATH) } catch (e: Exception) {
                // A consuming APK may recompress an AAR asset. Extract only this
                // installed, hash-pinned asset to an owned private file.
                val root=File(context.noBackupFilesDir,"usbdac-soundfont")
                if(!root.isDirectory && !root.mkdirs())throw FluidSynthFailure.Asset("SoundFont private directory unavailable")
                if(root.freeSpace < LENGTH + 16L*1024*1024)throw FluidSynthFailure.Asset("Insufficient private storage for SoundFont")
                val temporary=File.createTempFile(".sf2-", ".part",root)
                val final=File(root,"MuseScore_General.sf2")
                try {
                    val digest=MessageDigest.getInstance("SHA-256");var count=0L
                    context.assets.open(PATH).use { input -> temporary.outputStream().use { output ->
                        val bytes=ByteArray(65536)
                        while(true){if(cancelled())throw FluidSynthFailure.Cancelled()
                            val n=input.read(bytes);if(n<0)break;if(n==0)continue
                            if(count>LENGTH-n)throw FluidSynthFailure.Asset("SoundFont asset exceeds expected length")
                            output.write(bytes,0,n);digest.update(bytes,0,n);count+=n
                        }
                        output.fd.sync()
                    } }
                    val hash=digest.digest().joinToString(""){"%02x".format(it.toInt() and 255)}
                    if(cancelled())throw FluidSynthFailure.Cancelled()
                    if(count!=LENGTH||hash!=SHA256)throw FluidSynthFailure.Asset("SoundFont extracted identity mismatch")
                    Files.move(temporary.toPath(),final.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
                    val fd=ParcelFileDescriptor.open(final,ParcelFileDescriptor.MODE_READ_ONLY)
                    AssetFileDescriptor(fd,0,LENGTH)
                } catch (failure: FluidSynthFailure) { throw failure }
                  catch (failure: Exception) { throw FluidSynthFailure.Asset("Installed SoundFont extraction failed: ${failure.javaClass.simpleName}") }
                finally { temporary.delete() }
            }
            return BundledSoundFont(afd, serial.incrementAndGet())
        }
    }
}
