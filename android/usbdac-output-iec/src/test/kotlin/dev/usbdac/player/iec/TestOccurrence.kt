package dev.usbdac.player.iec

import dev.usbdac.player.IecAdmittedSampleStream
import dev.usbdac.player.IecAdmittedSource
import dev.usbdac.player.IecOccurrenceBinding

/** Synthetic-only inspector/pipeline fixture; no core authorization is minted. */
internal fun testOccurrence(track: String): SourceOccurrence {
    val sourceCtor=IecAdmittedSource::class.java.declaredConstructors.single().apply { isAccessible=true }
    val admission=sourceCtor.newInstance("content","a".repeat(64),Any(),1L) as IecAdmittedSource
    val stream=object : IecAdmittedSampleStream { override fun iecAdmittedSource()=admission }
    val bindingCtor=IecOccurrenceBinding::class.java.declaredConstructors.single().apply { isAccessible=true }
    val binding=bindingCtor.newInstance(stream,admission,Any(),1L,1L) as IecOccurrenceBinding
    return SourceOccurrence(binding,track,1)
}
