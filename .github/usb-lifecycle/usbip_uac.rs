//! Loopback-only USB/IP UAC2 device. Build with `rustc --edition 2021 usbip_uac.rs`.
//! Protocol: https://www.kernel.org/doc/html/latest/usb/usbip_protocol.html
//! Descriptor layouts: https://github.com/torvalds/linux/blob/master/include/linux/usb/audio-v2.h
use std::collections::{BTreeMap, VecDeque};
use std::env;
use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const BUSID: &str = "1-1";
const MAX_BYTES: usize = 1 << 20;
const MAX_PACKETS: usize = 1024;
const DEVICE: [u8; 18] = [
    18, 1, 0, 2, 0xef, 2, 1, 64, 0x09, 0x12, 0xca, 0xda, 0, 1, 1, 2, 3, 1,
];
// Two interfaces; programmable SOF-synchronous clock ID 16; USB input terminal 1
// connects to speaker output terminal 2. EP 1 synchronous OUT, 48 bytes per 125 us.
const CONFIG: &[u8] = &[
    9, 2, 0, 0, 2, 1, 0, 0x80, 50, 8, 11, 0, 2, 1, 0, 0x20, 0, 9, 4, 0, 0, 0, 1, 1, 0x20, 0, 9,
    0x24, 1, 0, 2, 1, 46, 0, 0, 8, 0x24, 0x0a, 16, 7, 7, 0, 0, 17, 0x24, 2, 1, 1, 1, 0, 16, 2, 3,
    0, 0, 0, 0, 0, 0, 0, 12, 0x24, 3, 2, 1, 3, 0, 1, 16, 0, 0, 0, 9, 4, 1, 0, 0, 1, 2, 0x20, 0, 9,
    4, 1, 1, 1, 1, 2, 0x20, 0, 16, 0x24, 1, 1, 0, 1, 1, 0, 0, 0, 2, 3, 0, 0, 0, 0, 6, 0x24, 2, 1,
    2, 16, 7, 5, 1, 0x0d, 48, 0, 1, 8, 0x25, 1, 0, 0, 0, 0, 0,
];

