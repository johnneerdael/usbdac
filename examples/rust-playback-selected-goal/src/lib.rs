use android_activity::{AndroidApp, MainEvent, PollEvent};
use jni::objects::{JByteArray, JObject};
use jni::{jni_sig, jni_str, JavaVM};
use std::time::{Duration, Instant};
use usbdac_player::{android::AndroidRuntime, PlaybackError, PlaybackState, SelectedProvenance, SelectedUsbPolicy, SelectedPlaybackError, SelectedOutputFailure, SourceSpec};

fn tick(app: &AndroidApp) -> Result<(), String> {
    let mut destroyed = false;
    app.poll_events(Some(Duration::from_millis(10)), |event| {
        if let PollEvent::Main(MainEvent::Destroy) = event { destroyed = true; }
    });
    if destroyed { Err("activity destroyed".into()) } else { Ok(()) }
}
fn wait_focus(app: &AndroidApp, vm: &JavaVM) -> Result<(), String> {
    let until = Instant::now() + Duration::from_secs(10);
    while Instant::now() < until {
        let ready = vm.attach_current_thread(|env| -> jni::errors::Result<bool> {
            let raw = app.activity_as_ptr().cast();
            let activity = unsafe { env.as_cast_raw::<JObject>(&raw) }?;
            env.call_method(activity.as_ref(), jni_str!("goalFocused"), jni_sig!("()Z"), &[])?.z()
        }).map_err(|error| format!("focus: {error}"))?;
        if ready { return Ok(()); }
        tick(app)?;
    }
    Err("foreground focus deadline".into())
}
fn parameters(app: &AndroidApp, vm: &JavaVM) -> Result<(u16, u32, bool), String> {
    vm.attach_current_thread(|env| -> jni::errors::Result<_> {
        let raw = app.activity_as_ptr().cast();
        let activity = unsafe { env.as_cast_raw::<JObject>(&raw) }?;
        let channels = env.call_method(activity.as_ref(), jni_str!("goalChannels"), jni_sig!("()I"), &[])?.i()?;
        let mask = env.call_method(activity.as_ref(), jni_str!("goalMask"), jni_sig!("()I"), &[])?.i()?;
        let denied = env.call_method(activity.as_ref(), jni_str!("goalDenied"), jni_sig!("()Z"), &[])?.z()?;
        Ok((channels as u16, mask as u32, denied))
    }).map_err(|error| format!("parameters: {error}"))
}
fn source(app: &AndroidApp, channels: u16, mask: u32) -> Result<(SourceSpec, Vec<u8>), String> {
    if !matches!((channels, mask), (1, 4) | (2, 3) | (6, 0x3f) | (6, 0x60f) | (8, 0x63f)) { return Err("unsupported goal geometry".into()); }
    let mut pcm = Vec::new();
    for frame in 0..128_i32 { for lane in 0..channels { pcm.extend_from_slice(&(frame * 1000 + i32::from(lane) + 1).to_le_bytes()); } }
    let mut wav = Vec::new();
    wav.extend_from_slice(b"RIFF"); wav.extend_from_slice(&(60_u32 + pcm.len() as u32).to_le_bytes());
    wav.extend_from_slice(b"WAVEfmt "); wav.extend_from_slice(&40_u32.to_le_bytes()); wav.extend_from_slice(&0xfffe_u16.to_le_bytes());
    wav.extend_from_slice(&channels.to_le_bytes()); wav.extend_from_slice(&48000_u32.to_le_bytes());
    wav.extend_from_slice(&(48000_u32 * u32::from(channels) * 4).to_le_bytes()); wav.extend_from_slice(&(channels * 4).to_le_bytes());
    wav.extend_from_slice(&32_u16.to_le_bytes()); wav.extend_from_slice(&22_u16.to_le_bytes()); wav.extend_from_slice(&32_u16.to_le_bytes()); wav.extend_from_slice(&mask.to_le_bytes());
    wav.extend_from_slice(&[1,0,0,0,0,0,0x10,0,0x80,0,0,0xaa,0,0x38,0x9b,0x71]);
    wav.extend_from_slice(b"data"); wav.extend_from_slice(&(pcm.len() as u32).to_le_bytes()); wav.extend_from_slice(&pcm);
    let path = app.internal_data_path().ok_or("missing private directory")?.join("selected-goal.wav");
    std::fs::write(&path, &wav).map_err(|error| error.to_string())?;
    let uri = format!("file://{}", path.to_str().ok_or("non-UTF8 private path")?);
    let source = SourceSpec::local_file(uri).map_err(|error| error.to_string())?;
    let mut expected = Vec::new();
    for frame in 0..128_i32 { for wire in 0..channels { let lane = if channels > 2 && wire < 2 { 1 - wire } else { wire }; expected.extend_from_slice(&(frame * 1000 + i32::from(lane) + 1).to_le_bytes()); } }
    Ok((source, expected))
}
fn accepted(app: &AndroidApp, vm: &JavaVM) -> Result<(Vec<u8>, i32, i32), String> {
    vm.attach_current_thread(|env| -> jni::errors::Result<_> {
        let raw = app.activity_as_ptr().cast(); let activity = unsafe { env.as_cast_raw::<JObject>(&raw) }?;
        let bytes = env.call_method(activity.as_ref(), jni_str!("goalAccepted"), jni_sig!("()[B"), &[])?.l()?;
        let array = JByteArray::cast_local(env, bytes)?;
        let bytes = env.convert_byte_array(&array)?;
        let opens = env.call_method(activity.as_ref(), jni_str!("goalOpens"), jni_sig!("()I"), &[])?.i()?;
        let closes = env.call_method(activity.as_ref(), jni_str!("goalCloses"), jni_sig!("()I"), &[])?.i()?;
        Ok((bytes, opens, closes))
    }).map_err(|error| format!("software target: {error}"))
}
fn run(app: &AndroidApp, vm: &JavaVM) -> Result<(), String> {
    wait_focus(app, vm)?;
    let (channels, mask, denied) = parameters(app, vm)?;
    let (source, expected) = source(app, channels, mask)?;
    let ticket = vm.attach_current_thread(|env| -> Result<_, PlaybackError> {
        let raw = app.activity_as_ptr().cast(); let activity = unsafe { env.as_cast_raw::<JObject>(&raw) }?;
        AndroidRuntime::attach_selected(env, activity.as_ref())
    }).map_err(|error| format!("attach start: {error}"))?;
    let until = Instant::now() + Duration::from_secs(10);
    let runtime = loop { if let Some(runtime) = ticket.poll().map_err(|error| format!("attach: {error}"))? { break runtime; }
        if Instant::now() >= until { return Err("attach deadline".into()); } tick(app)?; };
    let mut player = runtime.create_selected_usb(SelectedUsbPolicy { allow_conversion: false, allow_widening: false, require_hardware_volume: false }).map_err(|error| format!("create: {error}"))?;
    let mut started = false; let mut ended = false; let mut permission = false;
    let until = Instant::now() + Duration::from_secs(30);
    while Instant::now() < until {
        match player.poll_selected() {
            Ok(Some(snapshot)) if snapshot.state == PlaybackState::Ended => { ended = true; break; }
            Ok(_) => (),
            Err(SelectedPlaybackError::Output(SelectedOutputFailure::PermissionRequired)) if denied => { permission = true; break; }
            Err(error) => return Err(format!("playback: {error}")),
        }
        if !started { match player.set_source(&source) {
            Ok(()) => { player.prepare().map_err(|e| e.to_string())?; player.play().map_err(|e| e.to_string())?; started = true; }
            Err(PlaybackError::NotBuilt) => (), Err(error) => return Err(format!("source: {error}")),
        } }
        tick(app)?;
    }
    if denied && !permission { return Err("permission refusal was not observed".into()); }
    if !denied && !ended { return Err("playback deadline".into()); }
    // Drain queued selected diagnostics without treating a pending terminal as another source event.
    if ended { let _ = player.poll_selected(); }
    let selected = player.selected_usb_snapshot().cloned();
    player.close().map_err(|error| format!("close: {error}"))?;
    let until = Instant::now() + Duration::from_secs(3);
    while player.close_outcome().map_err(|error| error.to_string())?.is_none() && Instant::now() < until { tick(app)?; }
    let (actual, opens, closes) = accepted(app, vm)?;
    if denied { if opens != 0 || !actual.is_empty() { return Err("permission refusal opened output".into()); } }
    else {
        if actual != expected || opens != 1 || closes != 1 { return Err(format!("accepted bytes mismatch bytes={} expected={} opens={} closes={}", actual.len(), expected.len(), opens, closes)); }
        if !matches!(selected.as_ref().map(|s| s.provenance), Some(SelectedProvenance::SoftwareTransport)) { return Err("missing software selected diagnostic".into()); }
        if channels > 2 && selected.as_ref().map_or(true, |s| s.wire_to_input.len() != usize::from(channels)) { return Err("missing lease-bound mapping diagnostic".into()); }
    }
    eprintln!("USBDAC_RUST_SELECTED channels={channels} mask={mask:#x} permission_refused={permission} bytes={} opens={opens} closes={closes} selected={selected:?} terminal={:?} physical=false", actual.len(), player.close_outcome());
    Ok(())
}
#[no_mangle]
fn android_main(app: AndroidApp) {
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    if let Err(error) = run(&app, &vm) { eprintln!("USBDAC_RUST_SELECTED_FAILED {error}"); }
    let _ = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
        let raw = app.activity_as_ptr().cast(); let activity = unsafe { env.as_cast_raw::<JObject>(&raw) }?;
        env.call_method(activity.as_ref(), jni_str!("finish"), jni_sig!("()V"), &[])?; Ok(())
    });
    let until = Instant::now() + Duration::from_secs(3);
    while Instant::now() < until && tick(&app).is_ok() {}
}
