use android_activity::{AndroidApp, MainEvent, PollEvent};
use jni::objects::{Global, JByteArray, JObject, JValue};
use jni::{jni_sig, jni_str, JavaVM};
use std::ffi::CString;
use std::io::{Read, Write};
use std::path::Path;
use std::time::{Duration, Instant};
use usbdac_player::{android::{AndroidRuntime, Playback}, CloseOutcome, PlaybackError, PlaybackState, SourceSpec, TypedSource, SourceMediaHint, SelectedUsbPolicy};

const SOURCE_LEN: usize = 192_044;
const PCM_LEN: usize = 192_000;
const SOURCE_SHA: &str = "49d2338306d2e43cf5eaa3a555eb1f6073d13ae914fce5b394f78f3c91860d79";
const PCM_SHA: &str = "852c70c03be38bba2afa1772764d55d72e36621b857bad54c823beb44b34d667";

// The Java MessageDigest instance avoids introducing a separate native hash dependency.
struct Sha256 { vm: JavaVM, digest: Global<JObject<'static>> }
impl Sha256 {
    fn new(vm: &JavaVM) -> Result<Self, String> {
        let digest = vm.attach_current_thread(|env| -> jni::errors::Result<_> {
            let name = env.new_string("SHA-256")?;
            let name: JObject = name.into();
            let object = env.call_static_method(jni_str!("java/security/MessageDigest"), jni_str!("getInstance"),
                jni_sig!("(Ljava/lang/String;)Ljava/security/MessageDigest;"), &[JValue::Object(&name)])?.l()?;
            env.new_global_ref(&object)
        }).map_err(|e| format!("digest init: {e}"))?;
        Ok(Self { vm: vm.clone(), digest })
    }
    fn update(&self, bytes: &[u8]) -> Result<(), String> {
        self.vm.attach_current_thread(|env| -> jni::errors::Result<()> {
            let data: JObject = env.byte_array_from_slice(bytes)?.into();
            env.call_method(&self.digest, jni_str!("update"), jni_sig!("([B)V"), &[JValue::Object(&data)])?;
            Ok(())
        }).map_err(|e| format!("digest update: {e}"))
    }
    fn finish(self) -> Result<String, String> {
        let bytes = self.vm.attach_current_thread(|env| -> jni::errors::Result<Vec<u8>> {
            let object = env.call_method(&self.digest, jni_str!("digest"), jni_sig!("()[B"), &[])?.l()?;
            let array = JByteArray::cast_local(env, object)?;
            env.convert_byte_array(&array)
        }).map_err(|e| format!("digest finish: {e}"))?;
        if bytes.len() != 32 { return Err("unexpected SHA-256 length".into()); }
        Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
    }
}

fn asset_bytes(app: &AndroidApp, name: &str, limit: usize) -> Result<Vec<u8>, String> {
    let name = CString::new(name).map_err(|e| e.to_string())?;
    let manager = app.asset_manager();
    let mut asset = manager.open(&name).ok_or_else(|| format!("missing asset {name:?}"))?;
    if asset.length() > limit { return Err("asset exceeds approved size".into()); }
    let mut bytes = Vec::new();
    (&mut asset).take((limit + 1) as u64).read_to_end(&mut bytes).map_err(|e| e.to_string())?;
    if bytes.len() > limit { return Err("asset exceeds approved size".into()); }
    Ok(bytes)
}
fn file_uri(path: &Path) -> Result<String, String> {
    let path = path.to_str().ok_or("private path is not UTF-8")?;
    if !path.starts_with('/') { return Err("private path is not absolute".into()); }
    let mut uri = String::from("file://");
    for b in path.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'/' | b'-' | b'_' | b'.' | b'~') { uri.push(b as char); }
        else { uri.push_str(&format!("%{b:02X}")); }
    }
    Ok(uri)
}
fn prepare_source(app: &AndroidApp, vm: &JavaVM) -> Result<(SourceSpec, Vec<u8>), String> {
    let bytes = asset_bytes(app, "file-format-corpus/wav32-2ch.wav", SOURCE_LEN)?;
    if bytes.len() != SOURCE_LEN { return Err(format!("source length {}", bytes.len())); }
    let source_hash = Sha256::new(vm)?; source_hash.update(&bytes)?;
    let digest = source_hash.finish()?;
    if digest != SOURCE_SHA { return Err(format!("source digest mismatch: {digest}")); }
    let manifest = asset_bytes(app, "file-format-corpus/manifest.json", 65536)?;
    let manifest = std::str::from_utf8(&manifest).map_err(|e| e.to_string())?;
    if !manifest.contains("CC0-1.0") || !manifest.contains(SOURCE_SHA) || !manifest.contains(PCM_SHA) {
        return Err("asset provenance manifest is missing the expected identities".into());
    }
    // The verified immutable input has a 44-byte PCM WAV header. Check the format before using its payload.
    if &bytes[..4] != b"RIFF" || &bytes[8..16] != b"WAVEfmt " || &bytes[36..40] != b"data"
        || u16::from_le_bytes(bytes[20..22].try_into().unwrap()) != 1
        || u16::from_le_bytes(bytes[22..24].try_into().unwrap()) != 2
        || u32::from_le_bytes(bytes[24..28].try_into().unwrap()) != 48_000
        || u16::from_le_bytes(bytes[34..36].try_into().unwrap()) != 32
        || u32::from_le_bytes(bytes[40..44].try_into().unwrap()) as usize != PCM_LEN {
        return Err("verified WAV has an unexpected PCM layout".into());
    }
    let directory = app.internal_data_path().ok_or("no private app directory")?;
    let temporary = directory.join("wav32-2ch.tmp");
    let destination = directory.join("wav32-2ch.wav");
    let mut file = std::fs::File::create(&temporary).map_err(|e| e.to_string())?;
    file.write_all(&bytes).and_then(|_| file.sync_all()).map_err(|e| e.to_string())?;
    std::fs::rename(&temporary, &destination).map_err(|e| e.to_string())?;
    let source = SourceSpec::local_file(file_uri(&destination)?).map_err(|e| format!("source URI: {e}"))?;
    eprintln!("USBDAC_INPUT bytes={} sha256={} provenance=CC0-1.0", bytes.len(), digest);
    Ok((source, bytes[44..].to_vec()))
}

