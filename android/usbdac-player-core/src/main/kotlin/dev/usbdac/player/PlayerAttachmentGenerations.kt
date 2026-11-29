package dev.usbdac.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import dev.usbdac.DacDeviceInfo

/** Synchronous Player lifetime monitor; descriptor equality alone never establishes continuity. */
internal class PlayerAttachmentGenerations(context: Context, private val gone: (DacDeviceInfo, Long) -> Unit) : AutoCloseable {
    private data class Entry(val info: DacDeviceInfo, val generation: Long, var present: Boolean)
    private val app = context.applicationContext
    private val entries = mutableMapOf<String, Entry>()
    private var next = 0L
    private var registered = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                else @Suppress("DEPRECATION") (intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? UsbDevice)
            if (device == null) return
            val retired = synchronized(this@PlayerAttachmentGenerations) {
                val old = entries[device.deviceName]
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> if (old != null && old.present && old.info.device.deviceId == device.deviceId) {
                        old.present = false; old
                    } else null
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (old != null && old.present) { old.present = false; old } else null
                    else -> null
                }
            }
            if (retired != null) gone(retired.info, retired.generation)
        }
    }
    init {
        val filter = IntentFilter().apply { addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) }
        try {
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") app.registerReceiver(receiver, filter)
            registered = true
        } catch (_: RuntimeException) { registered = false }
    }
    @Synchronized fun generation(info: DacDeviceInfo): Long {
        val old = entries[info.deviceName]
        if (registered && old != null && old.present && old.info.device.deviceId == info.device.deviceId &&
            old.info.vendorId == info.vendorId && old.info.productId == info.productId) return old.generation
        next = Math.addExact(next, 1L)
        entries[info.deviceName] = Entry(info, next, true)
        return next
    }
    fun markGone(info: DacDeviceInfo) {
        val retired = synchronized(this) {
            entries[info.deviceName]?.takeIf { it.present && it.info.device.deviceId == info.device.deviceId }?.also { it.present = false }
        }
        if (retired != null) gone(retired.info, retired.generation)
    }
    @Synchronized override fun close() {
        if (registered) { registered = false; app.unregisterReceiver(receiver) }
        entries.clear()
    }
}