fn rv_rates() -> Vec<u32> {
    env::var("RV_RATES")
        .ok()
        .map(|s| s.split(',').filter_map(|x| x.parse().ok()).collect())
        .unwrap_or_else(|| vec![48_000, 96_000])
}
fn rv_range() -> Option<(u32, u32, u32)> {
    let s = env::var("RV_RANGE").ok()?;
    let v: Vec<u32> = s.split(':').filter_map(|x| x.parse().ok()).collect();
    (v.len() == 3).then(|| (v[0], v[1], v[2]))
}
fn rv_supports(rate: u32) -> bool {
    match rv_range() {
        Some((min, max, res)) => {
            if res == 0 {
                rate == min
            } else {
                rate >= min && rate <= max && (rate - min) % res == 0
            }
        }
        None => rv_rates().contains(&rate),
    }
}
fn rv_range_reply() -> Vec<u8> {
    let mut v = Vec::new();
    match rv_range() {
        Some((min, max, res)) => {
            v.extend([1u8, 0]);
            v.extend(min.to_le_bytes());
            v.extend(max.to_le_bytes());
            v.extend(res.to_le_bytes());
        }
        None => {
            let rates = rv_rates();
            v.extend((rates.len() as u16).to_le_bytes());
            for rate in rates {
                v.extend(rate.to_le_bytes());
                v.extend(rate.to_le_bytes());
                v.extend(0u32.to_le_bytes());
            }
        }
    }
    v
}
// RV_SELECTOR=1 inserts a one-input Clock Selector 40 -> source 16 (XMOS-like).
fn rv_config0() -> Vec<u8> {
    let mut c = CONFIG.to_vec();
    if env::var("RV_SELECTOR").is_ok() {
        assert_eq!(&c[35..43], &[8, 0x24, 0x0a, 16, 7, 7, 0, 0]);
        assert_eq!(c[50], 16);
        assert_eq!(c[68], 16);
        c[50] = 40;
        c[68] = 40;
        c[32] += 8;
        c.splice(43..43, [8u8, 0x24, 0x0b, 40, 1, 16, 0x03, 0]);
    }
    c
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum Mode {
    Normal,
    BadCur,
    StaleCur,
    Badd,
    FullUac3,
    FullUac3Clock,
    Duplex,
    Retire,
    // DoP carrier DACs for resolve_playback: one stereo PCM alternate at 176.4 kHz.
    DopCarrier32,
    DopStereo24,
    // Grounding-fix devices (docs/design/grounding-fix-resolution-2026-11-28.md).
    // ISO-1: full-speed UAC1 asynchronous sink with a 3-byte 10.14 feedback endpoint.
    FsUac1AsyncFb3,
    // CLK-1: UAC2 clock source whose Sampling Frequency Control is read-only.
    Uac2FixedClock,
    // VOL-1: UAC1 08bb:2702 whose master volume is dead.
    Pcm2702Volume,
    // VOL-2: IT -> FU 5 -> headphones and IT -> FU 6 -> speaker.
    FanoutVolume,
    // VOL-2/F2: IT -> FU 5 -> line out and IT -> headphones with no unit.
    BareListenerVolume,
    // CAP-1/LIFE-1: UAC1 capture 046d:08e5 (GET_SAMPLE_RATE row) whose GET_CUR stalls.
    Uac1CaptureNoRateGet,
    // FMT-1: the 32-bit DoP carrier with paced OUT completions and real unlinks.
    DopSeek,
    // FMT-2: UAC1 0763:2003 with 16- and 24-bit PCM alternates on a big-endian wire.
    MaudioBe,
    // The full-UAC3 clock function with an ADC3 capture interface 2 on the same
    // clock 9 (UAC3 capture, duplex and the C residual). Its own configuration,
    // so the FullUac3Clock playback modes are unchanged.
    FullUac3Capture,
}

// Feature Unit IDs of the volume modes.
const PCM2702_FU: u8 = 3;
const FAN_FU_A: u8 = 5;
const FAN_FU_B: u8 = 6;
// 10.14 feedback for 48 kHz at full speed: 48 << 14, three bytes LE.
const FB_10_14_48K: [u8; 3] = [0x00, 0x00, 0x0c];
// Capture sample the CAP-1 device returns, LE.
const CAPTURE_SAMPLE: [u8; 2] = [0x34, 0x12];

fn duplex_configuration() -> Vec<u8> {
    let mut c = CONFIG.to_vec();
    c[4] = 4;
    c.extend([
        8, 11, 2, 2, 1, 0, 0x20, 0, 9, 4, 2, 0, 0, 1, 1, 0x20, 0, 9, 0x24, 1, 0, 2, 3, 46, 0, 0, 8,
        0x24, 0x0a, 17, 7, 7, 0, 0, 17, 0x24, 2, 1, 1, 2, 0, 17, 2, 3, 0, 0, 0, 0, 0, 0, 0, 12,
        0x24, 3, 2, 1, 1, 0, 1, 17, 0, 0, 0, 9, 4, 3, 0, 0, 1, 2, 0x20, 0, 9, 4, 3, 1, 1, 1, 2,
        0x20, 0, 16, 0x24, 1, 2, 0, 1, 1, 0, 0, 0, 2, 3, 0, 0, 0, 0, 6, 0x24, 2, 1, 2, 16, 7, 5,
        0x82, 0x0d, 24, 0, 1, 8, 0x25, 1, 0, 0, 0, 0, 0,
    ]);
    let len = c.len() as u16;
    c[2..4].copy_from_slice(&len.to_le_bytes());
    c
}
impl Mode {
    fn has_uac3(self) -> bool {
        matches!(
            self,
            Self::Badd | Self::FullUac3 | Self::FullUac3Clock | Self::FullUac3Capture
        )
    }
    /// The full-UAC3 functions whose clock 9 is programmable at 48 and 96 kHz
    /// and answers the RV_CLOCK_FAULT read-backs.
    fn clock_model(self) -> bool {
        matches!(self, Self::FullUac3Clock | Self::FullUac3Capture)
    }
    /// The VID:PID the device presents. The vendor identities select exact ALSA
    /// quirk rows and are used only inside the disposable test guest.
    fn identity(self) -> (u16, u16) {
        match self {
            Self::Pcm2702Volume => (0x08bb, 0x2702),
            Self::Uac1CaptureNoRateGet => (0x046d, 0x08e5),
            Self::MaudioBe => (0x0763, 0x2003),
            _ => (0x1209, 0xdaca),
        }
    }
    /// UAC1 devices, all presented at full speed.
    fn uac1(self) -> bool {
        matches!(
            self,
            Self::FsUac1AsyncFb3
                | Self::Pcm2702Volume
                | Self::Uac1CaptureNoRateGet
                | Self::MaudioBe
        )
    }
    /// wMaxPacketSize of the playback endpoint of a grounding mode alternate.
    fn grounding_out_max_packet(self, alt: u8) -> Option<usize> {
        match (self, alt) {
            (Self::FsUac1AsyncFb3 | Self::Pcm2702Volume | Self::MaudioBe, 1) => Some(196),
            (Self::MaudioBe, 2) => Some(294),
            (Self::Uac2FixedClock | Self::FanoutVolume | Self::BareListenerVolume, 1) => Some(48),
            _ => None,
        }
    }
    fn max_alt(self) -> u8 {
        if self == Self::MaudioBe {
            2
        } else {
            1
        }
    }
    /// (subslot bytes, bit resolution, wMaxPacketSize) of a DoP carrier mode.
    fn dop_carrier(self) -> Option<(u8, u8, u16)> {
        // 176.4 kHz at 125 us is up to 23 stereo frames per service interval.
        match self {
            Self::DopCarrier32 | Self::DopSeek => Some((4, 32, 23 * 8)),
            Self::DopStereo24 => Some((3, 24, 23 * 6)),
            _ => None,
        }
    }
}

// The UAC2 configuration with its one stereo alternate re-described as a 32- or
// 24-bit Type I PCM carrier (Frmts20 §2.3.1.6) whose endpoint fits 176.4 kHz.
fn dop_carrier_configuration(subslot: u8, bits: u8, max_packet: u16) -> Vec<u8> {
    let mut c = rv_config0();
    let format = c
        .windows(6)
        .position(|w| w == [6, 0x24, 2, 1, 2, 16])
        .expect("format type descriptor");
    c[format + 4] = subslot;
    c[format + 5] = bits;
    let endpoint = c
        .windows(6)
        .position(|w| w == [7, 5, 1, 0x0d, 48, 0])
        .expect("data endpoint");
    c[endpoint + 4..endpoint + 6].copy_from_slice(&max_packet.to_le_bytes());
    let len = c.len() as u16;
    c[2..4].copy_from_slice(&len.to_le_bytes());
    c
}

// ADC3 AC header, programmable internal clock, USB input and speaker output.
fn full_uac3_clock_configuration() -> Vec<u8> {
    let mut c = vec![
        9, 2, 0, 0, 2, 3, 0, 0x80, 50, 8, 11, 0, 2, 1, 1, 0x30, 0, 9, 4, 0, 0, 0, 1, 1, 0x30, 0,
        10, 0x24, 1, 1, 61, 0, 0, 0, 0, 0, 12, 0x24, 0x0b, 9, 3, 7, 0, 0, 0, 0, 0, 0, 20, 0x24, 2,
        1, 1, 1, 0, 9, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 19, 0x24, 3, 3, 1, 3, 0, 1, 9, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 9, 4, 1, 0, 0, 1, 2, 0x30, 0, 9, 4, 1, 1, 1, 1, 2, 0x30, 0, 23, 0x24,
        1, 1, 0, 0, 0, 0, 2, 0, 1, 0, 0, 0, 0, 0, 0, 0, 2, 16, 0, 0, 0, 7, 5, 1, 0x0d, 48, 0, 1,
        10, 0x25, 1, 0, 0, 0, 0, 0, 0, 0,
    ];
    let len = c.len() as u16;
    c[2..4].copy_from_slice(&len.to_le_bytes());
    c
}

// The full-UAC3 clock function plus capture: AudioControl interface 0 with
// clock 9, USB IT 1 -> speaker OT 3 (playback, interface 1 as before) and
// microphone IT 4 -> USB streaming OT 5 (capture, interface 2), both on clock
// 9 (ADC3 §4.5.2.1/4.5.2.2 terminals, 20 and 19 bytes; §4.7.2.1 AS_GENERAL,
// 23 bytes; §4.8.1.2 CS endpoint, 10 bytes). Interface 2 alternate 1 has a
// synchronous isochronous IN endpoint 0x82 carrying stereo S16 at up to
// 96 kHz (48 bytes per 125 us), cluster 2 as the playback path.
fn full_uac3_capture_configuration() -> Vec<u8> {
    let mut c = vec![
        9, 2, 0, 0, 3, 3, 0, 0x80, 50, 8, 11, 0, 3, 1, 1, 0x30, 0, 9, 4, 0, 0, 0, 1, 1, 0x30, 0,
    ];
    // AC header: total = 10 + 12 + 20 + 19 + 20 + 19 = 100.
    c.extend([10, 0x24, 1, 1, 100, 0, 0, 0, 0, 0]);
    c.extend([12, 0x24, 0x0b, 9, 3, 7, 0, 0, 0, 0, 0, 0]);
    c.extend([20, 0x24, 2, 1, 1, 1, 0, 9, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0]);
    c.extend([19, 0x24, 3, 3, 1, 3, 0, 1, 9, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
    c.extend([20, 0x24, 2, 4, 1, 2, 0, 9, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0]);
    c.extend([19, 0x24, 3, 5, 1, 1, 0, 4, 9, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
    for (interface, terminal, endpoint) in [(1u8, 1u8, 0x01u8), (2, 5, 0x82)] {
        c.extend([9, 4, interface, 0, 0, 1, 2, 0x30, 0]);
        c.extend([9, 4, interface, 1, 1, 1, 2, 0x30, 0]);
        c.extend([
            23, 0x24, 1, terminal, 0, 0, 0, 0, 2, 0, 1, 0, 0, 0, 0, 0, 0, 0, 2, 16, 0, 0, 0,
        ]);
        c.extend([7, 5, endpoint, 0x0d, 48, 0, 1]);
        c.extend([10, 0x25, 1, 0, 0, 0, 0, 0, 0, 0]);
    }
    finish_configuration(c)
}

fn finish_configuration(mut c: Vec<u8>) -> Vec<u8> {
    let len = c.len() as u16;
    c[2..4].copy_from_slice(&len.to_le_bytes());
    c
}

// UAC1 (Audio 1.0 §4.3): AudioControl interface 0 with a header naming
// streaming interface 1, the given terminals and units, then interface 1.
fn uac1_configuration(units: &[u8], streaming: &[u8]) -> Vec<u8> {
    let total = (9 + units.len()) as u16;
    let mut c = vec![9, 2, 0, 0, 2, 1, 0, 0x80, 50, 9, 4, 0, 0, 0, 1, 1, 0, 0];
    c.extend([9, 0x24, 1, 0x00, 0x01]);
    c.extend(total.to_le_bytes());
    c.extend([1, 1]);
    c.extend(units);
    c.extend([9, 4, 1, 0, 0, 1, 2, 0, 0]);
    c.extend(streaming);
    finish_configuration(c)
}

/// One UAC1 AudioStreaming alternate of interface 1 (Audio 1.0 §4.5, Frmts
/// §2.2.5): Type I PCM at discrete rates, a 9-byte isochronous data endpoint
/// with Sampling Frequency Control, and optionally the 3-byte explicit feedback
/// endpoint 0x81 of Audio 1.0 §3.7.2.2 (`(wMaxPacketSize, bRefresh)`).
#[allow(clippy::too_many_arguments)]
fn uac1_alternate(
    alt: u8,
    terminal_link: u8,
    channels: u8,
    subslot: u8,
    bits: u8,
    rates: &[u32],
    endpoint: u8,
    attributes: u8,
    max_packet: u16,
    feedback: Option<(u16, u8)>,
) -> Vec<u8> {
    let mut v = vec![9, 4, 1, alt, 1 + u8::from(feedback.is_some()), 1, 2, 0, 0];
    v.extend([7, 0x24, 1, terminal_link, 1, 1, 0]);
    v.extend([
        8 + 3 * rates.len() as u8,
        0x24,
        2,
        1,
        channels,
        subslot,
        bits,
        rates.len() as u8,
    ]);
    for rate in rates {
        v.extend(&rate.to_le_bytes()[..3]);
    }
    let synch = if feedback.is_some() { 0x81 } else { 0 };
    v.extend([9, 5, endpoint, attributes]);
    v.extend(max_packet.to_le_bytes());
    v.extend([1, 0, synch]);
    v.extend([7, 0x25, 1, 0x01, 0, 0, 0]);
    if let Some((feedback_max, refresh)) = feedback {
        v.extend([9, 5, 0x81, 0x01]);
        v.extend(feedback_max.to_le_bytes());
        v.extend([1, refresh, 0]);
    }
    v
}

// UAC1 USB streaming input terminal 1 (stereo) and output terminal 2 of `kind`.
const UAC1_USB_IT: [u8; 12] = [12, 0x24, 2, 1, 0x01, 0x01, 0, 2, 3, 0, 0, 0];
fn uac1_output_terminal(kind: u16, source: u8) -> Vec<u8> {
    let mut v = vec![9, 0x24, 3, 2];
    v.extend(kind.to_le_bytes());
    v.extend([0, source, 0]);
    v
}

// UAC2 Feature Unit (Audio 2.0 §4.7.2.8) with master mute and volume
// host-programmable (bmaControls(0) = 0x0f) on a stereo cluster.
fn uac2_master_feature_unit(id: u8, source: u8) -> [u8; 18] {
    [
        18, 0x24, 6, id, source, 0x0f, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
    ]
}
fn uac2_output_terminal(id: u8, kind: u16, source: u8) -> Vec<u8> {
    let mut v = vec![12, 0x24, 3, id];
    v.extend(kind.to_le_bytes());
    v.extend([0, source, 16, 0, 0, 0]);
    v
}

// The UAC2 configuration with its AudioControl topology replaced: clock 16 and
// USB input terminal 1 as before, then `units`, then the unchanged interface 1.
fn uac2_topology_configuration(units: &[u8]) -> Vec<u8> {
    assert_eq!(&CONFIG[26..35], &[9, 0x24, 1, 0, 2, 1, 46, 0, 0]);
    assert_eq!(&CONFIG[72..81], &[9, 4, 1, 0, 0, 1, 2, 0x20, 0]);
    let mut c = CONFIG[..26].to_vec();
    let total = (9 + 8 + 17 + units.len()) as u16;
    c.extend([9, 0x24, 1, 0, 2, 1]);
    c.extend(total.to_le_bytes());
    c.push(0);
    c.extend(&CONFIG[35..60]);
    c.extend(units);
    c.extend(&CONFIG[72..]);
    finish_configuration(c)
}

fn grounding_configuration(mode: Mode) -> Option<Vec<u8>> {
    Some(match mode {
        // Asynchronous OUT 0x01 at 48 kHz (up to 49 stereo S16 frames per 1 ms
        // frame) with feedback 0x81 declaring wMaxPacketSize 3, bRefresh 1.
        Mode::FsUac1AsyncFb3 => uac1_configuration(
            &[&UAC1_USB_IT[..], &uac1_output_terminal(0x0301, 1)].concat(),
            &uac1_alternate(1, 1, 2, 2, 16, &[48_000], 0x01, 0x05, 196, Some((3, 1))),
        ),
        // PCM2702 layout (ALSA mixer_maps.c linex_map: "FU: master volume -
        // left / right / mute"): master mute+volume, left and right volume.
        Mode::Pcm2702Volume => uac1_configuration(
            &[
                &UAC1_USB_IT[..],
                &[10, 0x24, 6, PCM2702_FU, 1, 1, 0x03, 0x02, 0x02, 0],
                &uac1_output_terminal(0x0301, PCM2702_FU),
            ]
            .concat(),
            &uac1_alternate(1, 1, 2, 2, 16, &[48_000], 0x01, 0x09, 196, None),
        ),
        Mode::MaudioBe => uac1_configuration(
            &[&UAC1_USB_IT[..], &uac1_output_terminal(0x0301, 1)].concat(),
            &[
                uac1_alternate(1, 1, 2, 2, 16, &[48_000], 0x01, 0x09, 196, None),
                uac1_alternate(2, 1, 2, 3, 24, &[48_000], 0x01, 0x09, 294, None),
            ]
            .concat(),
        ),
        // Microphone input terminal 1 -> USB streaming output terminal 2; one
        // mono S16 asynchronous IN endpoint 0x82 at 16, 32 or 48 kHz.
        Mode::Uac1CaptureNoRateGet => uac1_configuration(
            &[
                &[12, 0x24, 2, 1, 0x01, 0x02, 0, 1, 0, 0, 0, 0][..],
                &[9, 0x24, 3, 2, 0x01, 0x01, 0, 1, 0],
            ]
            .concat(),
            &uac1_alternate(
                1,
                2,
                1,
                2,
                16,
                &[16_000, 32_000, 48_000],
                0x82,
                0x05,
                100,
                None,
            ),
        ),
        // Clock 16: internal fixed (bmAttributes D1..0 = 0b01), frequency
        // read-only and validity read-only (bmControls = 0b0101, Audio 2.0
        // §4.7.2.1 Table 4-6).
        Mode::Uac2FixedClock => {
            let mut c = CONFIG.to_vec();
            assert_eq!(&c[35..41], &[8, 0x24, 0x0a, 16, 7, 7]);
            c[39] = 0x01;
            c[40] = 0x05;
            finish_configuration(c)
        }
        Mode::FanoutVolume => uac2_topology_configuration(
            &[
                &uac2_master_feature_unit(FAN_FU_A, 1)[..],
                &uac2_master_feature_unit(FAN_FU_B, 1),
                &uac2_output_terminal(10, 0x0302, FAN_FU_A),
                &uac2_output_terminal(11, 0x0301, FAN_FU_B),
            ]
            .concat(),
        ),
        Mode::BareListenerVolume => uac2_topology_configuration(
            &[
                &uac2_master_feature_unit(FAN_FU_A, 1)[..],
                &uac2_output_terminal(10, 0x0603, FAN_FU_A),
                &uac2_output_terminal(11, 0x0302, 1),
            ]
            .concat(),
        ),
        _ => return None,
    })
}

fn configuration(index: u8) -> Option<Vec<u8>> {
    let mut c = match index {
        0 => rv_config0(),
        1 => vec![
            9, 2, 0, 0, 2, 2, 0, 0x80, 50, 8, 11, 0, 2, 1, 0x22, 0x30, 0, 9, 4, 0, 0, 0, 1, 1,
            0x30, 0, 9, 4, 1, 0, 0, 1, 2, 0x30, 0, 9, 4, 1, 1, 2, 1, 2, 0x30, 0, 7, 5, 1, 0x05,
            196, 0, 4, 7, 5, 0x81, 0x11, 4, 0, 4, 9, 4, 1, 2, 2, 1, 2, 0x30, 0, 7, 5, 1, 0x05, 38,
            1, 4, 7, 5, 0x81, 0x11, 4, 0, 4,
        ],
        2 => vec![
            9, 2, 0, 0, 2, 3, 0, 0x80, 50, 8, 11, 0, 2, 1, 1, 0x30, 0, 9, 4, 0, 0, 0, 1, 1, 0x30,
            0, 10, 0x24, 1, 1, 109, 0, 0, 0, 0, 0, 12, 0x24, 0x0b, 9, 1, 7, 0, 0, 0, 0, 0, 0, 20,
            0x24, 2, 1, 1, 1, 0, 9, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 20, 0x24, 2, 4, 1, 2, 0, 9,
            0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 13, 0x24, 6, 8, 2, 1, 4, 3, 0, 0, 0, 0, 0, 19,
            0x24, 3, 3, 1, 3, 0, 8, 9, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 15, 0x24, 0x10, 10, 0x58,
            0x02, 0x70, 0x17, 4, 1, 4, 8, 3, 0, 0, 9, 4, 1, 0, 0, 1, 2, 0x30, 0, 9, 4, 1, 1, 2, 1,
            2, 0x30, 0, 23, 0x24, 1, 1, 0, 0, 0, 0, 2, 0, 1, 0, 0, 0, 0, 0, 0, 0, 2, 16, 0, 0, 0,
            7, 5, 1, 0x05, 196, 0, 4, 10, 0x25, 1, 0, 0, 0, 0, 0, 0, 0, 7, 5, 0x81, 0x11, 4, 0, 4,
        ],
        _ => return None,
    };
    let len = c.len() as u16;
    c[2..4].copy_from_slice(&len.to_le_bytes());
    Some(c)
}
const CLUSTER: [u8; 25] = [
    25, 0, 0x26, 0, 2, 0, 2, 6, 0, 0x20, 0, 2, 0, 3, 0, 0xff, 6, 0, 0x20, 0, 3, 0, 3, 0, 0xff,
];
struct Device {
    mode: Mode,
    rate: u32,
    old_rate: u32,
    config: u8,
    alt: u8,
    power: u8,
    selector: u8,
    mute: u8,
    volume: [i16; 2],
    capture_alt: u8,
    capture_rate: u32,
    shared: Arc<Mutex<Retirement>>,
}
#[derive(Default)]
struct Retirement {
    armed: bool,
    held_submit: Option<u32>,
    held_unlink: Option<u32>,
    capture_fault: bool,
    mixed_capture: bool,
    active: bool,
    release_pending: bool,
    writer: Option<Arc<Mutex<TcpStream>>>,
    rate_sets: Vec<u32>,
    alt_writes: Vec<u8>,
    power_writes: Vec<u8>,
    selector_writes: Vec<u8>,
    selector_current: u8,
    // FullUac3Capture: clock 9 has taken a SET_CUR (RV_UNREAD_ORIGINAL).
    clock_set: bool,
    // Playback interface 1 SET_INTERFACE and clock 16 SET_CUR writes in bus order.
    sequence: Vec<String>,
    out_submits: u64,
    out_completions: u64,
    unlinks: u64,
    grounding: Grounding,
    // DopSeek: OUT URBs the fixture has accepted but not yet "played", in bus order.
    paced: VecDeque<Paced>,
    pace_clock: Option<Instant>,
}

/// An OUT URB held until its bus time has passed, so that an unlink can
/// genuinely cancel it before the device consumes it.
struct Paced {
    seq: u32,
    due: Instant,
    reply: Vec<u8>,
    frames: Vec<u8>,
}

/// One DoP URB as the device saw it: the marker of its first frame, the marker
/// its next frame should carry, and whether Linux reports it cancelled.
#[derive(Clone, Copy, Debug)]
struct DopUrb {
    first: Option<u8>,
    next: Option<u8>,
    // The device consumed it.
    played: bool,
    // Linux gives it back cancelled: removed by an unlink before the device
    // consumed it, or consumed but reached by an unlink first, which
    // usb_hcd_giveback_urb still reports as unlinked (-ECONNRESET).
    reported_cancelled: bool,
    // Its first frame repeated the marker the device had just played.
    starts_with_repeat: bool,
}
impl DopUrb {
    fn of(frames: &[u8], played: bool) -> Self {
        let marker = |frame: &[u8]| Some(frame[3]).filter(|m| matches!(m, 0x05 | 0xfa));
        Self {
            first: frames.chunks_exact(8).next().and_then(marker),
            next: frames
                .chunks_exact(8)
                .last()
                .and_then(marker)
                .map(|m| m ^ 0xff),
            played,
            reported_cancelled: !played,
            starts_with_repeat: false,
        }
    }
}

/// The FMT-1 audit of one run, computed from every URB's final fate.
#[derive(Debug, Default, PartialEq)]
struct DopVerdict {
    restarts: u64,
    wrong_restarts: Vec<u32>,
    residual_repeats: u64,
    unexplained_repeats: Vec<u32>,
}

/// What the grounding-fix devices observed at the USB boundary.
#[derive(Default)]
struct Grounding {
    // ISO-1: requested length of every feedback iso packet the kernel accepted.
    feedback_lengths: BTreeMap<usize, u64>,
    // UAC1 endpoint SAMPLING_FREQ_CONTROL SET_CUR rates and GET_CUR count.
    endpoint_sets: Vec<u32>,
    endpoint_gets: u64,
    // Feature Unit state keyed by (unit, channel) and every SET_CUR in order.
    volume: BTreeMap<(u8, u8), i16>,
    mute: BTreeMap<(u8, u8), u8>,
    volume_writes: Vec<(u8, u8, i16)>,
    mute_writes: Vec<(u8, u8, u8)>,
    // FMT-1: DoP marker audit over the frames that reached the device.
    dop_frames: u64,
    dop_invalid: u64,
    dop_repeats: u64,
    dop_first_repeat: Option<u64>,
    dop_last: Option<u8>,
    // DoP URBs by USB/IP seqnum (submission order) and the seqnums of the
    // unlink commands, which vhci_hcd draws from the same counter: the first
    // URB after a flush's unlinks is its restart.
    dop_urbs: BTreeMap<u32, DopUrb>,
    dop_unlink_cmds: Vec<u32>,
    dop_repeat_inside: u64,
    dop_late_unlinks: u64,
    dop_played_urbs: u64,
    dop_cancelled_urbs: u64,
    dop_cancelled_frames: u64,
    // FMT-2: per alternate, frames that are [big-endian, little-endian, zero, other].
    pcm: BTreeMap<u8, [u64; 4]>,
    capture_packets: u64,
    // CLK-1 second phase: RANGE also lists 96 kHz; the read-only clock stays at 48 kHz.
    range_widened: bool,
}

impl Grounding {
    fn clear_log(&mut self) {
        let (volume, mute) = (
            std::mem::take(&mut self.volume),
            std::mem::take(&mut self.mute),
        );
        *self = Grounding {
            volume,
            mute,
            range_widened: self.range_widened,
            ..Grounding::default()
        };
    }
    /// An URB the device consumed. DoP v1.1 on the 32-bit stereo carrier:
    /// each LE subslot is [pad, DSD, DSD, marker] and both channels carry the
    /// frame's marker, alternating 0x05/0xFA.
    fn audit_dop(&mut self, frames: &[u8], seq: u32) {
        let mut urb = DopUrb::of(frames, true);
        for (index, frame) in frames.chunks_exact(8).enumerate() {
            self.dop_frames += 1;
            let (left, right) = (frame[3], frame[7]);
            if left != right || !matches!(left, 0x05 | 0xfa) {
                self.dop_invalid += 1;
                continue;
            }
            if self.dop_last == Some(left) {
                self.dop_repeats += 1;
                self.dop_first_repeat.get_or_insert(self.dop_frames);
                if index == 0 {
                    urb.starts_with_repeat = true;
                } else {
                    self.dop_repeat_inside += 1;
                }
            }
            self.dop_last = Some(left);
        }
        self.remember_dop(seq, urb);
    }
    fn remember_dop(&mut self, seq: u32, urb: DopUrb) {
        self.dop_urbs.insert(seq, urb);
        while self.dop_urbs.len() > 8192 {
            self.dop_urbs.pop_first();
        }
    }
    /// An URB an unlink removed before the device consumed it.
    fn cancel_dop(&mut self, seq: u32, frames: &[u8]) {
        self.remember_dop(seq, DopUrb::of(frames, false));
    }
    /// An unlink command; one that reaches a consumed URB makes Linux report
    /// that URB cancelled anyway.
    fn unlink_dop(&mut self, command: u32, target: u32) {
        self.dop_unlink_cmds.push(command);
        if let Some(urb) = self.dop_urbs.get_mut(&target) {
            if urb.played && !urb.reported_cancelled {
                urb.reported_cancelled = true;
                self.dop_late_unlinks += 1;
            }
        }
    }
    /// Checks every restart after a cancelling flush against the rule the
    /// driver documents (transport/dop_phase.rs phase_after_flush): continue
    /// from the first transfer reported cancelled, or from the last one
    /// reported played that was submitted after it. A repeat at such a
    /// restart is the accepted residual of ruling 20 (a consumed transfer that
    /// Linux reports cancelled counts as not played); any other repeat breaks
    /// the marker sequence on the wire.
    fn dop_verdict(&self) -> DopVerdict {
        let mut verdict = DopVerdict::default();
        let mut pending: Vec<(u32, DopUrb)> = Vec::new();
        let mut previous: Option<u32> = None;
        for (&seq, urb) in &self.dop_urbs {
            let after_unlinks = previous.is_some_and(|p| {
                self.dop_unlink_cmds
                    .iter()
                    .any(|command| p < *command && *command < seq)
            });
            let mut explained = false;
            if after_unlinks {
                if let Some(&(first_seq, first)) =
                    pending.iter().find(|(_, u)| u.reported_cancelled)
                {
                    verdict.restarts += 1;
                    let expected = pending
                        .iter()
                        .rev()
                        .find(|(s, u)| *s > first_seq && !u.reported_cancelled)
                        .map_or(first.first, |(_, u)| u.next);
                    if urb.first != expected {
                        verdict.wrong_restarts.push(seq);
                    } else {
                        explained = urb.starts_with_repeat;
                    }
                }
                pending.clear();
            }
            if urb.starts_with_repeat {
                if explained {
                    verdict.residual_repeats += 1;
                } else {
                    verdict.unexplained_repeats.push(seq);
                }
            }
            pending.push((seq, *urb));
            previous = Some(seq);
        }
        verdict
    }
    // FMT-2 test signal: left 0x1234 / 0x123456, right 0x5678 / 0x789abc.
    fn classify_pcm(&mut self, alt: u8, bytes: &[u8]) {
        let (stride, be, le): (usize, &[u8], &[u8]) = match alt {
            1 => (4, &[0x12, 0x34, 0x56, 0x78], &[0x34, 0x12, 0x78, 0x56]),
            _ => (
                6,
                &[0x12, 0x34, 0x56, 0x78, 0x9a, 0xbc],
                &[0x56, 0x34, 0x12, 0xbc, 0x9a, 0x78],
            ),
        };
        let counts = self.pcm.entry(alt).or_default();
        for frame in bytes.chunks_exact(stride) {
            let class = if frame == be {
                0
            } else if frame == le {
                1
            } else if frame.iter().all(|b| *b == 0) {
                2
            } else {
                3
            };
            counts[class] += 1;
        }
    }
    fn report(&self) -> String {
        let join = |items: Vec<String>| items.join(",");
        let verdict = self.dop_verdict();
        format!(
            "fb_lengths={};endpoint_sets={};endpoint_gets={};volume={};mute={};volume_writes={};mute_writes={};dop_frames={};dop_invalid={};dop_repeats={};dop_first_repeat={};dop_repeats_residual={};dop_repeats_unexplained={};dop_repeats_inside={};dop_restarts={};dop_restarts_wrong={};dop_late_unlinks={};dop_played_urbs={};dop_cancelled_urbs={};dop_cancelled_frames={};pcm={};capture_packets={}",
            join(self.feedback_lengths.iter().map(|(l, n)| format!("{l}:{n}")).collect()),
            join(self.endpoint_sets.iter().map(u32::to_string).collect()),
            self.endpoint_gets,
            join(self.volume.iter().map(|((u, c), v)| format!("{u}.{c}:{v}")).collect()),
            join(self.mute.iter().map(|((u, c), v)| format!("{u}.{c}:{v}")).collect()),
            join(self.volume_writes.iter().map(|(u, c, v)| format!("{u}.{c}:{v}")).collect()),
            join(self.mute_writes.iter().map(|(u, c, v)| format!("{u}.{c}:{v}")).collect()),
            self.dop_frames,
            self.dop_invalid,
            self.dop_repeats,
            self.dop_first_repeat.map_or("none".to_string(), |n| n.to_string()),
            verdict.residual_repeats,
            join(verdict.unexplained_repeats.iter().map(u32::to_string).collect()),
            self.dop_repeat_inside,
            verdict.restarts,
            join(verdict.wrong_restarts.iter().map(u32::to_string).collect()),
            self.dop_late_unlinks,
            self.dop_played_urbs,
            self.dop_cancelled_urbs,
            self.dop_cancelled_frames,
            join(self.pcm.iter().map(|(a, c)| format!("{a}:{}/{}/{}/{}", c[0], c[1], c[2], c[3])).collect()),
            self.capture_packets,
        )
    }
}
impl Retirement {
    fn status(&self) -> u8 {
        u8::from(self.armed)
            | (u8::from(self.held_submit.is_some()) << 1)
            | (u8::from(self.held_unlink.is_some()) << 2)
            | (u8::from(self.capture_fault) << 3)
            | (u8::from(self.active) << 4)
    }
    fn release(&mut self) -> io::Result<()> {
        let seq = self.held_unlink.ok_or_else(|| invalid("no held unlink"))?;
        let writer = self
            .writer
            .as_ref()
            .ok_or_else(|| invalid("no imported device"))?;
        let mut reply = Vec::with_capacity(48);
        put32(&mut reply, 4);
        put32(&mut reply, seq);
        reply.extend([0; 12]);
        put32(&mut reply, -104i32 as u32);
        reply.extend([0; 24]);
        writer.lock().unwrap().write_all(&reply)?;
        self.armed = false;
        self.held_submit = None;
        self.held_unlink = None;
        Ok(())
    }
}
impl Device {
    #[cfg(test)]
    fn new(mode: Mode) -> Self {
        Self::with_shared(mode, Arc::new(Mutex::new(Retirement::default())))
    }
    fn with_shared(mode: Mode, shared: Arc<Mutex<Retirement>>) -> Self {
        {
            let mut state = shared.lock().unwrap();
            let g = &mut state.grounding;
            match mode {
                // PCM2702 at full scale on every channel.
                Mode::Pcm2702Volume => {
                    for channel in 0..=2 {
                        g.volume.insert((PCM2702_FU, channel), 0);
                    }
                    g.mute.insert((PCM2702_FU, 0), 0);
                }
                // Fan-out: headphone unit at 0 dB, speaker unit at -6 dB.
                Mode::FanoutVolume | Mode::BareListenerVolume => {
                    g.volume.insert((FAN_FU_A, 0), 0);
                    g.mute.insert((FAN_FU_A, 0), 0);
                    if mode == Mode::FanoutVolume {
                        g.volume.insert((FAN_FU_B, 0), -6 * 256);
                        g.mute.insert((FAN_FU_B, 0), 0);
                    }
                }
                _ => {}
            }
        }
        Self {
            mode,
            rate: 48_000,
            old_rate: 48_000,
            config: 0,
            alt: 0,
            power: 0,
            selector: 1,
            mute: 0,
            volume: [0, 0],
            capture_alt: 0,
            capture_rate: 48_000,
            shared,
        }
    }
    /// Class requests of the grounding-fix devices; `None` leaves the request to
    /// the shared handler.
    fn grounding_control(
        &mut self,
        typ: u8,
        req: u8,
        value: u16,
        index: u16,
        data: &[u8],
    ) -> Option<Result<Vec<u8>, ()>> {
        let mode = self.mode;
        let endpoint = if mode == Mode::Uac1CaptureNoRateGet {
            0x82
        } else {
            0x01
        };
        let unit = (index >> 8) as u8;
        let channel = value as u8;
        let selector = value >> 8;
        let fanout_unit = matches!(mode, Mode::FanoutVolume | Mode::BareListenerVolume)
            && index as u8 == 0
            && (unit == FAN_FU_A || (unit == FAN_FU_B && mode == Mode::FanoutVolume))
            && channel <= 2;
        let pcm2702_unit =
            mode == Mode::Pcm2702Volume && index == u16::from(PCM2702_FU) << 8 && channel <= 2;
        let mut state = self.shared.lock().unwrap();
        let g = &mut state.grounding;
        Some(match (typ, req, selector) {
            // CLK-1: once widened, clock 16's RANGE lists 48 and 96 kHz while its
            // read-only SAM_FREQ control keeps reporting 48 kHz.
            (0xa1, 2, 1) if mode == Mode::Uac2FixedClock && index == 0x1000 && g.range_widened => {
                let mut v = vec![2, 0];
                for rate in [48_000u32, 96_000] {
                    v.extend(rate.to_le_bytes());
                    v.extend(rate.to_le_bytes());
                    v.extend(0u32.to_le_bytes());
                }
                Ok(v)
            }
            // UAC1 interface 1 SET_INTERFACE (alternates 1..=max_alt).
            (0x01, 11, _) if mode.uac1() && index == 1 && self.config != 0 => {
                if value > u16::from(mode.max_alt()) {
                    return Some(Err(()));
                }
                self.alt = value as u8;
                state.active = self.alt != 0;
                if state.alt_writes.len() < 256 {
                    state.alt_writes.push(self.alt);
                }
                eprintln!("SET_INTERFACE alt={}", self.alt);
                Ok(vec![])
            }
            // Audio 1.0 §5.2.3.2.3.1: endpoint SAMPLING_FREQ_CONTROL, 3-byte LE.
            (0x22, 1, 1) if mode.uac1() && index as u8 == endpoint && data.len() == 3 => {
                let rate = u32::from_le_bytes([data[0], data[1], data[2], 0]);
                if g.endpoint_sets.len() < 256 {
                    g.endpoint_sets.push(rate);
                }
                let supported = if mode == Mode::Uac1CaptureNoRateGet {
                    [16_000, 32_000, 48_000].contains(&rate)
                } else {
                    rate == 48_000
                };
                eprintln!(
                    "UAC1 SET_CUR endpoint={endpoint:#04x} rate={rate} supported={supported}"
                );
                if !supported {
                    return Some(Err(()));
                }
                self.rate = rate;
                Ok(vec![])
            }
            (0xa2, 0x81, 1) if mode.uac1() && index as u8 == endpoint => {
                g.endpoint_gets += 1;
                if mode == Mode::Uac1CaptureNoRateGet {
                    eprintln!("UAC1 GET_CUR endpoint={endpoint:#04x} STALL");
                    return Some(Err(()));
                }
                Ok(self.rate.to_le_bytes()[..3].to_vec())
            }
            // VOL-1: UAC1 Feature Unit 3. GET_CUR/MIN/MAX/RES of volume.
            (0xa1, 0x81..=0x84, 2) if pcm2702_unit => {
                let raw = match req {
                    0x81 => *g.volume.get(&(unit, channel)).unwrap_or(&0),
                    0x82 => -80 * 256,
                    0x83 => 0,
                    _ => 256,
                };
                Ok(raw.to_le_bytes().to_vec())
            }
            (0x21, 1, 2) if pcm2702_unit && data.len() == 2 => {
                let raw = i16::from_le_bytes([data[0], data[1]]);
                g.volume_writes.push((unit, channel, raw));
                // The PCM2702's master volume control has no effect
                // (ALSA mixer.c: "disable non-functional volume control").
                if channel != 0 {
                    g.volume.insert((unit, channel), raw);
                }
                eprintln!("UAC1 FU{unit} SET_CUR volume channel={channel} raw={raw}");
                Ok(vec![])
            }
            (0xa1, 0x81, 1) if pcm2702_unit && channel == 0 => {
                Ok(vec![*g.mute.get(&(unit, 0)).unwrap_or(&0)])
            }
            (0x21, 1, 1) if pcm2702_unit && channel == 0 && data.len() == 1 && data[0] <= 1 => {
                g.mute_writes.push((unit, 0, data[0]));
                g.mute.insert((unit, 0), data[0]);
                Ok(vec![])
            }
            // VOL-2: UAC2 Feature Units with master mute and volume.
            (0xa1, 1, 2) if fanout_unit && channel == 0 => Ok(g
                .volume
                .get(&(unit, 0))
                .copied()
                .unwrap_or(0)
                .to_le_bytes()
                .to_vec()),
            (0xa1, 2, 2) if fanout_unit && channel == 0 => {
                // One subrange: -80 dB to 0 dB in 1 dB steps (1/256 dB units).
                let mut v = vec![1, 0];
                for n in [-80i16 * 256, 0, 256] {
                    v.extend(n.to_le_bytes());
                }
                Ok(v)
            }
            (0x21, 1, 2) if fanout_unit && channel == 0 && data.len() == 2 => {
                let raw = i16::from_le_bytes([data[0], data[1]]);
                g.volume_writes.push((unit, 0, raw));
                g.volume.insert((unit, 0), raw);
                eprintln!("UAC2 FU{unit} SET_CUR volume raw={raw}");
                Ok(vec![])
            }
            (0xa1, 1, 1) if fanout_unit && channel == 0 => {
                Ok(vec![*g.mute.get(&(unit, 0)).unwrap_or(&0)])
            }
            (0x21, 1, 1) if fanout_unit && channel == 0 && data.len() == 1 && data[0] <= 1 => {
                g.mute_writes.push((unit, 0, data[0]));
                g.mute.insert((unit, 0), data[0]);
                Ok(vec![])
            }
            _ => return None,
        })
    }
    fn control(&mut self, s: [u8; 8], data: &[u8]) -> Result<Vec<u8>, ()> {
        let (typ, req) = (s[0], s[1]);
        let value = u16::from_le_bytes([s[2], s[3]]);
        let index = u16::from_le_bytes([s[4], s[5]]);
        let len = u16::from_le_bytes([s[6], s[7]]) as usize;
        if let Some(result) = self.grounding_control(typ, req, value, index, data) {
            return result.map(|mut v| {
                v.truncate(len);
                v
            });
        }
        let mut result = match (typ, req, value, index) {
            (0x80, 6, 0x0100, _) => device_descriptor(self.mode),
            (0x80, 6, v @ 0x0200..=0x0202, _) if v == 0x0200 || self.mode.has_uac3() => {
                if let (0x0200, Some(c)) = (v, grounding_configuration(self.mode)) {
                    c
                } else if v == 0x0202 && self.mode == Mode::FullUac3Clock {
                    full_uac3_clock_configuration()
                } else if v == 0x0202 && self.mode == Mode::FullUac3Capture {
                    full_uac3_capture_configuration()
                } else if v == 0x0200 && self.mode == Mode::Duplex {
                    duplex_configuration()
                } else if let (0x0200, Some((subslot, bits, max_packet))) =
                    (v, self.mode.dop_carrier())
                {
                    dop_carrier_configuration(subslot, bits, max_packet)
                } else {
                    configuration(v as u8).ok_or(())?
                }
            }
            (0x80, 6, 0x0300, _) => vec![4, 3, 0x09, 0x04],
            (0x80, 6, v, _) if v >> 8 == 3 && (1..=3).contains(&(v as u8)) => {
                let text = match v as u8 {
                    1 => "Synthetic",
                    2 => "USB/IP UAC2",
                    _ => "lifecycle-1",
                };
                let mut v = vec![(2 + text.len() * 2) as u8, 3];
                for c in text.encode_utf16() {
                    v.extend(c.to_le_bytes());
                }
                v
            }
            (0x00, 5, _, 0) => vec![], // SET_ADDRESS is managed by vhci.
            (0x00, 9, 0..=3, 0) if value <= 1 || self.mode.has_uac3() => {
                self.config = value as u8;
                self.alt = 0;
                self.shared.lock().unwrap().active = false;
                self.capture_alt = 0;
                self.power = 0;
                self.selector = 1;
                vec![]
            }
            (0x80, 8, 0, 0) => vec![self.config],
            (0x80, 0, 0, 0) => vec![0, 0],
            (0x81, 0, 0, 0..=1) => vec![0, 0],
            (0x81, 0, 0, 2..=3) if self.mode == Mode::Duplex => vec![0, 0],
            (0x81, 0, 0, 2) if self.mode == Mode::FullUac3Capture => vec![0, 0],
            (0x82, 0, 0, 1) => vec![0, 0],
            (0x01, 11, 0..=2, 1) if self.config != 0 && (value <= 1 || self.config == 2) => {
                self.alt = value as u8;
                let mut shared = self.shared.lock().unwrap();
                shared.active = self.alt == 1;
                if shared.alt_writes.len() < 256 {
                    shared.alt_writes.push(self.alt);
                }
                if shared.sequence.len() < 256 {
                    shared.sequence.push(format!("alt{}", self.alt));
                }
                eprintln!("SET_INTERFACE alt={}", self.alt);
                vec![]
            }
            (0x81, 10, 0, 1) if self.config != 0 => vec![self.alt],
            (0x01, 11, 0..=1, 3) if self.mode == Mode::Duplex && self.config == 1 => {
                self.capture_alt = value as u8;
                eprintln!("SET_INTERFACE capture_alt={}", self.capture_alt);
                vec![]
            }
            (0x81, 10, 0, 3) if self.mode == Mode::Duplex && self.config == 1 => {
                vec![self.capture_alt]
            }
            (0x01, 11, 0..=1, 2) if self.mode == Mode::FullUac3Capture && self.config == 3 => {
                self.capture_alt = value as u8;
                eprintln!("SET_INTERFACE capture_alt={}", self.capture_alt);
                vec![]
            }
            (0x81, 10, 0, 2) if self.mode == Mode::FullUac3Capture && self.config == 3 => {
                vec![self.capture_alt]
            }
            (0x40, 0x5a, 1, 0) if matches!(self.mode, Mode::Duplex | Mode::Retire) && len == 0 => {
                let mut state = self.shared.lock().unwrap();
                if state.held_submit.is_some() {
                    return Err(());
                }
                state.armed = true;
                state.capture_fault = false;
                vec![]
            }
            (0x40, 0x5a, 2, 0) if matches!(self.mode, Mode::Duplex | Mode::Retire) && len == 0 => {
                let mut state = self.shared.lock().unwrap();
                if state.held_submit.is_some() && state.held_unlink.is_none() {
                    return Err(());
                }
                state.armed = false;
                state.release_pending = state.held_unlink.is_some();
                vec![]
            }
            (0xc0, 0x5a, 0, 0) if matches!(self.mode, Mode::Duplex | Mode::Retire) && len == 1 => {
                vec![self.shared.lock().unwrap().status() & 0x0f]
            }
            (0xa1, 1, 0x0100, 0x1102) if self.mode == Mode::Duplex => {
                self.capture_rate.to_le_bytes().to_vec()
            }
            (0xa1, 1, 0x0200, 0x1102) if self.mode == Mode::Duplex => vec![1],
            (0xa1, 2, 0x0100, 0x1102) if self.mode == Mode::Duplex => {
                let mut v = vec![1, 0];
                v.extend(48_000u32.to_le_bytes());
                v.extend(48_000u32.to_le_bytes());
                v.extend(0u32.to_le_bytes());
                v
            }
            (0x21, 1, 0x0100, 0x1102)
                if self.mode == Mode::Duplex && data == 48_000u32.to_le_bytes() =>
            {
                self.capture_rate = 48_000;
                vec![]
            }
            (0xa1, 6, 2, 0) if self.config == 3 => CLUSTER.to_vec(),
            (0xa1, 1, 0x0100, 0x0200) if self.config == 2 => vec![self.mute],
            (0x21, 1, 0x0100, 0x0200) if self.config == 2 && data.len() == 1 && data[0] <= 1 => {
                self.mute = data[0];
                vec![]
            }
            (0xa1, 1, v @ 0x0201..=0x0202, 0x0200) if self.config == 2 => self.volume
                [usize::from((v & 0xff) - 1)]
            .to_le_bytes()
            .to_vec(),
            (0x21, 1, v @ 0x0201..=0x0202, 0x0200) if self.config == 2 && data.len() == 2 => {
                self.volume[usize::from((v & 0xff) - 1)] = i16::from_le_bytes([data[0], data[1]]);
                vec![]
            }
            (0xa1, 2, 0x0201..=0x0202, 0x0200) if self.config == 2 => {
                vec![1, 0, 0, 0xa0, 0, 0, 0, 1]
            }
            (0xa1, 1, 0x0500, 0x0100 | 0x0300) if self.config == 2 => 0u32.to_le_bytes().to_vec(),
            (0xa1, 1, 0x1000, 0x0200) if self.config == 2 => 0u32.to_le_bytes().to_vec(),
            (0xa1, 1, 0x0200, 0x0a00)
                if self.config == 2 || (self.config == 3 && !self.mode.clock_model()) =>
            {
                vec![self.power]
            }
            (0x21, 1, 0x0200, 0x0a00)
                if (self.config == 2 || (self.config == 3 && !self.mode.clock_model()))
                    && len == 1
                    && data.len() == 1
                    && data[0] <= 2 =>
            {
                self.power = data[0];
                if self.power == 2 && env::var("RV_VOLATILE_SELECTOR").is_ok() {
                    self.selector = 1;
                    self.shared.lock().unwrap().selector_current = 1;
                }
                {
                    let mut state = self.shared.lock().unwrap();
                    if state.power_writes.len() < 256 {
                        state.power_writes.push(self.power);
                    }
                }
                eprintln!("POWER {}", self.power);
                vec![]
            }
            (0xa1, 1, 0x0100, 0x0800)
                if self.config == 3 && !self.mode.clock_model() && self.power == 0 =>
            {
                vec![self.selector]
            }
            (0x21, 1, 0x0100, 0x0800)
                if self.config == 3
                    && !self.mode.clock_model()
                    && self.power == 0
                    && len == 1
                    && data.len() == 1
                    && (1..=2).contains(&data[0]) =>
            {
                self.selector = data[0];
                {
                    let mut state = self.shared.lock().unwrap();
                    state.selector_current = self.selector;
                    if state.selector_writes.len() < 256 {
                        state.selector_writes.push(self.selector);
                    }
                }
                eprintln!("SELECTOR {}", self.selector);
                vec![]
            }
            (0xa1, 1, 0x0100, 0x0900) if self.config >= 2 => {
                let fault = env::var("RV_CLOCK_FAULT").unwrap_or_default();
                // The faults apply once a streaming alternate of the function
                // is active: the playback one, or on the capture function
                // either one.
                let active = self.alt == 1
                    || (self.mode == Mode::FullUac3Capture && self.capture_alt == 1);
                // RV_UNREAD_ORIGINAL=1 (the C residual): GET_CUR stalls until
                // the host has programmed clock 9, so the rate cannot be read
                // before programming.
                if self.mode == Mode::FullUac3Capture
                    && env::var("RV_UNREAD_ORIGINAL").is_ok()
                    && !self.shared.lock().unwrap().clock_set
                {
                    eprintln!("GET_CUR clock=9 STALL (unprogrammed)");
                    return Err(());
                }
                if self.mode.clock_model() && active && fault == "bad" {
                    return Err(());
                }
                // RV_CLOCK_FAULT=zero: an unusable read-back (0 Hz) once the
                // alternate is active, which Linux's get_sample_rate_v2v3
                // also treats as no reading (clock.c:529-550).
                if self.mode.clock_model() && active && fault == "zero" {
                    return Ok(0u32.to_le_bytes().to_vec());
                }
                let rate = if self.mode.clock_model() && active && fault == "stale" {
                    self.old_rate
                } else if self.mode.clock_model() {
                    self.rate
                } else {
                    48_000
                };
                rate.to_le_bytes().to_vec()
            }
            (0xa1, 1, 0x0200, 0x0900) if self.config >= 2 => vec![1],
            (0xa1, 2, 0x0100, 0x0900) if self.config >= 2 => {
                let mut v = vec![
                    if self.mode.clock_model() {
                        2
                    } else {
                        1
                    },
                    0,
                ];
                for rate in
                    [48_000u32, 96_000]
                        .into_iter()
                        .take(if self.mode.clock_model() {
                            2
                        } else {
                            1
                        })
                {
                    v.extend(rate.to_le_bytes());
                    v.extend(rate.to_le_bytes());
                    v.extend(0u32.to_le_bytes());
                }
                v
            }
            (0x21, 1, 0x0100, 0x0900)
                if self.config == 3 && self.mode.clock_model() && data.len() == 4 =>
            {
                let rate = u32::from_le_bytes(data.try_into().unwrap());
                if ![48_000, 96_000].contains(&rate) {
                    return Err(());
                }
                if self.mode == Mode::FullUac3Capture {
                    let mut state = self.shared.lock().unwrap();
                    state.clock_set = true;
                    if state.rate_sets.len() < 256 {
                        state.rate_sets.push(rate);
                    }
                    eprintln!("SET_CUR clock=9 rate={rate}");
                }
                if rate != self.rate {
                    self.old_rate = self.rate;
                }
                self.rate = rate;
                vec![]
            }
            // RV_UAC3_RECORD=1 (full-uac3-nearest) records every SET_CUR on the
            // full-UAC3 clock 9, whose RANGE lists only 48 kHz, and stalls any other rate.
            (0x21, 1, 0x0100, 0x0900)
                if self.config == 3
                    && self.mode == Mode::FullUac3
                    && env::var("RV_UAC3_RECORD").is_ok()
                    && data.len() == 4 =>
            {
                let rate = u32::from_le_bytes(data.try_into().unwrap());
                {
                    let mut state = self.shared.lock().unwrap();
                    if state.rate_sets.len() < 256 {
                        state.rate_sets.push(rate);
                    }
                }
                if rate != 48_000 {
                    eprintln!("SET_CUR clock=9 rate={rate} STALL");
                    return Err(());
                }
                eprintln!("SET_CUR clock=9 rate={rate}");
                vec![]
            }
            (0x21, 1, 0x0100, 0x0900) if self.config >= 2 && data == 48_000u32.to_le_bytes() => {
                vec![]
            }
            (0xa1, 1, 0x0100, 0x1000) => {
                if self.alt == 1 && self.mode == Mode::BadCur {
                    eprintln!("GET_CUR stalled alt=1");
                    return Err(());
                }
                let rate = if self.alt == 1 {
                    match self.mode {
                        Mode::Normal => self.rate,
                        Mode::BadCur => unreachable!(),
                        Mode::StaleCur => self.old_rate,
                        Mode::Badd
                        | Mode::FullUac3
                        | Mode::FullUac3Clock
                        | Mode::Duplex
                        | Mode::Retire => self.rate,
                        Mode::DopCarrier32 | Mode::DopStereo24 => self.rate,
                        _ => self.rate,
                    }
                } else {
                    self.rate
                };
                eprintln!("GET_CUR rate={rate} alt={}", self.alt);
                rate.to_le_bytes().to_vec()
            }
            (0xa1, 1, 0x0200, 0x1000) => vec![1],
            (0xa1, 2, 0x0100, 0x1000) => {
                eprintln!("GET_RANGE clock=16");
                rv_range_reply()
            }
            (0xa1, 1, 0x0100, 0x2800) if env::var("RV_SELECTOR").is_ok() => {
                eprintln!("GET_CUR selector=40");
                vec![1]
            }
            (0x21, 1, 0x0100, 0x2800) if env::var("RV_SELECTOR").is_ok() && data == [1] => {
                eprintln!("SET_CUR selector=40 pin=1");
                vec![]
            }
            (0x21, 1, 0x0100, 0x1000) if len == 4 && data.len() == 4 => {
                let rate = u32::from_le_bytes(data.try_into().unwrap());
                {
                    let mut state = self.shared.lock().unwrap();
                    if state.rate_sets.len() < 256 {
                        state.rate_sets.push(rate);
                    }
                    if state.sequence.len() < 256 {
                        state.sequence.push(format!("rate{rate}"));
                    }
                }
                if env::var("RV_REFUSE_RATE")
                    .ok()
                    .and_then(|v| v.parse::<u32>().ok())
                    == Some(rate)
                {
                    eprintln!("SET_CUR rate={rate} ARMED_STALL");
                    return Err(());
                }
                if !rv_supports(rate) {
                    eprintln!("SET_CUR rate={rate} STALL");
                    return Err(());
                }
                if rate != self.rate {
                    self.old_rate = self.rate;
                }
                self.rate = rate;
                eprintln!("SET_CUR rate={rate}");
                vec![]
            }
            _ => {
                eprintln!("STALL setup={s:02x?}");
                return Err(());
            }
        };
        result.truncate(len);
        Ok(result)
    }
}
fn be32(b: &[u8]) -> u32 {
    u32::from_be_bytes(b.try_into().unwrap())
}
fn put32(v: &mut Vec<u8>, n: u32) {
    v.extend(n.to_be_bytes());
}
fn fixed(v: &mut Vec<u8>, s: &str, n: usize) {
    let mut b = vec![0; n];
    b[..s.len()].copy_from_slice(s.as_bytes());
    v.extend(b);
}
fn device_descriptor(mode: Mode) -> Vec<u8> {
    let mut d = DEVICE.to_vec();
    if mode.has_uac3() {
        d[17] = 3;
    }
    if mode.uac1() {
        // A full-speed USB 1.1 device whose class is defined per interface.
        d[2..4].copy_from_slice(&0x0110u16.to_le_bytes());
        d[4..7].copy_from_slice(&[0, 0, 0]);
    }
    let (vendor, product) = mode.identity();
    d[8..10].copy_from_slice(&vendor.to_le_bytes());
    d[10..12].copy_from_slice(&product.to_le_bytes());
    d
}
// USB_SPEED_FULL = 2, USB_SPEED_HIGH = 3 (include/uapi/linux/usb/ch9.h).
fn usb_speed(mode: Mode) -> u32 {
    if mode.uac1() {
        2
    } else {
        3
    }
}
fn devinfo(mode: Mode) -> Vec<u8> {
    let mut v = Vec::new();
    fixed(&mut v, "/sys/devices/virtual/usbip/1-1", 256);
    fixed(&mut v, BUSID, 32);
    for n in [1u32, 1, usb_speed(mode)] {
        put32(&mut v, n);
    }
    let (vendor, product) = mode.identity();
    for n in [vendor, product, 0x0100] {
        v.extend(n.to_be_bytes());
    }
    let class = if mode.uac1() { [0, 0, 0] } else { [0xef, 2, 1] };
    v.extend(class);
    v.extend([
        1,
        if mode.has_uac3() { 3 } else { 1 },
        if mode == Mode::Duplex { 4 } else { 2 },
    ]);
    v
}
fn op_reply(code: u16, status: u32) -> Vec<u8> {
    let mut v = vec![1, 0x11];
    v.extend(code.to_be_bytes());
    put32(&mut v, status);
    v
}
fn serve(mut stream: TcpStream, mode: Mode, shared: Arc<Mutex<Retirement>>) -> io::Result<()> {
    stream.set_nodelay(true)?;
    let mut op = [0u8; 8];
    stream.read_exact(&mut op)?;
    if op[..2] != [1, 0x11] || op[4..] != [0; 4] {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "bad USB/IP operation header",
        ));
    }
    match u16::from_be_bytes([op[2], op[3]]) {
        0x8005 => {
            let mut v = op_reply(5, 0);
            put32(&mut v, 1);
            v.extend(devinfo(mode));
            if mode.uac1() {
                v.extend([1, 1, 0, 0, 1, 2, 0, 0]);
            } else {
                v.extend([1, 1, 0x20, 0, 1, 2, 0x20, 0]);
            }
            if mode == Mode::Duplex {
                v.extend([1, 1, 0x20, 0, 1, 2, 0x20, 0]);
            }
            stream.write_all(&v)
        }
        0x8003 => {
            let mut busid = [0u8; 32];
            stream.read_exact(&mut busid)?;
            if busid.split(|b| *b == 0).next() != Some(BUSID.as_bytes()) {
                return stream.write_all(&op_reply(3, 1));
            }
            let mut v = op_reply(3, 0);
            v.extend(devinfo(mode));
            stream.write_all(&v)?;
            eprintln!("imported {BUSID} mode={mode:?}");
            let result = urb_loop(stream, Device::with_shared(mode, shared.clone()));
            *shared.lock().unwrap() = Retirement::default();
            result
        }
        _ => Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "unknown operation",
        )),
    }
}
fn invalid(msg: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, msg)
}
// Plays held DopSeek URBs in bus order once their time has passed. The reply
// is written under the shared lock so an unlink is answered strictly after it.
fn pace(shared: Arc<Mutex<Retirement>>, writer: Arc<Mutex<TcpStream>>, stop: Arc<AtomicBool>) {
    while !stop.load(Ordering::Relaxed) {
        let mut state = shared.lock().unwrap();
        if state
            .paced
            .front()
            .is_some_and(|held| held.due <= Instant::now())
        {
            let held = state.paced.pop_front().unwrap();
            state.grounding.audit_dop(&held.frames, held.seq);
            state.grounding.dop_played_urbs += 1;
            state.out_completions += 1;
            if writer.lock().unwrap().write_all(&held.reply).is_err() {
                return;
            }
            continue;
        }
        drop(state);
        std::thread::sleep(Duration::from_micros(100));
    }
}
struct StopOnDrop(Arc<AtomicBool>);
impl Drop for StopOnDrop {
    fn drop(&mut self) {
        self.0.store(true, Ordering::Relaxed);
    }
}
fn urb_loop(mut s: TcpStream, mut dev: Device) -> io::Result<()> {
    let writer = Arc::new(Mutex::new(s.try_clone()?));
    dev.shared.lock().unwrap().writer = Some(writer.clone());
    let stop = Arc::new(AtomicBool::new(false));
    let _stop = StopOnDrop(stop.clone());
    if dev.mode == Mode::DopSeek {
        let (shared, writer) = (dev.shared.clone(), writer.clone());
        std::thread::spawn(move || pace(shared, writer, stop));
    }
    loop {
        let mut h = [0u8; 48];
        match s.read_exact(&mut h) {
            Ok(()) => (),
            Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => return Ok(()),
            Err(e) => return Err(e),
        }
        let cmd = be32(&h[0..4]);
        let seq = be32(&h[4..8]);
        let mut reply = Vec::with_capacity(48);
        put32(&mut reply, if cmd == 1 { 3 } else { 4 });
        put32(&mut reply, seq);
        reply.extend([0; 12]);
        if cmd == 2 {
            let target = be32(&h[20..24]);
            let mut state = dev.shared.lock().unwrap();
            state.unlinks += 1;
            if state.held_submit == Some(target) && state.held_unlink.is_none() {
                state.held_unlink = Some(seq);
                eprintln!("held unlink seq={seq} target={target}");
                continue;
            }
            if dev.mode == Mode::DopSeek {
                state.grounding.unlink_dop(seq, target);
            }
            // A held DopSeek URB the device has not consumed yet: it never
            // plays, and the unlink reports -ECONNRESET (USB/IP RET_UNLINK).
            if let Some(position) = state.paced.iter().position(|held| held.seq == target) {
                let held = state.paced.remove(position).unwrap();
                state.grounding.dop_cancelled_urbs += 1;
                state.grounding.dop_cancelled_frames += (held.frames.len() / 8) as u64;
                state.grounding.cancel_dop(target, &held.frames);
                if state.paced.is_empty() {
                    state.pace_clock = None;
                }
                put32(&mut reply, -104i32 as u32);
                reply.extend([0; 24]);
                writer.lock().unwrap().write_all(&reply)?;
                continue;
            }
            drop(state);
            reply.extend([0; 28]);
            writer.lock().unwrap().write_all(&reply)?;
            continue;
        }
        if cmd != 1 {
            return Err(invalid("unknown URB command"));
        }
        let dir = be32(&h[12..16]);
        let ep = be32(&h[16..20]);
        let len = be32(&h[24..28]) as usize;
        let packets_raw = be32(&h[32..36]);
        let packets = if packets_raw == u32::MAX {
            0
        } else {
            packets_raw as usize
        };
        if dir > 1 || len > MAX_BYTES || packets > MAX_PACKETS {
            return Err(invalid("URB exceeds fixture limits"));
        }
        let mut data = vec![0; if dir == 0 { len } else { 0 }];
        s.read_exact(&mut data)?;
        let mut iso = vec![0; packets * 16];
        s.read_exact(&mut iso)?;
        let mut paced_frames = None;
        let grounding_out = dev
            .mode
            .grounding_out_max_packet(dev.alt)
            .filter(|_| ep == 1 && dir == 0 && packets > 0 && dev.config != 0);
        let (status, actual, payload) = if ep == 0 && packets == 0 {
            let setup: [u8; 8] = h[40..48].try_into().unwrap();
            match dev.control(setup, &data) {
                Ok(v) => {
                    let n = if dir == 1 { v.len() } else { data.len() };
                    (0, n, v)
                }
                Err(()) => (-32i32, 0, vec![]),
            }
        } else if let Some(max_packet) = grounding_out {
            let mut state = dev.shared.lock().unwrap();
            state.out_submits += 1;
            let mut total = 0usize;
            for packet in iso.chunks_exact_mut(16) {
                let offset = be32(&packet[..4]) as usize;
                let length = be32(&packet[4..8]) as usize;
                if length > max_packet
                    || offset
                        .checked_add(length)
                        .filter(|end| *end <= len)
                        .is_none()
                {
                    return Err(invalid("invalid ISO packet"));
                }
                if dev.mode == Mode::MaudioBe {
                    state
                        .grounding
                        .classify_pcm(dev.alt, &data[offset..offset + length]);
                }
                packet[8..12].copy_from_slice(&(length as u32).to_be_bytes());
                packet[12..16].copy_from_slice(&0u32.to_be_bytes());
                total += length;
            }
            state.out_completions += 1;
            (0, total, vec![])
        } else if ep == 1
            && dir == 1
            && packets > 0
            && dev.mode == Mode::FsUac1AsyncFb3
            && dev.config == 1
            && dev.alt == 1
        {
            // ISO-1: usb_submit_urb refuses an iso packet longer than the
            // endpoint's wMaxPacketSize (3) with -EMSGSIZE, so every request
            // that reaches the device was accepted by the kernel.
            let mut state = dev.shared.lock().unwrap();
            let mut payload = Vec::with_capacity(packets * 3);
            for packet in iso.chunks_exact_mut(16) {
                let offset = be32(&packet[..4]) as usize;
                let length = be32(&packet[4..8]) as usize;
                if offset
                    .checked_add(length)
                    .filter(|end| *end <= len)
                    .is_none()
                {
                    return Err(invalid("invalid feedback packet"));
                }
                *state.grounding.feedback_lengths.entry(length).or_default() += 1;
                let actual = length.min(3);
                payload.extend(&FB_10_14_48K[..actual]);
                packet[8..12].copy_from_slice(&(actual as u32).to_be_bytes());
                packet[12..16].copy_from_slice(&0u32.to_be_bytes());
            }
            (0, payload.len(), payload)
        } else if ep == 2
            && dir == 1
            && packets > 0
            && dev.mode == Mode::Uac1CaptureNoRateGet
            && dev.config == 1
            && dev.alt == 1
        {
            // One full-speed frame of mono S16 at the programmed rate per packet.
            let frame_bytes = (dev.rate / 1000) as usize * 2;
            let mut payload = Vec::new();
            for packet in iso.chunks_exact_mut(16) {
                let offset = be32(&packet[..4]) as usize;
                let length = be32(&packet[4..8]) as usize;
                if length > 100
                    || offset
                        .checked_add(length)
                        .filter(|end| *end <= len)
                        .is_none()
                {
                    return Err(invalid("invalid capture packet"));
                }
                let actual = length.min(frame_bytes) & !1;
                for _ in 0..actual / 2 {
                    payload.extend(CAPTURE_SAMPLE);
                }
                packet[8..12].copy_from_slice(&(actual as u32).to_be_bytes());
                packet[12..16].copy_from_slice(&0u32.to_be_bytes());
            }
            dev.shared.lock().unwrap().grounding.capture_packets += packets as u64;
            (0, payload.len(), payload)
        } else if ep == 1 && dir == 0 && packets > 0 && dev.config != 0 && dev.alt != 0 {
            dev.shared.lock().unwrap().out_submits += 1;
            let mut total = 0usize;
            let max_packet = match (dev.config, dev.alt) {
                (1, 1) if dev.mode.dop_carrier().is_some() => {
                    usize::from(dev.mode.dop_carrier().unwrap().2)
                }
                (1, 1) => 48,
                (3, 1) if dev.mode.clock_model() => 48,
                (2, 1) | (3, 1) => 196,
                (2, 2) => 294,
                _ => return Err(invalid("invalid alternate")),
            };
            for packet in iso.chunks_exact_mut(16) {
                let offset = be32(&packet[..4]) as usize;
                let length = be32(&packet[4..8]) as usize;
                if length > max_packet
                    || offset
                        .checked_add(length)
                        .filter(|end| *end <= len)
                        .is_none()
                {
                    return Err(invalid("invalid ISO packet"));
                }
                packet[8..12].copy_from_slice(&(length as u32).to_be_bytes());
                packet[12..16].copy_from_slice(&0u32.to_be_bytes());
                total += length;
            }
            if dev.mode == Mode::DopSeek {
                let mut frames = Vec::with_capacity(total);
                for packet in iso.chunks_exact(16) {
                    let offset = be32(&packet[..4]) as usize;
                    let length = be32(&packet[4..8]) as usize;
                    frames.extend(&data[offset..offset + length]);
                }
                paced_frames = Some(frames);
            }
            if dev.mode == Mode::Retire {
                let mut state = dev.shared.lock().unwrap();
                if state.armed {
                    state.armed = false;
                    state.held_submit = Some(seq);
                    eprintln!("held OUT submit seq={seq}");
                    continue;
                }
            }
            if paced_frames.is_none() {
                dev.shared.lock().unwrap().out_completions += 1;
            }
            (0, total, vec![])
        } else if ep == 2
            && dir == 1
            && packets > 0
            && dev.mode == Mode::Duplex
            && dev.config == 1
            && dev.capture_alt == 1
        {
            let mut state = dev.shared.lock().unwrap();
            let fault = state.armed;
            let mixed = state.mixed_capture && packets >= 3 && !fault;
            if mixed {
                state.mixed_capture = false;
            }
            if fault {
                state.armed = false;
                state.capture_fault = true;
                eprintln!("capture fault seq={seq}");
            }
            drop(state);
            let mut payload = Vec::new();
            for (index, packet) in iso.chunks_exact_mut(16).enumerate() {
                let offset = be32(&packet[..4]) as usize;
                let length = be32(&packet[4..8]) as usize;
                if length > 24
                    || length % 4 != 0
                    || offset
                        .checked_add(length)
                        .filter(|end| *end <= len)
                        .is_none()
                {
                    return Err(invalid("invalid capture packet"));
                }
                let actual = if fault || (mixed && index == 1) {
                    0
                } else if mixed && index == 0 {
                    (length / 8) * 4
                } else if mixed && index == 2 {
                    length.saturating_sub(2)
                } else {
                    length
                };
                let packet_status = if fault || (mixed && index == 1) {
                    -32i32
                } else {
                    0
                };
                packet[8..12].copy_from_slice(&(actual as u32).to_be_bytes());
                packet[12..16].copy_from_slice(&packet_status.to_be_bytes());
                for _ in 0..actual / 4 {
                    payload.extend([0x34, 0x12, 0xcc, 0xed]);
                }
                payload.extend(std::iter::repeat_n(0x99, actual % 4));
            }
            (if fault { -32i32 } else { 0 }, payload.len(), payload)
        } else if ep == 2
            && dir == 1
            && packets > 0
            && dev.mode == Mode::FullUac3Capture
            && dev.config == 3
            && dev.capture_alt == 1
        {
            // Stereo S16 at the clock's rate: rate / 8000 frames per 125 us.
            let frame_bytes = (dev.rate / 8000) as usize * 4;
            let mut payload = Vec::new();
            for packet in iso.chunks_exact_mut(16) {
                let offset = be32(&packet[..4]) as usize;
                let length = be32(&packet[4..8]) as usize;
                if length > 48
                    || offset
                        .checked_add(length)
                        .filter(|end| *end <= len)
                        .is_none()
                {
                    return Err(invalid("invalid capture packet"));
                }
                let actual = length.min(frame_bytes) & !3;
                for _ in 0..actual / 4 {
                    payload.extend([0x34, 0x12, 0xcc, 0xed]);
                }
                packet[8..12].copy_from_slice(&(actual as u32).to_be_bytes());
                packet[12..16].copy_from_slice(&0u32.to_be_bytes());
            }
            dev.shared.lock().unwrap().grounding.capture_packets += packets as u64;
            (0, payload.len(), payload)
        } else if ep == 1 && dir == 1 && packets > 0 && dev.config >= 2 && dev.alt != 0 {
            let mut payload = Vec::with_capacity(packets * 4);
            for packet in iso.chunks_exact_mut(16) {
                let offset = be32(&packet[..4]) as usize;
                let length = be32(&packet[4..8]) as usize;
                if length < 4
                    || offset
                        .checked_add(length)
                        .filter(|end| *end <= len)
                        .is_none()
                {
                    return Err(invalid("invalid feedback packet"));
                }
                packet[8..12].copy_from_slice(&4u32.to_be_bytes());
                packet[12..16].copy_from_slice(&0u32.to_be_bytes());
                payload.extend([0, 0, 6, 0]);
            }
            (0, payload.len(), payload)
        } else {
            (-32i32, 0, vec![])
        };
        put32(&mut reply, status as u32);
        put32(&mut reply, actual as u32);
        put32(&mut reply, be32(&h[28..32]));
        put32(&mut reply, packets_raw);
        put32(&mut reply, 0);
        reply.extend([0; 8]);
        if dir == 1 {
            reply.extend(payload);
        }
        reply.extend(iso);
        if let Some(frames) = paced_frames {
            // The device consumes one 125 us service interval per packet.
            let mut state = dev.shared.lock().unwrap();
            let now = Instant::now();
            let start = state.pace_clock.filter(|t| *t > now).unwrap_or(now);
            let due = start + Duration::from_micros(125 * packets as u64);
            state.pace_clock = Some(due);
            state.paced.push_back(Paced {
                seq,
                due,
                reply,
                frames,
            });
            continue;
        }
        writer.lock().unwrap().write_all(&reply)?;
        let mut state = dev.shared.lock().unwrap();
        if state.release_pending {
            state.release_pending = false;
            state.release()?;
        }
    }
}
#[cfg(target_os = "linux")]
fn attach(port: u16, mode: Mode) -> io::Result<()> {
    use std::os::fd::AsRawFd;
    let mut stream = TcpStream::connect((std::net::Ipv4Addr::LOCALHOST, port))?;
    let mut request = vec![1, 0x11, 0x80, 3, 0, 0, 0, 0];
    fixed(&mut request, BUSID, 32);
    stream.write_all(&request)?;
    let mut header = [0; 8];
    stream.read_exact(&mut header)?;
    if header != [1, 0x11, 0, 3, 0, 0, 0, 0] {
        return Err(invalid("USB/IP import rejected"));
    }
    let mut info = vec![0; 312];
    stream.read_exact(&mut info)?;
    if info != devinfo(mode) {
        return Err(invalid("unexpected imported device identity"));
    }
    // vhci_hcd acquires its own reference to the socket before this write returns.
    std::fs::write(
        "/sys/devices/platform/vhci_hcd.0/attach",
        format!("0 {} 65537 {}\n", stream.as_raw_fd(), usb_speed(mode)),
    )?;
    eprintln!("attached {BUSID} to vhci port 0");
    Ok(())
}

