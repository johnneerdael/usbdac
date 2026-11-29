package dev.usbdac.player.iec

/** Freezes the player's session for all physical/virtual legs in one explicit plan. */
internal class IecSessionSelection {
    private var selected=0
    private var frozen: Int?=null
    fun update(id: Int): Boolean {
        if(id<0 || (frozen!=null && frozen!=id)) return false
        selected=id; return true
    }
    fun freeze(): Int = frozen ?: selected.also { frozen=it }
    fun observed(actual: Int): Boolean {
        if(actual<0) return false
        if(frozen==0 && actual>0) { frozen=actual; selected=actual; return true }
        return actual==frozen
    }
}
