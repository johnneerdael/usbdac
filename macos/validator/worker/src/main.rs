use base64::{engine::general_purpose::STANDARD as BASE64, Engine as _};
use serde_json::json;
use std::{
    collections::HashSet,
    env,
    io::{self, BufRead, BufReader, Read, Write},
    os::{
        fd::AsRawFd,
        unix::{ffi::OsStrExt, net::UnixStream},
    },
    path::PathBuf,
    process::Command,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex, OnceLock,
    },
    thread,
    time::{Duration, Instant},
};
use usbdac_core::{darwin_discovery, Dac, DacConfig, HandBack, QuirkPolicy, StartupVolume};
use usbdac_validator::{Capture, Reconnect, RunOptions};

static CAPTURE: OnceLock<Arc<Capture>> = OnceLock::new();
static OUTPUT: OnceLock<Mutex<Box<dyn Write + Send>>> = OnceLock::new();
struct Logger;
impl log::Log for Logger {
    fn enabled(&self, m: &log::Metadata<'_>) -> bool {
        m.level() <= log::Level::Debug
    }
    fn log(&self, r: &log::Record<'_>) {
        if self.enabled(r.metadata()) {
            if let Some(c) = CAPTURE.get() {
                c.record("rust_log", json!({"level": r.level().to_string(), "target": r.target(), "message": r.args().to_string()}));
            }
        }
    }
    fn flush(&self) {}
}
static LOGGER: Logger = Logger;
fn driver_version() -> &'static str {
    let workspace = include_str!("../../../../Cargo.toml");
    workspace
        .split("[workspace.package]")
        .nth(1)
        .and_then(|s| {
            s.lines()
                .find_map(|line| line.trim().strip_prefix("version = \""))
        })
        .and_then(|s| s.split('"').next())
        .unwrap_or("unknown")
}
fn emit(value: serde_json::Value) {
    if let Some(output) = OUTPUT.get() {
        let mut output = output.lock().unwrap_or_else(|e| e.into_inner());
        let _ = writeln!(output, "{value}");
        let _ = output.flush();
    } else {
        println!("{value}");
        let _ = io::stdout().flush();
    }
}

/// The privileged worker never accepts an output path from the caller.
fn private_capture_dir() -> io::Result<PathBuf> {
    let mut template = b"/private/tmp/usbdac-worker.XXXXXX\0".to_vec();
    let path = unsafe { libc::mkdtemp(template.as_mut_ptr().cast()) };
    if path.is_null() {
        return Err(io::Error::last_os_error());
    }
    let path = unsafe { std::ffi::CStr::from_ptr(path) };
    Ok(PathBuf::from(std::ffi::OsStr::from_bytes(path.to_bytes())))
}

fn privileged_channel(args: &[String]) -> io::Result<(UnixStream, PathBuf)> {
    if unsafe { libc::geteuid() } != 0 {
        return Err(io::Error::other("worker is not privileged"));
    }
    let socket = args
        .get(2)
        .ok_or_else(|| io::Error::other("missing socket"))?;
    let expected_uid: libc::uid_t = args
        .get(3)
        .and_then(|s| s.parse().ok())
        .filter(|uid| *uid != 0)
        .ok_or_else(|| io::Error::other("invalid invoking uid"))?;
    let stream = UnixStream::connect(socket)?;
    let no_sigpipe: libc::c_int = 1;
    if unsafe {
        libc::setsockopt(
            stream.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_NOSIGPIPE,
            (&no_sigpipe as *const libc::c_int).cast(),
            std::mem::size_of_val(&no_sigpipe) as libc::socklen_t,
        )
    } != 0
    {
        return Err(io::Error::last_os_error());
    }
    let mut peer_uid = 0;
    let mut peer_gid = 0;
    if unsafe { libc::getpeereid(stream.as_raw_fd(), &mut peer_uid, &mut peer_gid) } != 0 {
        return Err(io::Error::last_os_error());
    }
    if peer_uid != expected_uid {
        return Err(io::Error::other("socket peer uid mismatch"));
    }
    Ok((stream, private_capture_dir()?))
}

