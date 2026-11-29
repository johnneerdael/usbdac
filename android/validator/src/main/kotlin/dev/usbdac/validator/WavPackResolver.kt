package dev.usbdac.validator

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import dev.usbdac.formats.archive.WavPackCompanionRequest
import dev.usbdac.formats.archive.WavPackCompanionResolver
import dev.usbdac.formats.archive.WavPackCompanionResult
import dev.usbdac.formats.archive.WavPackResolution

internal class WavPackAssociationLookup(cases: Map<String, ReferenceCorpus.Case>) {
    private val associations = cases.toMap()
    init { require(associations.isNotEmpty() && associations.keys.all { it.isNotBlank() && it.length <= 256 }) }
    fun select(key: String?): ReferenceCorpus.Case? = key?.let(associations::get)
}

/** Trusted, per-Player fixture association. Never derives a sibling from a filename. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class WavPackResolver(private val choose: (WavPackCompanionRequest) -> WavPackCompanionResult) : WavPackCompanionResolver {
    constructor(result: WavPackCompanionResult) : this({ result })
    private val resolved = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    fun resolvedAssociations(): Set<String> = resolved.filterValues { it.get() > 0 }.keys.toSet()
    override fun resolve(request: WavPackCompanionRequest, completion: (WavPackCompanionResult) -> Unit): WavPackResolution {
        require(request.kind == "wavpack_correction")
        val selected = choose(request)
        if (selected is WavPackCompanionResult.Corrected)
            resolved.computeIfAbsent(selected.associationId) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet()
        completion(selected)
        return WavPackResolution { }
    }
    companion object {
        fun digest(value: String): ByteArray {
            require(value.matches(Regex("[0-9a-f]{64}")))
            return ByteArray(32) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
        private fun result(case: ReferenceCorpus.Case): WavPackCompanionResult.Corrected {
            val association = requireNotNull(case.wavPackAssociation)
            return WavPackCompanionResult.Corrected(DataSpec(Uri.fromFile(association.correction)), association.associationId,
                digest(case.mediaSha256), digest(association.correctionSha256))
        }
        fun corrected(case: ReferenceCorpus.Case): WavPackResolver? = case.wavPackAssociation?.let { WavPackResolver(result(case)) }
        fun mapped(cases: Map<String, ReferenceCorpus.Case>): WavPackResolver {
            val lookup = WavPackAssociationLookup(cases)
            return WavPackResolver { request -> lookup.select(request.associationKey)?.let(::result)
                ?: WavPackCompanionResult.Refused("unknown_correction_association") }
        }
    }
}
