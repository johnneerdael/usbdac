# Private Rust selected USB goal (source staging)

This is a private debug APK, not a distribution package or physical-DAC test. Its Activity owns the SDK debug-only software transport, and the runtime's debug hook uses that exact Activity instance to install the configured selector. Rust calls the real 1.1 runtime, Builder, controller and selector. The release SDK and runtime variants do not contain the software transport or Activity hook.

The application depends on the debug variants of `usbdac`, `usbdac-media3`, `usbdac-player-core`, `usbdac-source-io`, `usbdac-formats-essential` and `usbdac-player-android-runtime`, their existing Media3/coroutines dependencies, the configured Android SDK/NDK, cargo-ndk, and the repository's pinned FFmpeg inputs. The crate directly depends on `android-activity` 0.6.0, `jni` 0.22.4 and the local `usbdac-player` crate. The SDK and essential builds may also invoke their normal native build tasks. This source has not yet been built or run; toolchain and dependency closure are not asserted.

Run the following from the repository root after choosing an isolated, disposable absolute output directory for the generated ARM64 JNI library:

```sh
cargo ndk -t arm64-v8a -o "$GOAL_JNI_DIR" build --manifest-path examples/rust-playback-selected-goal/Cargo.toml --release
```

```sh
cd android
```

```sh
./gradlew -I ../examples/rust-playback-selected-goal/android/selected-goal.init.gradle -PusbdacSelectedGoalProject="$PWD/../examples/rust-playback-selected-goal/android/app" -PusbdacSelectedGoalJni="$GOAL_JNI_DIR" -Pusbdac.abis=arm64-v8a :rust-selected-goal:assembleDebug
```

The init script includes the private app only in that invocation, preserving the normal project and publication graph. Set `GOAL_JNI_DIR` to an absolute writable path before these commands; the Cargo output must contain `arm64-v8a/librust_selected_usb_goal.so`. Inspect the resulting manifest and release AARs before any runtime acceptance; no runtime is started by these commands.

Invoke one Activity per case. `channels` and `mask` select 1/4, 2/3, 6/0x3f, 6/0x60f or 8/0x63f; `deny=true` tests the configured selector's permission refusal. This first staged probe does not yet cover allowed conversion, profile breadth, ABI breadth or physical output. Its terminal report does not certify aggregate retirement.
