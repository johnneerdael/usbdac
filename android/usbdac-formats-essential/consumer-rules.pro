-keep class dev.usbdac.player.SourceProtectionException { public <init>(java.lang.String); }
-keep class dev.usbdac.formats.essential.NativeFormatException { public <init>(java.lang.String); }
# JNI registration and host-owned AVIO callbacks use these exact names.
-keep class dev.usbdac.formats.essential.NativeDecoder { native <methods>; }
-keep class dev.usbdac.formats.essential.NativeInput { native <methods>; }
-keep interface dev.usbdac.formats.essential.NativeHostIo { *; }
-keepclassmembers class * implements dev.usbdac.formats.essential.NativeHostIo {
    int read(byte[], int, int);
    void seek(long);
    long size();
    long position();
    boolean isSeekable();
    boolean isCancelled();
}
# The optional FFmpeg host lane registers its own private JNI and callback surface.
-keep class dev.usbdac.formats.essential.FfmpegHostInput { native <methods>; }
-keep interface dev.usbdac.formats.essential.NativeHostInput { *; }
-keepclassmembers class * implements dev.usbdac.formats.essential.NativeHostInput {
    int read(byte[], int, int);
    void seek(long);
    long size();
    long position();
    boolean isCancelled();
}
# Private Musepack JNI methods retain their exact native lookup names.
-keep class dev.usbdac.formats.essential.MusepackNativeSession { native <methods>; }
# Private USAC JNI registration retains its exact class and method names.
-keep class dev.usbdac.formats.essential.UsacNativeSession { native <methods>; }
-keep class dev.usbdac.formats.essential.EssentialSourceAdmissionAdapter { public <init>(); }
-keepnames class dev.usbdac.formats.essential.EssentialFormats