fn destroyed(app: &AndroidApp, timeout: Duration) -> bool {
    let mut destroyed = false;
    app.poll_events(Some(timeout), |event| if let PollEvent::Main(MainEvent::Destroy) = event { destroyed = true });
    destroyed
}
fn attach(app: &AndroidApp, vm: &JavaVM, standard: bool) -> Result<AndroidRuntime, String> {
    let ticket = vm.attach_current_thread(|env| -> Result<_, PlaybackError> {
        let raw_activity = app.activity_as_ptr().cast();
        let activity = unsafe { env.as_cast_raw::<JObject>(&raw_activity) }?;
        if standard { AndroidRuntime::attach_standard(env, activity.as_ref()) } else { AndroidRuntime::attach(env, activity.as_ref()) }
    }).map_err(|e| format!("attach start: {e}"))?;
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        match ticket.poll() { Ok(Some(runtime)) => return Ok(runtime), Err(e) => return Err(format!("attach: {e}")), _ => {} }
        if Instant::now() >= deadline { return Err("attach deadline".into()); }
        if destroyed(app, Duration::from_millis(10)) { return Err("activity destroyed during attach".into()); }
    }
}
struct Comparison<'a> { expected: &'a [u8], hash: Sha256, total: usize, first_mismatch: Option<usize> }
impl<'a> Comparison<'a> {
    fn new(expected: &'a [u8], vm: &JavaVM) -> Result<Self, String> {
        Ok(Self { expected, hash: Sha256::new(vm)?, total: 0, first_mismatch: None })
    }
    fn push(&mut self, bytes: &[u8]) -> Result<(), String> {
        if self.total.checked_add(bytes.len()).ok_or("recording length overflow")? > PCM_LEN + 65_536 {
            return Err("recording exceeded bounded comparison limit".into());
        }
        self.hash.update(bytes)?;
        for (i, actual) in bytes.iter().enumerate() {
            let offset = self.total.checked_add(i).ok_or("recording length overflow")?;
            if self.expected.get(offset) != Some(actual) && self.first_mismatch.is_none() { self.first_mismatch = Some(offset); }
        }
        self.total = self.total.checked_add(bytes.len()).ok_or("recording length overflow")?;
        Ok(())
    }
    fn finish(self, cycle: usize, ended: bool) -> Result<(), String> {
        let digest = self.hash.finish()?;
        let pass = ended && self.total == PCM_LEN && self.first_mismatch.is_none() && digest == PCM_SHA;
        eprintln!("USBDAC_RECORD cycle={cycle} ended={ended} bytes={} frames={} first_mismatch={:?} sha256={digest} pass={pass}",
            self.total, self.total / 8, self.first_mismatch);
        if pass { Ok(()) } else { Err("recording comparison failed".into()) }
    }
}
fn drain_recording(player: &Playback, compare: &mut Comparison<'_>) -> Result<usize, String> {
    let mut drained = 0usize;
    loop {
        let Some(bytes) = player.read_recording(65536).map_err(|e| format!("recording read: {e}"))? else { return Err("recording output unavailable".into()) };
        if bytes.is_empty() { break; }
        drained = drained.checked_add(bytes.len()).ok_or("drain count overflow")?;
        compare.push(&bytes)?;
    }
    Ok(drained)
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Exercise { AwaitProgress, AwaitPause, SettlePause, VerifyPause, AwaitResume, Complete }
fn play_to_end(app: &AndroidApp, player: &mut Playback, source: &SourceSpec, mut comparison: Option<&mut Comparison<'_>>) -> Result<(), String> {
    let recording = comparison.is_some();
    let deadline = Instant::now() + Duration::from_secs(12);
    let mut started = false;
    let mut exercise = Exercise::AwaitProgress;
    let mut paused_at = None;
    let mut pause_since = Instant::now();
    let mut settle_probe_sent = false;
    let mut next_probe = Instant::now();
    let mut saw_playing = false;
    let mut ready_logged = false;
    loop {
        if destroyed(app, Duration::from_millis(10)) { return Err("activity destroyed before ended".into()); }
        if Instant::now() >= deadline { return Err("playback deadline before ended".into()); }
        while let Some(snapshot) = player.poll().map_err(|e| format!("state: {e}"))? {
            if snapshot.state == PlaybackState::Ready && !ready_logged {
                eprintln!("USBDAC_READY position_ms={} playing={}", snapshot.position_ms, snapshot.playing);
                ready_logged = true;
            }
            if snapshot.playing { saw_playing = true; }
            if !recording {
                match exercise {
                    Exercise::AwaitProgress if snapshot.state == PlaybackState::Ready && snapshot.playing && (1..=300).contains(&snapshot.position_ms) => {
                        eprintln!("USBDAC_ANDROID progress_ms={} playing=true", snapshot.position_ms);
                        player.pause().map_err(|e| format!("pause: {e}"))?;
                        exercise = Exercise::AwaitPause;
                    }
                    Exercise::AwaitPause if snapshot.state == PlaybackState::Ready && !snapshot.playing => {
                        paused_at = Some(snapshot.position_ms);
                        pause_since = Instant::now();
                        settle_probe_sent = false;
                        exercise = Exercise::SettlePause;
                    }
                    Exercise::SettlePause if snapshot.state == PlaybackState::Ready && !snapshot.playing => {
                        if paused_at == Some(snapshot.position_ms) && settle_probe_sent && pause_since.elapsed() >= Duration::from_millis(20) {
                            // The pause request and first paused report can precede the output clock's final movement.
                            // Anchor the stability window only after a second observation agrees exactly.
                            pause_since = Instant::now();
                            eprintln!("USBDAC_ANDROID pause_ack_ms={}", snapshot.position_ms);
                            exercise = Exercise::VerifyPause;
                        } else if paused_at != Some(snapshot.position_ms) {
                            paused_at = Some(snapshot.position_ms);
                            pause_since = Instant::now();
                            settle_probe_sent = false;
                        }
                    }
                    Exercise::VerifyPause if snapshot.state == PlaybackState::Ready && !snapshot.playing && pause_since.elapsed() >= Duration::from_millis(80) => {
                        let first = paused_at.ok_or("missing pause position")?;
                        if snapshot.position_ms.abs_diff(first) > 2 { return Err(format!("pause moved from {first} to {}", snapshot.position_ms)); }
                        eprintln!("USBDAC_ANDROID paused_ms={first} stable_ms={}", snapshot.position_ms);
                        player.seek_ms(100).map_err(|e| format!("seek: {e}"))?;
                        player.play().map_err(|e| format!("resume: {e}"))?;
                        exercise = Exercise::AwaitResume;
                    }
                    Exercise::AwaitResume if snapshot.state == PlaybackState::Ready && snapshot.playing && snapshot.position_ms >= 100 => {
                        eprintln!("USBDAC_ANDROID resumed_ms={} playing=true", snapshot.position_ms);
                        exercise = Exercise::Complete;
                    }
                    _ => {}
                }
            }
            if snapshot.state == PlaybackState::Ended {
                if let Some(compare) = comparison.as_deref_mut() { let _ = drain_recording(player, compare)?; }
                if !saw_playing { return Err("ended without observing playing state".into()); }
                if !recording && exercise != Exercise::Complete { return Err(format!("ended before in-flight exercise completed: {exercise:?}")); }
                eprintln!("USBDAC_ENDED mode={} position_ms={} playing_observed={saw_playing}", if recording { "recording" } else { "android_pcm" }, snapshot.position_ms);
                return Ok(());
            }
        }
        if !started {
            match player.set_source(source) {
                Ok(()) => {
                    eprintln!("USBDAC_BUILT source_command_accepted=true");
                    player.prepare().map_err(|e| format!("prepare: {e}"))?;
                    player.play().map_err(|e| format!("play: {e}"))?;
                    started = true;
                }
                Err(PlaybackError::NotBuilt) => continue,
                Err(error) => return Err(format!("source: {error}")),
            }
        }
        if let Some(compare) = comparison.as_deref_mut() { let _ = drain_recording(player, compare)?; }
        // Idempotent Player operations request current state through the existing bridge;
        // they do not infer progress from elapsed wall time.
        if !recording && Instant::now() >= next_probe {
            match exercise {
                Exercise::AwaitProgress => player.play().map_err(|e| format!("progress probe: {e}"))?,
                Exercise::SettlePause if pause_since.elapsed() >= Duration::from_millis(20) => {
                    player.pause().map_err(|e| format!("pause acknowledgement probe: {e}"))?;
                    settle_probe_sent = true;
                }
                Exercise::VerifyPause if pause_since.elapsed() >= Duration::from_millis(80) => player.pause().map_err(|e| format!("pause probe: {e}"))?,
                _ => {}
            }
            next_probe = Instant::now() + Duration::from_millis(20);
        }
    }
}

fn close_and_report(app: &AndroidApp, player: &mut Playback, mut comparison: Option<Comparison<'_>>, cycle: usize, ended: bool) -> Result<CloseOutcome, String> {
    let close_result = player.close();
    eprintln!("USBDAC_CLOSE_REQUEST cycle={cycle} result={close_result:?}");
    let deadline = Instant::now() + Duration::from_secs(2);
    let terminal = loop {
        match player.close_outcome() {
            Ok(Some(outcome)) => break outcome,
            Err(error) => return Err(format!("terminal readback: {error}")),
            Ok(None) => {}
        }
        if Instant::now() >= deadline { return Err("terminal receipt unavailable before caller deadline".into()); }
        if destroyed(app, Duration::from_millis(10)) { return Err("activity destroyed during retirement".into()); }
    };
    eprintln!("USBDAC_TERMINAL cycle={cycle} aggregate={terminal:?}");
    if let Some(mut compare) = comparison.take() {
        let tail = drain_recording(player, &mut compare)?;
        eprintln!("USBDAC_RECORD_TAIL cycle={cycle} bytes={tail}");
        let checked = compare.finish(cycle, ended);
        // This disposes only the closed, drained recording buffer. It is not aggregate retirement.
        let local_retirement = player.retire_recording();
        eprintln!("USBDAC_RECORD_RETIRE cycle={cycle} local_result={local_retirement:?} aggregate={terminal:?}");
        checked?;
        local_retirement.map_err(|e| format!("recording-local retirement: {e}"))?;
    }
    Ok(terminal)
}

fn run(app: &AndroidApp, vm: &JavaVM) -> Result<(), String> {
    if let Some(mode) = option_env!("USBDAC_EXAMPLE_STANDARD") {
        return run_standard(app, vm, mode);
    }
    let (source, expected_pcm) = prepare_source(app, vm)?;
    let recording = option_env!("USBDAC_EXAMPLE_RECORDING") == Some("1");
    let mut prior_terminal = None;
    for cycle in 1..=2 {
        let runtime = attach(app, vm, false)?;
        eprintln!("USBDAC_ATTACH cycle={cycle} prior_terminal={prior_terminal:?}");
        let mut player = if recording { runtime.create_recording() } else { runtime.create() }.map_err(|e| format!("create: {e}"))?;
        let mut comparison = if recording { Some(Comparison::new(&expected_pcm, vm)?) } else { None };
        let played = play_to_end(app, &mut player, &source, comparison.as_mut());
        let ended = played.is_ok();
        let close = close_and_report(app, &mut player, comparison, cycle, ended);
        if let Err(error) = played { eprintln!("USBDAC_PLAYBACK_FAILURE cycle={cycle} error={error}"); }
        let terminal = close?;
        if !ended { return Err(format!("cycle {cycle} did not reach verified ended state")); }
        prior_terminal = Some(terminal);
    }
    eprintln!("USBDAC_CASE_COMPLETE mode={} cycles=2 prior_aggregate={prior_terminal:?} full_retirement_unproven=true", if recording { "recording" } else { "android_pcm" });
    Ok(())
}
/// Source-level standard demonstration; a live stream need not reach EOS.
fn run_standard(app: &AndroidApp, vm: &JavaVM, mode: &str) -> Result<(), String> {
    if !matches!(mode, "android" | "usb") { return Err("standard mode must be android or usb".into()); }
    let hint = match option_env!("USBDAC_EXAMPLE_MEDIA_HINT").unwrap_or("auto") {
        "auto" => SourceMediaHint::Auto, "hls" => SourceMediaHint::Hls, "dash" => SourceMediaHint::Dash,
        "smooth" => SourceMediaHint::SmoothStreaming, "rtsp" => SourceMediaHint::Rtsp,
        _ => return Err("unknown media hint".into()),
    };
    let typed = if let Some(uri) = option_env!("USBDAC_EXAMPLE_URI") {
        if uri.starts_with("file:///") { TypedSource::local_file(uri, hint) }
        else if uri.starts_with("content://") { TypedSource::content_uri(uri, hint) }
        else { TypedSource::network_uri(uri, hint) }
    } else {
        let (source, _) = prepare_source(app, vm)?;
        TypedSource::local_file(source.uri(), hint)
    }.map_err(|error| format!("source: {error}"))?;
    let runtime = attach(app, vm, true)?;
    let mut player = if mode == "usb" {
        runtime.create_standard_selected_usb(SelectedUsbPolicy {
            require_hardware_volume: option_env!("USBDAC_EXAMPLE_FIXED_VOLUME") != Some("1"),
            ..SelectedUsbPolicy::default()
        })
    } else { runtime.create_standard_android() }.map_err(|error| format!("create: {error}"))?;
    let deadline = Instant::now() + Duration::from_secs(30);
    let mut started = false;
    let result = loop {
        if destroyed(app, Duration::from_millis(10)) { break Err("activity destroyed".to_owned()); }
        if Instant::now() >= deadline { break Err("standard playback deadline".to_owned()); }
        let state = if mode == "usb" { player.poll_selected().map_err(|error| format!("selected: {error}")) }
            else { player.poll().map_err(|error| format!("player: {error}")) };
        match state {
            Ok(Some(snapshot)) if snapshot.playing || snapshot.state == PlaybackState::Ended => {
                eprintln!("USBDAC_STANDARD mode={mode} state={:?} playing={} selected={:?}", snapshot.state, snapshot.playing, player.selected_usb_snapshot());
                break Ok(());
            }
            Ok(_) => (),
            Err(error) => break Err(error),
        }
        if !started {
            match player.set_typed_source(&typed) {
                Ok(()) => {
                    if let Err(error) = player.prepare().and_then(|_| player.play()) { break Err(format!("start: {error}")); }
                    started = true;
                }
                Err(PlaybackError::NotBuilt) => (),
                Err(error) => break Err(format!("source: {error}")),
            }
        }
    };
    let close = close_and_report(app, &mut player, None, 1, result.is_ok());
    if let Err(error) = close { eprintln!("USBDAC_STANDARD_CLOSE_ERROR {error}"); }
    result
}

fn finish_activity(app: &AndroidApp, vm: &JavaVM) {
    let result = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
        let raw_activity = app.activity_as_ptr().cast();
        let activity = unsafe { env.as_cast_raw::<JObject>(&raw_activity) }?;
        env.call_method(activity.as_ref(), jni_str!("finish"), jni_sig!("()V"), &[])?;
        Ok(())
    });
    if let Err(error) = result { eprintln!("USBDAC_FINISH_ERROR {error}"); }
}

#[no_mangle]
fn android_main(app: AndroidApp) {
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    if let Err(error) = run(&app, &vm) { eprintln!("USBDAC_CASE_FAILED {error}"); }
    finish_activity(&app, &vm);
    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline && !destroyed(&app, Duration::from_millis(20)) {}
}