#[cfg(not(target_os = "linux"))]
fn attach(_port: u16, _mode: Mode) -> io::Result<()> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "VHCI attach requires Linux",
    ))
}

fn control_connection(mut stream: TcpStream, shared: &Arc<Mutex<Retirement>>) -> io::Result<()> {
    stream.set_read_timeout(Some(std::time::Duration::from_secs(2)))?;
    let mut command = String::new();
    BufReader::new(stream.try_clone()?.take(32)).read_line(&mut command)?;
    let response = match command.as_str() {
        "status\n" => format!("{}\n", shared.lock().unwrap().status()),
        "snapshot\n" => {
            let state = shared.lock().unwrap();
            format!(
                "rates={:?};alts={:?};power={:?};selector={:?};selector_state={};out_submits={};out_completions={};unlinks={}\n",
                state.rate_sets,
                state.alt_writes,
                state.power_writes,
                state.selector_writes,
                state.selector_current,
                state.out_submits,
                state.out_completions,
                state.unlinks
            )
        }
        "sequence\n" => format!("seq=[{}]\n", shared.lock().unwrap().sequence.join(", ")),
        "grounding\n" => {
            let state = shared.lock().unwrap();
            format!(
                "{};rates={}\n",
                state.grounding.report(),
                state
                    .rate_sets
                    .iter()
                    .map(u32::to_string)
                    .collect::<Vec<_>>()
                    .join(",")
            )
        }
        "widen-range\n" => {
            shared.lock().unwrap().grounding.range_widened = true;
            "ok\n".to_string()
        }
        "mixed\n" => {
            shared.lock().unwrap().mixed_capture = true;
            "ok\n".to_string()
        }
        "reset\n" => {
            let mut state = shared.lock().unwrap();
            state.clock_set = false;
            state.rate_sets.clear();
            state.alt_writes.clear();
            state.power_writes.clear();
            state.selector_writes.clear();
            state.sequence.clear();
            state.out_submits = 0;
            state.out_completions = 0;
            state.unlinks = 0;
            state.grounding.clear_log();
            "ok\n".to_string()
        }
        "release\n" => match shared.lock().unwrap().release() {
            Ok(()) => "ok\n".to_string(),
            Err(e) => format!("error {e}\n"),
        },
        _ => "error invalid command\n".to_string(),
    };
    stream.write_all(response.as_bytes())
}
fn control_client(port: u16, command: &str) -> io::Result<()> {
    if !matches!(
        command,
        "status"
            | "release"
            | "snapshot"
            | "reset"
            | "mixed"
            | "sequence"
            | "grounding"
            | "widen-range"
    ) {
        return Err(invalid("control must be status or release"));
    }
    let control_port = port
        .checked_add(100)
        .ok_or_else(|| invalid("control port overflow"))?;
    let mut stream = TcpStream::connect((std::net::Ipv4Addr::LOCALHOST, control_port))?;
    stream.set_read_timeout(Some(std::time::Duration::from_secs(3)))?;
    writeln!(stream, "{command}")?;
    let mut response = String::new();
    BufReader::new(stream.take(8192)).read_line(&mut response)?;
    if response.starts_with("error") || response.is_empty() {
        return Err(io::Error::other(response));
    }
    print!("{response}");
    Ok(())
}
fn main() -> io::Result<()> {
    let mut mode = Mode::Normal;
    let mut port = 3240u16;
    let mut attach_only = false;
    let mut control = None;
    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--attach" => attach_only = true,
            "--control" => control = Some(args.next().ok_or_else(|| invalid("missing control command"))?),
            "--mode" => {
                mode = match args.next().as_deref() {
                    Some("normal") => Mode::Normal,
                    Some("bad-cur") => Mode::BadCur,
                    Some("stale-cur") => Mode::StaleCur,
                    Some("badd") => Mode::Badd,
                    Some("full-uac3") => Mode::FullUac3,
                    Some("full-uac3-clock") => Mode::FullUac3Clock,
                    Some("duplex") => Mode::Duplex,
                    Some("retire") => Mode::Retire,
                    // DoP resolution modes; the carrier DACs clock only 176.4 kHz,
                    // and dop-no-carrier is the stock 48/96 kHz S16 DAC.
                    Some(name @ ("dop-carrier32" | "dop-stereo24")) => {
                        if env::var_os("RV_RATES").is_none() {
                            env::set_var("RV_RATES", "176400");
                        }
                        if name == "dop-carrier32" {
                            Mode::DopCarrier32
                        } else {
                            Mode::DopStereo24
                        }
                    }
                    Some("dop-no-carrier") => Mode::Normal,
                    Some("fs-uac1-async-fb3") => Mode::FsUac1AsyncFb3,
                    Some("uac2-fixed-clock") => {
                        if env::var_os("RV_RATES").is_none() {
                            env::set_var("RV_RATES", "48000");
                        }
                        Mode::Uac2FixedClock
                    }
                    Some("pcm2702-volume") => Mode::Pcm2702Volume,
                    Some("fanout-volume") => Mode::FanoutVolume,
                    Some("bare-listener-volume") => Mode::BareListenerVolume,
                    Some("uac1-capture-no-rate-get") => Mode::Uac1CaptureNoRateGet,
                    Some("dop-seek") => {
                        if env::var_os("RV_RATES").is_none() {
                            env::set_var("RV_RATES", "176400");
                        }
                        Mode::DopSeek
                    }
                    Some("maudio-be") => Mode::MaudioBe,
                    Some("full-uac3-capture") => Mode::FullUac3Capture,
                    _ => return Err(invalid("unknown mode")),
                }
            }
            "--port" => {
                port = args
                    .next()
                    .and_then(|p| p.parse().ok())
                    .filter(|p| *p != 0)
                    .ok_or_else(|| invalid("invalid port"))?;
            }
            _ => {
                return Err(invalid(
                    "usage: usbip_uac [--attach | --control status|release] [--mode normal|bad-cur|stale-cur|badd|full-uac3|full-uac3-clock|duplex|retire|dop-carrier32|dop-stereo24|dop-no-carrier|fs-uac1-async-fb3|uac2-fixed-clock|pcm2702-volume|fanout-volume|bare-listener-volume|uac1-capture-no-rate-get|dop-seek|maudio-be|full-uac3-capture] [--port PORT]",
                ))
            }
        }
    }
    if let Some(command) = control {
        return control_client(port, &command);
    }
    if attach_only {
        return attach(port, mode);
    }
    let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, port))?;
    let shared = Arc::new(Mutex::new(Retirement::default()));
    {
        let control_port = port
            .checked_add(100)
            .ok_or_else(|| invalid("control port overflow"))?;
        let control_listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, control_port))?;
        let control_state = shared.clone();
        std::thread::spawn(move || {
            for stream in control_listener.incoming() {
                match stream {
                    Ok(stream) => {
                        if let Err(e) = control_connection(stream, &control_state) {
                            eprintln!("control: {e}");
                        }
                    }
                    Err(e) => eprintln!("control accept: {e}"),
                }
            }
        });
        eprintln!("control on 127.0.0.1:{control_port}");
    }
    eprintln!("listening on 127.0.0.1:{port}, busid {BUSID}, mode {mode:?}");
    for stream in listener.incoming() {
        match stream {
            Ok(s) => {
                if let Err(e) = serve(s, mode, shared.clone()) {
                    eprintln!("connection ended: {e}");
                }
            }
            Err(e) => eprintln!("accept: {e}"),
        }
    }
    Ok(())
}
#[cfg(test)]
mod tests {
    use super::*;
    fn req(t: u8, r: u8, v: u16, i: u16, l: u16) -> [u8; 8] {
        let mut s = [t, r, 0, 0, 0, 0, 0, 0];
        s[2..4].copy_from_slice(&v.to_le_bytes());
        s[4..6].copy_from_slice(&i.to_le_bytes());
        s[6..8].copy_from_slice(&l.to_le_bytes());
        s
    }
    #[test]
    fn dop_carrier_configurations_describe_one_wide_alternate() {
        for (mode, subslot, bits, max_packet) in [
            (Mode::DopCarrier32, 4u8, 32u8, 184u16),
            (Mode::DopStereo24, 3, 24, 138),
        ] {
            let mut d = Device::new(mode);
            let c = d.control(req(0x80, 6, 0x0200, 0, 512), &[]).unwrap();
            assert_eq!(u16::from_le_bytes([c[2], c[3]]) as usize, c.len());
            assert!(c.windows(6).any(|w| w == [6, 0x24, 2, 1, subslot, bits]));
            let mp = max_packet.to_le_bytes();
            assert!(c.windows(6).any(|w| w == [7, 5, 1, 0x0d, mp[0], mp[1]]));
            assert!(!c.windows(6).any(|w| w == [6, 0x24, 2, 1, 2, 16]));
        }
    }
    fn assert_walks(c: &[u8]) {
        assert_eq!(u16::from_le_bytes([c[2], c[3]]) as usize, c.len());
        let mut i = 0;
        while i < c.len() {
            let n = c[i] as usize;
            assert!(n >= 2 && i + n <= c.len());
            i += n;
        }
        assert_eq!(i, c.len());
    }
    const GROUNDING: [Mode; 8] = [
        Mode::FsUac1AsyncFb3,
        Mode::Uac2FixedClock,
        Mode::Pcm2702Volume,
        Mode::FanoutVolume,
        Mode::BareListenerVolume,
        Mode::Uac1CaptureNoRateGet,
        Mode::DopSeek,
        Mode::MaudioBe,
    ];
    #[test]
    fn grounding_descriptors_are_well_formed_and_identified() {
        for mode in GROUNDING {
            let mut d = Device::new(mode);
            let device = d.control(req(0x80, 6, 0x0100, 0, 18), &[]).unwrap();
            let (vid, pid) = mode.identity();
            assert_eq!(u16::from_le_bytes([device[8], device[9]]), vid);
            assert_eq!(u16::from_le_bytes([device[10], device[11]]), pid);
            assert_eq!(devinfo(mode).len(), 312);
            let c = d.control(req(0x80, 6, 0x0200, 0, 1024), &[]).unwrap();
            assert_walks(&c);
            // The AudioControl header's wTotalLength covers exactly its class descriptors.
            let header = c.windows(3).position(|w| w == [9, 0x24, 1]).unwrap();
            // UAC1 §4.3.2 puts wTotalLength at offset 5, UAC2 §4.7.2 (after bCategory) at 6.
            let at = header + if mode.uac1() { 5 } else { 6 };
            let total = u16::from_le_bytes([c[at], c[at + 1]]) as usize;
            let mut end = header;
            while end < c.len() && c[end + 1] == 0x24 {
                end += c[end] as usize;
            }
            assert_eq!(end - header, total, "{mode:?}");
        }
        let c = grounding_configuration(Mode::FsUac1AsyncFb3).unwrap();
        assert!(c.windows(7).any(|w| w == [9, 5, 0x81, 0x01, 3, 0, 1]));
        assert!(c
            .windows(9)
            .any(|w| w == [9, 5, 0x01, 0x05, 196, 0, 1, 0, 0x81]));
        let c = grounding_configuration(Mode::Uac2FixedClock).unwrap();
        assert!(c.windows(6).any(|w| w == [8, 0x24, 0x0a, 16, 1, 5]));
    }
    #[test]
    fn grounding_controls_record_what_the_driver_sends() {
        let mut d = Device::new(Mode::Pcm2702Volume);
        d.control(req(0, 9, 1, 0, 0), &[]).unwrap();
        d.control(req(0x21, 1, 0x0200, 0x0300, 2), &(-10240i16).to_le_bytes())
            .unwrap();
        d.control(req(0x21, 1, 0x0201, 0x0300, 2), &(-10240i16).to_le_bytes())
            .unwrap();
        assert_eq!(
            d.control(req(0xa1, 0x81, 0x0200, 0x0300, 2), &[]).unwrap(),
            0i16.to_le_bytes(),
            "the master volume is dead"
        );
        assert_eq!(
            d.control(req(0xa1, 0x81, 0x0201, 0x0300, 2), &[]).unwrap(),
            (-10240i16).to_le_bytes()
        );
        assert!(d
            .shared
            .lock()
            .unwrap()
            .grounding
            .report()
            .contains("volume_writes=3.0:-10240,3.1:-10240"));
        let mut d = Device::new(Mode::Uac1CaptureNoRateGet);
        d.control(req(0, 9, 1, 0, 0), &[]).unwrap();
        d.control(req(0x22, 1, 0x0100, 0x0082, 3), &[0x80, 0xbb, 0])
            .unwrap();
        assert!(d.control(req(0xa2, 0x81, 0x0100, 0x0082, 3), &[]).is_err());
        assert!(d
            .shared
            .lock()
            .unwrap()
            .grounding
            .report()
            .contains("endpoint_sets=48000;endpoint_gets=1"));
        let mut d = Device::new(Mode::FanoutVolume);
        d.control(req(0x21, 1, 0x0200, 0x0600, 2), &(-10240i16).to_le_bytes())
            .unwrap();
        assert_eq!(
            d.control(req(0xa1, 1, 0x0200, 0x0600, 2), &[]).unwrap(),
            (-10240i16).to_le_bytes()
        );
        assert_eq!(
            d.control(req(0xa1, 2, 0x0200, 0x0500, 8), &[]).unwrap(),
            [1, 0, 0, 0xb0, 0, 0, 0, 1]
        );
        assert!(Device::new(Mode::BareListenerVolume)
            .control(req(0xa1, 1, 0x0200, 0x0600, 2), &[])
            .is_err());
        let mut d = Device::new(Mode::MaudioBe);
        d.control(req(0, 9, 1, 0, 0), &[]).unwrap();
        d.control(req(1, 11, 2, 1, 0), &[]).unwrap();
        assert!(d.control(req(1, 11, 3, 1, 0), &[]).is_err());
    }
    #[test]
    fn dop_audit_counts_repeats_and_invalid_frames() {
        let mut g = Grounding::default();
        let frame = |m: u8| [0, 0x69, 0x69, m, 0, 0x69, 0x69, m];
        g.audit_dop(&[frame(0x05), frame(0xfa), frame(0x05)].concat(), 7);
        assert_eq!((g.dop_frames, g.dop_repeats, g.dop_invalid), (3, 0, 0));
        g.audit_dop(&[frame(0x05), frame(0)].concat(), 8);
        assert_eq!(
            (g.dop_repeats, g.dop_invalid, g.dop_first_repeat),
            (1, 1, Some(4))
        );
        assert_eq!(
            g.dop_verdict().unexplained_repeats,
            vec![8],
            "no flush explains it"
        );
        g.audit_dop(&[frame(0xfa), frame(0xfa)].concat(), 9);
        assert_eq!((g.dop_repeats, g.dop_repeat_inside), (2, 1));
        // A flush (unlink commands 13 and 14): URB 10 played (05 fa 05) but its
        // unlink came late, so Linux reports it cancelled; 11 was removed. The
        // restart 15 continues from 10's first frame, 05, which repeats the 05
        // the device last played: the accepted residual.
        let mut g = Grounding::default();
        g.audit_dop(&[frame(0x05), frame(0xfa), frame(0x05)].concat(), 10);
        g.cancel_dop(11, &frame(0xfa));
        g.unlink_dop(13, 11);
        g.unlink_dop(14, 10);
        g.audit_dop(&[frame(0x05), frame(0xfa)].concat(), 15);
        let verdict = g.dop_verdict();
        assert_eq!((verdict.restarts, verdict.residual_repeats), (1, 1));
        assert!(verdict.wrong_restarts.is_empty() && verdict.unexplained_repeats.is_empty());
        // Continuing from the cancelled frames instead (the pre-FMT-1 ring
        // phase) is a wrong restart and an unexplained repeat.
        let mut g = Grounding::default();
        g.audit_dop(&[frame(0x05), frame(0xfa)].concat(), 20);
        g.cancel_dop(21, &frame(0x05));
        g.unlink_dop(22, 21);
        g.audit_dop(&frame(0xfa), 23);
        let verdict = g.dop_verdict();
        assert_eq!(
            (verdict.wrong_restarts, verdict.unexplained_repeats),
            (vec![23], vec![23])
        );
        // A transfer cancelled while a later one still plays breaks the
        // sequence on the wire where the later one starts.
        let mut g = Grounding::default();
        g.audit_dop(&[frame(0x05), frame(0xfa)].concat(), 30);
        g.cancel_dop(31, &frame(0x05));
        g.audit_dop(&frame(0xfa), 32);
        g.unlink_dop(33, 31);
        g.unlink_dop(34, 32);
        g.audit_dop(&frame(0x05), 35);
        let verdict = g.dop_verdict();
        assert_eq!(verdict.unexplained_repeats, vec![32]);
        assert!(
            verdict.wrong_restarts.is_empty(),
            "the restart itself follows the rule"
        );
        let mut g = Grounding::default();
        g.classify_pcm(
            1,
            &[0x12, 0x34, 0x56, 0x78, 0x34, 0x12, 0x78, 0x56, 0, 0, 0, 0],
        );
        g.classify_pcm(2, &[0x12, 0x34, 0x56, 0x78, 0x9a, 0xbc]);
        assert_eq!(g.pcm[&1], [1, 1, 1, 0]);
        assert_eq!(g.pcm[&2], [1, 0, 0, 0]);
    }
    #[test]
    fn descriptors_are_well_formed() {
        let mut d = Device::new(Mode::Normal);
        let c = d.control(req(0x80, 6, 0x0200, 0, 255), &[]).unwrap();
        assert_eq!(u16::from_le_bytes([c[2], c[3]]) as usize, c.len());
        let mut i = 0;
        while i < c.len() {
            let n = c[i] as usize;
            assert!(n >= 2 && i + n <= c.len());
            i += n;
        }
        assert_eq!(i, c.len());
        assert_eq!(devinfo(Mode::Normal).len(), 312);
    }
    #[test]
    fn rate_and_injection() {
        for mode in [Mode::Normal, Mode::BadCur, Mode::StaleCur] {
            let mut d = Device::new(mode);
            let get = req(0xa1, 1, 0x100, 0x1000, 4);
            let set = req(0x21, 1, 0x100, 0x1000, 4);
            assert!(d.control(set, &44_100u32.to_le_bytes()).is_err());
            d.control(set, &96_000u32.to_le_bytes()).unwrap();
            d.control(set, &96_000u32.to_le_bytes()).unwrap();
            assert_eq!(d.control(get, &[]).unwrap(), 96_000u32.to_le_bytes());
            d.control(req(0, 9, 1, 0, 0), &[]).unwrap();
            d.control(req(1, 11, 1, 1, 0), &[]).unwrap();
            match mode {
                Mode::Normal => assert_eq!(d.control(get, &[]).unwrap(), 96_000u32.to_le_bytes()),
                Mode::BadCur => assert!(d.control(get, &[]).is_err()),
                Mode::StaleCur => assert_eq!(d.control(get, &[]).unwrap(), 48_000u32.to_le_bytes()),
                Mode::Badd | Mode::FullUac3 | Mode::FullUac3Clock | Mode::Duplex | Mode::Retire => {
                    unreachable!()
                }
                _ => unreachable!(),
            }
            let range = d.control(req(0xa1, 2, 0x100, 0x1000, 255), &[]).unwrap();
            assert_eq!(range.len(), 26);
            assert_eq!(&range[..2], &[2, 0]);
        }
    }
    #[test]
    fn uac3_configurations_and_powered_selector() {
        for mode in [Mode::Badd, Mode::FullUac3, Mode::FullUac3Clock] {
            let mut d = Device::new(mode);
            assert_eq!(d.control(req(0x80, 6, 0x100, 0, 18), &[]).unwrap()[17], 3);
            for index in 0..3 {
                let c = d.control(req(0x80, 6, 0x200 + index, 0, 255), &[]).unwrap();
                assert_eq!(c[5], index as u8 + 1);
                assert_eq!(u16::from_le_bytes([c[2], c[3]]) as usize, c.len());
                let mut p = 0;
                while p < c.len() {
                    let n = c[p] as usize;
                    assert!(n >= 2 && p + n <= c.len());
                    p += n;
                }
                assert_eq!(p, c.len());
            }
            d.control(req(0, 9, 2, 0, 0), &[]).unwrap();
            let power = req(0xa1, 1, 0x200, 0xa00, 1);
            assert_eq!(d.control(power, &[]).unwrap(), [0]);
            for state in 0..=2 {
                d.control(req(0x21, 1, 0x200, 0xa00, 1), &[state]).unwrap();
                assert_eq!(d.control(power, &[]).unwrap(), [state]);
            }
            assert!(d.control(req(0x21, 1, 0x200, 0xa00, 1), &[3]).is_err());
            d.control(req(0, 9, 2, 0, 0), &[]).unwrap();
            assert_eq!(d.control(power, &[]).unwrap(), [0]);
            if mode == Mode::FullUac3Clock {
                continue;
            }
            d.control(req(0, 9, 3, 0, 0), &[]).unwrap();
            assert_eq!(d.control(req(0xa1, 6, 2, 0, 6), &[]).unwrap(), CLUSTER[..6]);
            assert_eq!(d.control(req(0xa1, 6, 2, 0, 25), &[]).unwrap(), CLUSTER);
            let selector = req(0xa1, 1, 0x100, 0x800, 1);
            assert_eq!(d.control(power, &[]).unwrap(), [0]);
            d.control(req(0x21, 1, 0x200, 0xa00, 1), &[2]).unwrap();
            assert!(d.control(selector, &[]).is_err());
            d.control(req(0x21, 1, 0x200, 0xa00, 1), &[0]).unwrap();
            assert_eq!(d.control(selector, &[]).unwrap(), [1]);
            d.control(req(0x21, 1, 0x100, 0x800, 1), &[2]).unwrap();
            assert_eq!(d.control(selector, &[]).unwrap(), [2]);
            d.control(req(0x21, 1, 0x200, 0xa00, 1), &[2]).unwrap();
            assert!(d.control(selector, &[]).is_err());
        }
        assert_eq!(configuration(1).unwrap().len(), 81);
    }
    #[test]
    fn full_uac3_direct_clock_controls_and_topology() {
        let mut d = Device::new(Mode::FullUac3Clock);
        let c = d.control(req(0x80, 6, 0x202, 0, 512), &[]).unwrap();
        assert_eq!(u16::from_le_bytes([c[2], c[3]]) as usize, c.len());
        let mut pos = 0;
        let mut ac_lengths = Vec::new();
        while pos < c.len() {
            let n = c[pos] as usize;
            assert!(n >= 2 && pos + n <= c.len());
            if c[pos + 1] == 0x24 && pos < 100 {
                ac_lengths.push(n);
            }
            pos += n;
        }
        assert_eq!(ac_lengths, [10, 12, 20, 19]);
        d.control(req(0, 9, 3, 0, 0), &[]).unwrap();
        let get = req(0xa1, 1, 0x100, 0x900, 4);
        let set = req(0x21, 1, 0x100, 0x900, 4);
        assert_eq!(d.control(get, &[]).unwrap(), 48_000u32.to_le_bytes());
        d.control(set, &96_000u32.to_le_bytes()).unwrap();
        assert_eq!(d.control(get, &[]).unwrap(), 96_000u32.to_le_bytes());
        assert!(d.control(set, &44_100u32.to_le_bytes()).is_err());
        assert_eq!(d.control(req(0xa1, 1, 0x200, 0x900, 1), &[]).unwrap(), [1]);
        let range = d.control(req(0xa1, 2, 0x100, 0x900, 26), &[]).unwrap();
        assert_eq!(&range[..2], &[2, 0]);
        assert_eq!(&range[2..6], &48_000u32.to_le_bytes());
        assert_eq!(&range[14..18], &96_000u32.to_le_bytes());
        assert!(d.control(req(0xa1, 1, 0x200, 0xa00, 1), &[]).is_err());
    }
    #[test]
    fn full_uac3_capture_function_and_its_clock_faults() {
        let mut d = Device::new(Mode::FullUac3Capture);
        assert_eq!(d.control(req(0x80, 6, 0x100, 0, 18), &[]).unwrap()[17], 3);
        let c = d.control(req(0x80, 6, 0x202, 0, 512), &[]).unwrap();
        assert_walks(&c);
        assert_eq!((c[4], c[5]), (3, 3));
        let mut pos = 0;
        let mut ac_lengths = Vec::new();
        let mut endpoints = Vec::new();
        while pos < c.len() {
            let n = c[pos] as usize;
            if c[pos + 1] == 0x24 && pos < 130 {
                ac_lengths.push(n);
            }
            if c[pos + 1] == 5 {
                endpoints.push(c[pos + 2]);
            }
            pos += n;
        }
        assert_eq!(ac_lengths, [10, 12, 20, 19, 20, 19]);
        assert_eq!(endpoints, [0x01, 0x82]);
        // The playback-only clock function is unchanged.
        let mut playback = Device::new(Mode::FullUac3Clock);
        let p = playback.control(req(0x80, 6, 0x202, 0, 512), &[]).unwrap();
        assert_eq!(p[4], 2);
        d.control(req(0, 9, 3, 0, 0), &[]).unwrap();
        let get = req(0xa1, 1, 0x100, 0x900, 4);
        let set = req(0x21, 1, 0x100, 0x900, 4);
        assert_eq!(d.control(get, &[]).unwrap(), 48_000u32.to_le_bytes());
        d.control(set, &96_000u32.to_le_bytes()).unwrap();
        assert_eq!(d.shared.lock().unwrap().rate_sets, [96_000]);
        d.control(req(1, 11, 1, 2, 0), &[]).unwrap();
        assert_eq!(d.control(req(0x81, 10, 0, 2, 1), &[]).unwrap(), [1]);
        assert_eq!(d.control(get, &[]).unwrap(), 96_000u32.to_le_bytes());
    }
    #[test]
    fn duplex_descriptor_and_independent_controls() {
        let mut d = Device::new(Mode::Duplex);
        let c = d.control(req(0x80, 6, 0x200, 0, 512), &[]).unwrap();
        assert_eq!(c[4], 4);
        assert_eq!(u16::from_le_bytes([c[2], c[3]]) as usize, c.len());
        let mut pos = 0;
        while pos < c.len() {
            let n = c[pos] as usize;
            assert!(n >= 2 && pos + n <= c.len());
            pos += n;
        }
        d.control(req(0, 9, 1, 0, 0), &[]).unwrap();
        d.control(req(1, 11, 1, 3, 0), &[]).unwrap();
        assert_eq!(d.control(req(0x81, 10, 0, 3, 1), &[]).unwrap(), [1]);
        assert_eq!(d.control(req(0x81, 10, 0, 1, 1), &[]).unwrap(), [0]);
        d.control(req(0x21, 1, 0x100, 0x1000, 4), &96_000u32.to_le_bytes())
            .unwrap();
        assert_eq!(
            d.control(req(0xa1, 1, 0x100, 0x1102, 4), &[]).unwrap(),
            48_000u32.to_le_bytes()
        );
        d.control(req(0x40, 0x5a, 1, 0, 0), &[]).unwrap();
        assert_eq!(d.control(req(0xc0, 0x5a, 0, 0, 1), &[]).unwrap(), [1]);
        assert!(Device::new(Mode::Normal)
            .control(req(0x40, 0x5a, 1, 0, 0), &[])
            .is_err());
    }
    #[test]
    fn out_of_band_status_and_release_held_unlink() {
        use std::thread;
        let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0)).unwrap();
        let mut client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
        client
            .set_read_timeout(Some(std::time::Duration::from_secs(2)))
            .unwrap();
        let (server, _) = listener.accept().unwrap();
        let shared = Arc::new(Mutex::new(Retirement::default()));
        let device_state = shared.clone();
        let worker = thread::spawn(move || {
            urb_loop(server, Device::with_shared(Mode::Retire, device_state)).unwrap()
        });
        fn submit(
            s: &mut TcpStream,
            seq: u32,
            dir: u32,
            ep: u32,
            setup: [u8; 8],
            data: &[u8],
            iso: bool,
        ) {
            let mut h = vec![];
            for n in [
                1,
                seq,
                0x10001,
                dir,
                ep,
                0,
                data.len() as u32,
                0,
                if iso { 1 } else { u32::MAX },
                1,
            ] {
                put32(&mut h, n);
            }
            h.extend(setup);
            h.extend(data);
            if iso {
                for n in [0, data.len() as u32, 0, 0] {
                    put32(&mut h, n);
                }
            }
            s.write_all(&h).unwrap();
        }
        fn response(s: &mut TcpStream) -> [u8; 48] {
            let mut b = [0; 48];
            s.read_exact(&mut b).unwrap();
            b
        }
        submit(&mut client, 1, 0, 0, req(0, 9, 1, 0, 0), &[], false);
        assert_eq!(be32(&response(&mut client)[4..8]), 1);
        submit(&mut client, 2, 0, 0, req(1, 11, 1, 1, 0), &[], false);
        response(&mut client);
        submit(&mut client, 3, 0, 0, req(0x40, 0x5a, 1, 0, 0), &[], false);
        response(&mut client);
        submit(&mut client, 4, 0, 1, [0; 8], &[0; 4], true);
        let mut unlink = vec![];
        for n in [2, 5, 0x10001, 0, 0, 4, 0, 0, 0, 0, 0, 0] {
            put32(&mut unlink, n);
        }
        client.write_all(&unlink).unwrap();
        // A later request proves the preceding unlink has reached the server.
        submit(&mut client, 6, 0, 0, req(0, 5, 0, 0, 0), &[], false);
        assert_eq!(be32(&response(&mut client)[4..8]), 6);
        fn control(state: Arc<Mutex<Retirement>>, command: &str) -> String {
            let listener = TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0)).unwrap();
            let mut client = TcpStream::connect(listener.local_addr().unwrap()).unwrap();
            let (server, _) = listener.accept().unwrap();
            let worker = thread::spawn(move || control_connection(server, &state).unwrap());
            writeln!(client, "{command}").unwrap();
            let mut answer = String::new();
            BufReader::new(client).read_line(&mut answer).unwrap();
            worker.join().unwrap();
            answer
        }
        assert_eq!(control(shared.clone(), "status"), "22\n");
        assert_eq!(control(shared.clone(), "release"), "ok\n");
        let unlinked = response(&mut client);
        assert_eq!(
            (
                be32(&unlinked[0..4]),
                be32(&unlinked[4..8]),
                be32(&unlinked[20..24]) as i32
            ),
            (4, 5, -104)
        );
        assert_eq!(control(shared, "status"), "16\n");
        drop(client);
        worker.join().unwrap();
    }
}