fn send_archive(path: &std::path::Path) -> io::Result<()> {
    const MAX_ARCHIVE: u64 = 64 * 1024 * 1024;
    let mut file = std::fs::File::open(path)?;
    let length = file.metadata()?.len();
    if length > MAX_ARCHIVE {
        return Err(io::Error::other("archive exceeds transfer limit"));
    }
    emit(json!({"type":"archive_start", "bytes":length}));
    let mut buffer = [0u8; 24 * 1024];
    loop {
        let count = file.read(&mut buffer)?;
        if count == 0 {
            break;
        }
        emit(json!({"type":"archive_chunk", "data":BASE64.encode(&buffer[..count])}));
    }
    emit(json!({"type":"archive_end", "bytes":length}));
    Ok(())
}

fn main() {
    let args: Vec<String> = env::args().collect();
    if args.get(1).is_some_and(|arg| arg == "--render-report") {
        let Some(path) = args.get(2) else {
            eprintln!("Missing capture directory");
            std::process::exit(2);
        };
        if let Err(error) = usbdac_validator::write_html_report(std::path::Path::new(path)) {
            eprintln!("HTML report: {error}");
            std::process::exit(1);
        }
        return;
    }
    let privileged = args.get(1).is_some_and(|v| v == "--privileged-socket");
    let (dir, mut input): (PathBuf, Box<dyn BufRead + Send>) = if privileged {
        match privileged_channel(&args) {
            Ok((stream, dir)) => {
                match stream.try_clone() {
                    Ok(output) => {
                        let _ = OUTPUT.set(Mutex::new(Box::new(output)));
                    }
                    Err(_) => {
                        let _ = std::fs::remove_dir_all(&dir);
                        return;
                    }
                }
                (dir, Box::new(BufReader::new(stream)))
            }
            Err(error) => {
                eprintln!("Privileged channel: {error}");
                return;
            }
        }
    } else {
        let Some(dir) = args.get(1).map(PathBuf::from) else {
            emit(json!({"type":"fatal", "message":"Missing capture directory"}));
            return;
        };
        (dir, Box::new(BufReader::new(io::stdin())))
    };
    let capture = match Capture::new(&dir) {
        Ok(c) => Arc::new(c),
        Err(e) => {
            emit(json!({"type":"fatal", "message":format!("Cannot start capture: {e}")}));
            if privileged {
                let _ = std::fs::remove_dir_all(&dir);
            }
            return;
        }
    };
    let _ = CAPTURE.set(capture.clone());
    let _ = log::set_logger(&LOGGER);
    log::set_max_level(log::LevelFilter::Debug);
    let cancel = Arc::new(AtomicBool::new(false));
    let signal = cancel.clone();
    thread::spawn(move || {
        if privileged {
            // The private protocol has only one client command: any input or
            // EOF means cancel. Never accumulate an unbounded line from a peer.
            let mut command = [0u8; 256];
            let _ = input.read(&mut command);
        } else {
            for line in input.lines() {
                if line.is_err() || matches!(line.as_deref(), Ok("cancel")) {
                    break;
                }
            }
        }
        signal.store(true, Ordering::Relaxed);
    });
    let allow_capture = args.iter().any(|a| a == "--allow-capture");
    let policy = if args.iter().any(|a| a == "--verified-only") {
        QuirkPolicy::VerifiedOnly
    } else {
        QuirkPolicy::SourceBacked
    };
    let policy_label = match policy {
        QuirkPolicy::VerifiedOnly => "verified_only",
        QuirkPolicy::SourceBacked => "source_backed",
    };
    capture.record("compatibility_policy", json!({"quirk_policy":policy_label}));
    let libusb = rusb::version();
    let libusb_version = json!({
        "major": libusb.major(), "minor": libusb.minor(), "micro": libusb.micro(),
        "nano": libusb.nano(), "rc": libusb.rc(),
    });
    capture.record("host", json!({"libusb_version":libusb_version, "os":"macos", "arch":env::consts::ARCH, "app_version":env!("CARGO_PKG_VERSION"), "driver_version":driver_version(), "driver_version_source":"workspace package version", "os_version":Command::new("/usr/bin/sw_vers").output().ok().map(|v| String::from_utf8_lossy(&v.stdout).into_owned()), "effective_uid":unsafe { libc::geteuid() }, "allow_device_capture":allow_capture}));
    let device_lost = AtomicBool::new(false);
    // macOS's view of the run: the unified log is read from here at the end.
    let log_start = local_time();
    let result = run(&capture, &cancel, allow_capture, policy, &device_lost);
    emit(json!({"type":"status", "message":"Saving macOS USB diagnostics"}));
    host_snapshot(
        &capture,
        "macos-ioreg-end.txt",
        "/usr/sbin/ioreg",
        &["-p", "IOUSB", "-l", "-w0"],
        &cancel,
    );
    if let Some(start) = log_start {
        host_snapshot(
            &capture,
            "macos-usb-log.txt",
            "/usr/bin/log",
            &[
                "show",
                "--style",
                "compact",
                "--start",
                &start,
                "--predicate",
                USB_LOG_PREDICATE,
            ],
            &cancel,
        );
    }
    capture.record("terminal", json!({"scope": if result.is_ok() {"run"} else {"host_or_driver"}, "result":match &result { Ok(()) => "completed".to_string(), Err(e) => e.clone() }, "cancelled":cancel.load(Ordering::Relaxed), "termination_reason":if device_lost.load(Ordering::Acquire) { Some("device_lost") } else if cancel.load(Ordering::Relaxed) { Some("cancelled") } else { None }}));
    let zip = dir.join("diagnostics.zip");
    match capture.export_zip(&zip) {
        Ok(()) if privileged => match send_archive(&zip) {
            Ok(()) => emit(
                json!({"type":"finished", "message":result.err().unwrap_or_else(|| "Run complete".into())}),
            ),
            Err(error) => {
                emit(json!({"type":"fatal", "message":format!("Archive transfer failed: {error}")}))
            }
        },
        Ok(()) => emit(
            json!({"type":"finished", "path":zip, "message":result.err().unwrap_or_else(|| "Run complete".into())}),
        ),
        Err(e) => {
            emit(json!({"type":"fatal", "message":format!("Could not export diagnostics: {e}")}))
        }
    }
    if privileged {
        let _ = std::fs::remove_dir_all(&dir);
    }
}
/// The kernel's USB host messages, USB transport messages from coreaudiod
/// (whether macOS's own audio driver touched the device), and kernel lines
/// mentioning USB, without the USB-C port moisture checks that fill them.
const USB_LOG_PREDICATE: &str = "(senderImagePath CONTAINS[c] \"IOUSBHost\") \
    OR (subsystem BEGINSWITH \"com.apple.iokit.IOUSB\") \
    OR (process == \"coreaudiod\" AND eventMessage CONTAINS[c] \"usb\") \
    OR (process == \"kernel\" AND eventMessage CONTAINS[c] \"usb\" \
        AND NOT senderImagePath CONTAINS[c] \"IOAccessoryManager\")";

