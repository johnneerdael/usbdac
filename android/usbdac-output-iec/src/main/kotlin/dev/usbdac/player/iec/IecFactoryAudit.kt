package dev.usbdac.player.iec

/** Per-player feature audit; counts calls before native load and physical/virtual output creation. */
class IecFactoryAudit {
    data class Snapshot(val nativeLoadAttempts: Int,val physicalTrackAttempts: Int,val virtualTargetCreates: Int)
    private var native=0; private var physical=0; private var virtual=0
    @Synchronized internal fun beforeNative() { native++ }
    @Synchronized internal fun beforePhysical() { physical++ }
    @Synchronized internal fun beforeVirtual() { virtual++ }
    @Synchronized fun snapshot()=Snapshot(native,physical,virtual)
}
