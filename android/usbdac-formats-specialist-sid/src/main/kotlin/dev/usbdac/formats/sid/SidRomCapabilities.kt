package dev.usbdac.formats.sid

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.usbdac.sourceio.OwnedLocalInputLease
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Caller-owned, hash-identified ROM grants; no ROM bytes ship with the library. */
@OptIn(UnstableApi::class)
public data class SidRomGrant(val owner: OwnedLocalInputLease, val sha256: String) {
    init { require(sha256.matches(Regex("[0-9a-f]{64}"))) }
}
@OptIn(UnstableApi::class)
public class SidRomSet(val kernal: SidRomGrant,val basic: SidRomGrant,val character: SidRomGrant) : AutoCloseable {
    private val closed=AtomicBoolean(false)
    private val grants=listOf(kernal,basic,character)
    init { require(grants.indices.all { i -> grants.indices.none { j -> i!=j && grants[i].owner===grants[j].owner } }) }
    public val identity:String = MessageDigest.getInstance("SHA-256").digest(grants.joinToString(":"){it.sha256}.toByteArray())
        .joinToString(""){"%02x".format(it.toInt() and 255)}
    internal fun readVerified(cancelled:()->Boolean):Array<ByteArray> = grants.zip(listOf(8192,8192,4096)).map { (grant,size)->
        val owner=grant.owner;owner.validateIdentity();val receipt=owner.resourceReceipt()
        if(owner.grantedLength()!=size.toLong() || receipt.grantLength!=size.toLong())throw SidException("needs_asset")
        val out=ByteArray(size);var at=0
        while(at<size){if(cancelled()||owner.isCancelled())throw SidException("cancelled")
            val n=owner.readAt(at.toLong(),out,at,size-at);if(n<=0||n>size-at)throw SidException("source_io");at+=n}
        owner.validateIdentity();if(owner.resourceReceipt()!=receipt)throw SidException("source_changed")
        val hash=MessageDigest.getInstance("SHA-256").digest(out).joinToString(""){"%02x".format(it.toInt() and 255)}
        if(hash!=grant.sha256)throw SidException("source_changed")
        out
    }.toTypedArray()
    internal fun cancel(){grants.forEach{runCatching{it.owner.cancel()}}}
    override fun close(){if(!closed.compareAndSet(false,true))return;var failure:Throwable?=null
        grants.forEach{try{it.owner.close()}catch(t:Throwable){if(failure==null)failure=t else failure?.addSuppressed(t)}}
        failure?.let{throw SidException("retirement_failed",it)}
    }
}
/** Each activation opens fresh grants; the provider itself holds no live native context. */
public fun interface SidRomProvider { fun open(): SidRomSet }