/// Local time as `log show --start` takes it.
fn local_time() -> Option<String> {
    let output = Command::new("/bin/date")
        .arg("+%Y-%m-%d %H:%M:%S")
        .output()
        .ok()?;
    output
        .status
        .success()
        .then(|| String::from_utf8_lossy(&output.stdout).trim().to_owned())
}

/// Runs a macOS diagnostic command for at most 60 s and adds its output to
/// the capture's attachments. Failures are recorded, never fatal.
/// Longest a host diagnostic command may run.
const SNAPSHOT_LIMIT: Duration = Duration::from_secs(60);
/// Longest once the run is cancelled: the app stops listening 15 s after a
/// cancel, and the archive still has to be written and sent after both
/// end-of-run snapshots.
const CANCELLED_SNAPSHOT_LIMIT: Duration = Duration::from_secs(3);

fn host_snapshot(c: &Capture, name: &str, program: &str, args: &[&str], cancel: &AtomicBool) {
    let started = Instant::now();
    let child = Command::new(program)
        .args(args)
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::null())
        .spawn();
    let mut child = match child {
        Ok(child) => child,
        Err(error) => {
            c.record(
                "host_snapshot",
                json!({"name": name, "error": error.to_string()}),
            );
            return;
        }
    };
    let mut stdout = child.stdout.take();
    let reader = thread::spawn(move || {
        let mut bytes = Vec::new();
        if let Some(out) = stdout.as_mut() {
            let _ = out.read_to_end(&mut bytes);
        }
        bytes
    });
    let limit = || {
        if cancel.load(Ordering::Relaxed) {
            CANCELLED_SNAPSHOT_LIMIT
        } else {
            SNAPSHOT_LIMIT
        }
    };
    let status = loop {
        match child.try_wait() {
            Ok(Some(status)) => break Some(status),
            Ok(None) if started.elapsed() < limit() => thread::sleep(Duration::from_millis(50)),
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                break None;
            }
        }
    };
    let bytes = reader.join().unwrap_or_default();
    c.add_attachment(name, &bytes);
    c.record(
        "host_snapshot",
        json!({"name": name, "program": program, "bytes": bytes.len(),
               "elapsed_ms": started.elapsed().as_millis() as u64,
               "exit": status.map(|s| s.code()), "timed_out": status.is_none(),
               "cut_short_by_cancel": status.is_none() && cancel.load(Ordering::Relaxed)}),
    );
}

