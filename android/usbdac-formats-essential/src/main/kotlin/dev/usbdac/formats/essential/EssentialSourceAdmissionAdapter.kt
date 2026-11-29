package dev.usbdac.formats.essential

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class EssentialSourceAdmissionAdapter : dev.usbdac.player.BuiltinSourceAdmissionAdapter {
    override fun bindExact(extension: dev.usbdac.player.PlaybackExtension, scope: dev.usbdac.player.BuiltinSourceAdmissionScope): Boolean {
        if (extension.javaClass != EssentialFormats::class.java) return false
        (extension as EssentialFormats).bindBuiltinAdmission(scope)
        return true
    }
}
