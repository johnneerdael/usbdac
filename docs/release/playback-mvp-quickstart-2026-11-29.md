# ARM64 playback developer preview — 29 November 2026

This guide describes the historical local, unpublished **0.1.16 MVP bundle**. The feature branch has subsequently been rebased onto **0.2.2** with explicit AutoEQ composition; current-source verification is recorded separately in the handoff. The old bundle is unchanged and does not contain that integration. The final build outcome and artifact hashes are recorded in `playback-mvp-handoff-2026-11-29.md` and the delivered bundle's build receipt. Do not substitute older AARs or native libraries if the current build failed.

The optional Standard aggregate includes essential, audiophile/archive, extended/surround and specialist modules, including its default MIDI SoundFont. Inclusion is not a claim that every codec profile or output transition has passed playback acceptance. Existing driver-only integrations remain independent.

## Example application

Install the delivered ARM64 example APK on an Android API 26+ ARM64 device. Open **usbdac Media3 example**, choose **Open audio**, select a document, and press **Play**. Pause and Stop control the same service-owned player. The document picker intentionally shows all document types because specialist/archive files can have generic MIME types; the library decides whether a selected file is supported.

The screen is a developer example, not a library browser or queue editor. It does not create a second playback engine. USB access still requires the host's normal Android grant and a supported DAC/output tuple. An unavailable format, permission or output is an actual limitation, not proof that the whole format family is unsupported.

## Kotlin integration

Resolve the delivered local Maven directory from the consuming application's settings repository configuration, alongside Google and Maven Central. Use the preview version recorded in the receipt, expected `0.1.16-mvp.20261129`:

```kotlin
dependencies {
    implementation("dev.usbdac:usbdac-player:0.1.16-mvp.20261129")
}
```

Construct and control the player on its application Looper:

```kotlin
val playback = UsbDacPlayer.Builder(context)
    .setPlaybackExtension(StandardFormats(context))
    .setSdkOutputPolicy(
        OutputPolicy(allowDirectUsb = true, allowConversion = true)
    )
    .build()

playback.player.setMediaItem(MediaItem.fromUri(grantedUri))
playback.player.prepare()
playback.player.play()
// At the real end of the owning service/session:
playback.release()
```

Imports are `dev.usbdac.player.UsbDacPlayer`, `dev.usbdac.player.standard.StandardFormats`, `dev.usbdac.OutputPolicy` and `androidx.media3.common.MediaItem`. The application owns document/USB permissions, source credentials and service lifetime. To use ordinary Android output explicitly, set `allowDirectUsb = false`. Conversion is explicit here and may change precision/rate to fit the selected output; inspect actual signal-path evidence rather than assuming bit-perfect playback.

Keep custom IEC disabled by default. This example does not enable it. Do not adopt unadvertised configured APIs merely because their classes are present.

## Rust Android integration

The delivered `.crate` is a **source preview** packaged with `--no-verify`, with an `UNSTAGED` runtime lock. It is not a published, closure-verified Cargo/Maven pair. For this local MVP use the captured workspace/path dependency and the matching local `dev.usbdac:usbdac-player-android-runtime` Maven version; the host application still needs its normal Rust JNI library/bootstrap. Existing examples under `/Users/jneerdael/Scripts/android-usbdac/examples/rust-playback-android` and `/Users/jneerdael/Scripts/android-usbdac/examples/rust-playback-selected-goal` show that host composition; they are not independently accepted artifacts of this MVP unless listed in the receipt.

Current legacy source entry points:

- Standard Android: `AndroidRuntime::attach_standard`, await the attach ticket, `create_standard_android`, poll through `BUILT`, then set the typed source and prepare/play.
- Selected USB: `create_standard_selected_usb` requires an existing Android USB grant and is forced USB; it does not promise automatic Android fallback.
- DRM: `attach_platform_drm` and `create_standard_platform_drm` use wire 1.5. A real configured MediaItem/license host is required; a URI alone supplies no DRM configuration. `RustPlatformDrmHost` must issue a fresh binding for `ApplicationHost`. Choose the security/route explicitly; the preview does not change legacy defaults or complete configured FollowPcm.

Configured 1.6 capability remains unadvertised and 1.7 source/resource/queue parity remains unfinished. Do not describe compile checks as feature parity or runtime playback proof.

## Resume the full work

The full goal remains paused. The complete retained backlog, all 36 family rows and restart order for **6 December 2026** are in:

`/Users/jneerdael/Scripts/android-usbdac/docs/release/playback-mvp-handoff-2026-11-29.md`

Physical DAC/TV/receiver qualification and Milkbeat integration remain separate work. Keep the frozen source snapshot, logs and input paths with this preview. Its original source was committed as `27f477b`; the rebased feature branch is a newer source checkpoint, not the source of the historical binary bundle.