/// How long to wait for the user to replug a DAC that stopped responding.
const REPLUG_TIMEOUT: Duration = Duration::from_secs(300);

/// Asks the user to replug a DAC that stopped answering USB, then opens the
/// same device again so the run can continue.
struct Replug<'a> {
    c: &'a Capture,
    context: &'a rusb::Context,
    config: DacConfig,
    allow_capture: bool,
    cancel: &'a AtomicBool,
    vendor_id: u16,
    product_id: u16,
    /// Where the DAC is attached now; updated after each replug.
    key: Mutex<darwin_discovery::AttachmentKey>,
}

impl Reconnect for Replug<'_> {
    fn reconnect(&self, unresponsive: Dac, reason: &str) -> Option<Dac> {
        let c = self.c;
        let fail = |stage: &str, detail: String| {
            c.record("replug_failed", json!({"stage": stage, "detail": detail}));
            None
        };
        // Taken while the wedged DAC is still enumerated: it must leave and
        // come back before it counts as attached again.
        let mut keys: HashSet<_> = match darwin_discovery::snapshot(self.context) {
            Ok(devices) => devices.iter().map(|a| a.evidence.key.clone()).collect(),
            Err(e) => return fail("snapshot", e.to_string()),
        };
        c.record("replug_requested", json!({"reason": reason}));
        emit(
            json!({"type":"waiting", "message":"The DAC stopped responding. Unplug it and plug it back in; the run continues where it stopped."}),
        );
        // Close the wedged DAC only once it is unplugged: closing it while it
        // is attached makes libusb re-enumerate it to hand it back to macOS,
        // which a wedged DAC never completes (10 s timeout, then a half
        // torn-down device).
        let old_key = self.key.lock().unwrap().clone();
        if let Err(e) = wait_for_removal(self.context, &old_key, REPLUG_TIMEOUT, self.cancel) {
            drop(unresponsive);
            return fail("unplug", e);
        }
        c.record("replug_unplugged", json!({"key": old_key}));
        let close = unresponsive.close();
        c.record("replug_close", json!({"result": format!("{close:?}")}));
        let attachment =
            match wait_for_attachment(c, self.context, &mut keys, REPLUG_TIMEOUT, self.cancel) {
                Ok(attachment) => attachment,
                Err(e) => return fail("wait", e),
            };
        c.record("attachment", json!(attachment.evidence));
        *self.key.lock().unwrap() = attachment.evidence.key.clone();
        let found = (
            attachment.evidence.vendor_id,
            attachment.evidence.product_id,
        );
        if found != (self.vendor_id, self.product_id) {
            emit(
                json!({"type":"status", "message":"A different USB device was attached; the run stops."}),
            );
            return fail(
                "identity",
                format!(
                    "expected {:04x}:{:04x}, found {:04x}:{:04x}",
                    self.vendor_id, self.product_id, found.0, found.1
                ),
            );
        }
        match Dac::open_darwin_with_capture_probe(
            attachment,
            self.config.clone(),
            self.allow_capture,
            true,
        ) {
            Ok(dac) => {
                c.record(
                    "replug_reopened",
                    json!({"info": format!("{:?}", dac.info())}),
                );
                emit(json!({"type":"status", "message":"DAC reconnected; continuing the run"}));
                Some(dac)
            }
            Err(e) => fail("open", format!("[{}] {e}", e.code())),
        }
    }
}

