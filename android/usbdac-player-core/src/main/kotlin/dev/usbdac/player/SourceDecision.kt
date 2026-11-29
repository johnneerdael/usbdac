package dev.usbdac.player

/** Preflight result for an identified queue occurrence; not a claim about the currently audible item. */
enum class SourceDecisionStatus { NATIVE_CANDIDATE, STOCK, UNQUALIFIED, PROTECTED, CORRUPT }
data class SourceDecision(val mediaId: String, val windowSequence: Long, val status: SourceDecisionStatus, val reason: String)