/// Waits until no device is attached at `key` any more.
fn wait_for_removal(
    context: &rusb::Context,
    key: &darwin_discovery::AttachmentKey,
    timeout: Duration,
    cancel: &AtomicBool,
) -> Result<(), String> {
    let deadline = Instant::now() + timeout;
    loop {
        if cancel.load(Ordering::Relaxed) {
            return Err("Cancelled while waiting for the DAC to be unplugged".into());
        }
        if Instant::now() >= deadline {
            return Err("Timed out waiting for the DAC to be unplugged".into());
        }
        let devices =
            darwin_discovery::snapshot(context).map_err(|e| format!("USB discovery: {e}"))?;
        if !devices.iter().any(|a| &a.evidence.key == key) {
            return Ok(());
        }
        thread::sleep(Duration::from_millis(300));
    }
}

/// Waits for a USB audio playback device that is not in `keys`. A device
/// that disappears leaves `keys`, so the same DAC replugged counts as new.
fn wait_for_attachment(
    c: &Capture,
    context: &rusb::Context,
    keys: &mut HashSet<darwin_discovery::AttachmentKey>,
    timeout: Duration,
    cancel: &AtomicBool,
) -> Result<darwin_discovery::Attachment, String> {
    let deadline = Instant::now() + timeout;
    let mut noted = HashSet::new();
    loop {
        if cancel.load(Ordering::Relaxed) {
            return Err("Cancelled while waiting for a DAC".into());
        }
        if Instant::now() >= deadline {
            return Err("Timed out waiting for a DAC".into());
        }
        let devices =
            darwin_discovery::snapshot(context).map_err(|e| format!("USB discovery: {e}"))?;
        let present: HashSet<_> = devices.iter().map(|a| a.evidence.key.clone()).collect();
        keys.retain(|key| present.contains(key));
        for device in &devices {
            if !keys.contains(&device.evidence.key)
                && device.evidence.audio_playback_interfaces.is_empty()
                && noted.insert(device.evidence.key.clone())
            {
                c.record("unclassified_new_usb_candidate", json!({
                    "summary":darwin_discovery::unselected_candidate_summary(device),
                    "decision":"not opened; no advertised standard audio playback interface",
                    "vendor_pcm":"vendor-specific PCM profiles are not released by this driver and are not selected"
                }));
            }
        }
        let mut candidates: Vec<_> = devices
            .into_iter()
            .filter(|a| {
                !keys.contains(&a.evidence.key) && !a.evidence.audio_playback_interfaces.is_empty()
            })
            .collect();
        if candidates.len() > 1 {
            c.record(
                "candidates",
                json!(candidates.iter().map(|a| &a.evidence).collect::<Vec<_>>()),
            );
            return Err(
                "Multiple new USB audio devices found; reconnect one DAC and start again".into(),
            );
        }
        if let Some(a) = candidates.pop() {
            return Ok(a);
        }
        thread::sleep(Duration::from_millis(300));
    }
}

fn run(
    c: &Capture,
    cancel: &AtomicBool,
    allow_capture: bool,
    policy: QuirkPolicy,
    device_lost: &AtomicBool,
) -> Result<(), String> {
    let context = rusb::Context::new().map_err(|e| format!("USB initialization: {e}"))?;
    let baseline =
        darwin_discovery::snapshot(&context).map_err(|e| format!("USB baseline: {e}"))?;
    let mut keys: HashSet<_> = baseline.iter().map(|a| a.evidence.key.clone()).collect();
    c.record(
        "baseline",
        json!({"device_count":keys.len(), "selection":"new USB audio playback attachment only"}),
    );
    emit(json!({"type":"waiting", "message":"Attach one USB DAC now"}));
    let attachment = wait_for_attachment(c, &context, &mut keys, Duration::from_secs(120), cancel)?;
    c.record("attachment", json!(attachment.evidence));
    let attached_key = attachment.evidence.key.clone();
    host_snapshot(
        c,
        "macos-ioreg-start.txt",
        "/usr/sbin/ioreg",
        &["-p", "IOUSB", "-l", "-w0"],
        cancel,
    );
    emit(json!({"type":"status", "message":"Reading USB descriptors"}));
    for record in darwin_discovery::descriptor_evidence(&attachment) {
        c.record(record.kind, record.value);
    }
    if cancel.load(Ordering::Relaxed) {
        return Err("Cancelled after descriptor capture".into());
    }
    emit(json!({"type":"status", "message":"Opening the attached DAC"}));
    let config = DacConfig {
        startup_volume: StartupVolume::Keep,
        quirk_policy: policy,
        hand_back: HandBack::Keep,
        require_hardware_volume: false,
        capture_feedback_trace: true,
        ..DacConfig::default()
    };
    c.record("open_options", json!({"probe_capture_inputs":true,"startup_volume":"keep", "hand_back":"keep", "require_hardware_volume":false, "allow_device_capture":allow_capture, "quirk_policy":format!("{policy:?}")}));
    let dac = Dac::open_darwin_with_capture_probe(attachment, config.clone(), allow_capture, true).map_err(|e| {
        if matches!(&e, usbdac_core::Error::DeviceLost | usbdac_core::Error::HostUsb { kind: usbdac_core::HostUsbFailureKind::DeviceLost, .. }) { device_lost.store(true, Ordering::Release); }
        let host_usb = match &e {
            usbdac_core::Error::HostUsb { operation, kind, detail } => json!({"operation":operation, "kind":format!("{kind:?}"), "detail":detail}),
            _ => serde_json::Value::Null,
        };
        c.record("open_error", json!({"scope":"driver", "error":format!("{e:?}"), "code":e.code(), "host_usb":host_usb}));
        format!("USB driver open or claim failed: {e}")
    })?;
    let replug = Replug {
        c,
        context: &context,
        config,
        allow_capture,
        cancel,
        vendor_id: dac.info().vendor_id,
        product_id: dac.info().product_id,
        key: Mutex::new(attached_key),
    };
    let (report, dac) = c.run_reconnecting(
        dac,
        RunOptions::default(),
        cancel,
        device_lost,
        &replug,
        |p| emit(json!({"type":"progress", "progress":p})),
    );
    // Keep the GUI and ZIP aligned with the shared suite's coverage accounting.
    // A mode with no admitted cases is distinct from one that was planned but
    // never exercised; neither is evidence of an audible result.
    if let Ok(value) = serde_json::to_value(&report) {
        if let Some(coverage) = value.get("mode_coverage") {
            c.record("mode_coverage", coverage.clone());
            for (key, label) in [("pcm", "PCM"), ("dop", "DoP"), ("native_dsd", "Native DSD")] {
                if let Some(mode) = coverage.get(key) {
                    let status = mode
                        .get("status")
                        .and_then(|v| v.as_str())
                        .unwrap_or("unknown");
                    let display = match status {
                        "no_admitted_cases" => "no admitted cases",
                        "not_exercised" => "planned, not exercised",
                        "partially_exercised" => "partially exercised",
                        "exercised" => "exercised",
                        _ => "coverage unavailable",
                    };
                    emit(
                        json!({"type":"status", "message":format!("{label}: {display} (planned {}, exercised {}, passed {})", mode["planned"], mode["exercised"], mode["passed"])}),
                    );
                }
            }
        }
    }
    if !report.fallback_results.is_empty() {
        let count = |status: &str| {
            report
                .fallback_results
                .iter()
                .filter(|item| item.get("status").and_then(|v| v.as_str()) == Some(status))
                .count()
        };
        emit(
            json!({"type":"status", "message":format!("Converted fallbacks: {} total. {} USB passed, {} failed, {} inconclusive, {} unavailable and {} stopped.", report.fallback_results.len(), count("passed_usb"), count("failed"), count("inconclusive"), count("no_fallback"), count("device_lost") + count("cancelled"))}),
        );
        let mut examples: Vec<_> = report.fallback_results.iter().collect();
        examples.sort_by_key(|item| match item.get("status").and_then(|v| v.as_str()) {
            Some("passed_usb" | "failed") => 0,
            Some("inconclusive" | "device_lost" | "cancelled") => 1,
            _ => 2,
        });
        for item in examples.into_iter().take(3) {
            let text = |key: &str| item.get(key).and_then(|v| v.as_str()).unwrap_or("unknown");
            let note = if text("trigger") == "dop_decoder_unconfirmed" {
                " (DoP decoder unobserved. Validator fallback policy.)"
            } else {
                ""
            };
            emit(
                json!({"type":"status", "message":format!("Fallback {}. Result {}. Source fidelity {}. Target USB {}{}", text("source_request"), text("status"), text("source_fidelity"), text("target_wire_integrity"), note)}),
            );
        }
        if report.fallback_results.len() > 3 {
            emit(
                json!({"type":"status", "message":"Further fallback details are in the archive."}),
            );
        }
    }
    let unexpected = report
        .admission_results
        .iter()
        .filter(|leg| leg.admission.as_deref() == Some("unexpected_admitted"))
        .count();
    let inconclusive = report
        .admission_results
        .iter()
        .filter(|leg| leg.admission.as_deref() == Some("inconclusive"))
        .count();
    emit(
        json!({"type":"status", "message":format!("Admission checks: {} attempted, {unexpected} unexpectedly admitted, {inconclusive} inconclusive.", report.admission_results.len())}),
    );
    let close = match dac {
        Some(dac) => dac.close(),
        None => Ok(()),
    };
    c.record("dac_close", json!({"result":format!("{close:?}")}));
    if !report.recoveries.is_empty() {
        let replugs = report
            .recoveries
            .iter()
            .filter(|r| r["outcome"] == "reconnected")
            .count();
        emit(
            json!({"type":"status", "message":format!("Device recoveries: {} ({} after a replug). The DAC stopped responding after these cases; see the report.", report.recoveries.len(), replugs)}),
        );
    }
    if report.termination_reason.as_deref() == Some("device_lost") {
        device_lost.store(true, Ordering::Release);
        c.record(
            "run_termination",
            json!({"reason":"device_lost", "source":"driver", "close":format!("{close:?}")}),
        );
        return Err("Selected DAC was lost during testing".into());
    }
    if let Err(e) = close {
        return Err(format!("DAC teardown: {e}"));
    }
    if report.termination_reason.as_deref() == Some("retirement_failed") {
        return Err("USB retirement failed during testing. Inspect diagnostics.".into());
    }
    if report.termination_reason.as_deref() == Some("device_unresponsive") {
        return Err(
            "The DAC stopped responding and was not reconnected. Inspect diagnostics.".into(),
        );
    }
    if report.cancelled {
        return Err("Cancelled during testing".into());
    }
    if let Some(e) = report.error {
        return Err(e);
    }
    let failures = report
        .legs
        .iter()
        .filter(|leg| leg.status != "passed_usb")
        .count();
    if failures > 0 {
        return Err(format!(
            "Run finished with {failures} failed or unverified legs; admission: {unexpected} unexpectedly admitted, {inconclusive} inconclusive; inspect diagnostics"
        ));
    }
    if unexpected > 0 || inconclusive > 0 {
        return Err(format!(
            "Admission findings: {unexpected} unexpectedly admitted, {inconclusive} inconclusive"
        ));
    }
    if report.status == "no_cases" {
        return Err(
            "No admitted exact playback cases were found. Inspect fallback results in diagnostics."
                .into(),
        );
    }
    if report.status != "passed_usb" {
        return Err(format!(
            "Run completed with findings ({}). Inspect diagnostics for exact and fallback results.",
            report.status
        ));
    }
    Ok(())
}
