//! `QUIRK_FLAG_FORCE_IFACE_RESET`: alternate 0 and back around an OUT stop
//! and restart inside a stream.
//!
//! Linux documents the flag as "Force an interface reset whenever stopping &
//! restarting a stream (e.g. after xrun)" (`references/linux/sound/usb/usbaudio.h:215-217`).
//! When a flagged device's OUT endpoint stops, `snd_usb_endpoint_stop` marks
//! the interface for setup (`endpoint.c:1714-1719`), and the next prepare
//! deselects the alternate and selects it again before the URBs are
//! resubmitted (`snd_usb_endpoint_prepare`, `endpoint.c:1501-1533`), with
//! `QUIRK_FLAG_IFACE_DELAY`'s 50 ms after each SET_INTERFACE
//! (`endpoint_set_interface`, `endpoint.c:950-951`).
//!
//! Here the only stop and restart inside a stream is a flush that cancels the
//! transfers on the bus (`DacConfig::cancel_in_flight_on_flush`, the default
//! on seek and track change): a pause and an underrun keep the endpoint
//! running with silence, and every stream open already selects alternate 0
//! before the stream's alternate. On a flagged device such a flush cancels
//! every OUT transfer (the SET_INTERFACE would end them anyway) and the
//! explicit feedback IN transfers, waits until libusb has handed all of them
//! back, sends alternate 0 then the stream's alternate (each through the
//! common helper, so with the -EPROTO retry and `InterfaceDelayMs`), and only
//! then resubmits.
//!
//! The clock is kept. Linux re-programs a UAC2/UAC3 clock only when its rate
//! changes (`init_sample_rate`, `endpoint.c:1439-1463`: `clock->need_setup` is
//! not set by the flag), so no clock request is sent. A UAC1 rate is a
//! property of the endpoint, which Linux sets again at every endpoint
//! configuration (`endpoint.c:1487-1491`, after the alternate at
//! `endpoint.c:1510-1517` for UAC1); the stream open here sets it after the
//! alternate too, so the reset repeats that SET_CUR, and its read-back when the
//! open proved the rate by one ([`Uac1RateReplay`]).
//!
//! A stream that cannot be restarted in place this way keeps the bus running
//! on a flagged device instead of stopping it: implicit feedback (the OUT
//! pacing comes from IN transfers the reset would end), a duplex capture, a
//! playback-first bootstrap and a vendor PCM profile, which have their own
//! activation sequences. Then nothing stops, so there is nothing to reset;
//! the old position plays out, as with `cancel_in_flight_on_flush = false`.

use log::warn as log_warn;

/// What the output thread does with the transfers on the bus at a flush.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum FlushRestart {
    /// `cancel_in_flight_on_flush` is off: the queue plays out.
    PlayOut,
    /// Cancel the transfers of the old position; the interface is untouched.
    CancelStale,
    /// Flagged device: cancel everything on the bus, reset the interface,
    /// then resubmit.
    ResetInterface,
    /// Flagged device whose stream cannot restart in place: the queue plays
    /// out rather than stopping without the reset.
    PlayOutWithoutReset,
}

/// Decided once per stream. `force_reset`: the device has the flag;
/// `restartable`: the stream can be restarted in place (see the module).
pub(super) fn flush_restart(
    cancel_on_flush: bool,
    force_reset: bool,
    restartable: bool,
) -> FlushRestart {
    match (cancel_on_flush, force_reset, restartable) {
        (false, _, _) => FlushRestart::PlayOut,
        (true, false, _) => FlushRestart::CancelStale,
        (true, true, true) => FlushRestart::ResetInterface,
        (true, true, false) => FlushRestart::PlayOutWithoutReset,
    }
}

/// The transfers an interface-reset flush cancels: none when the shared rule
/// (`flush_cancel_targets`) finds nothing of the old position to cut (then
/// nothing stops), otherwise every transfer in flight. `in_flight` is one
/// item per slot.
pub(super) fn reset_targets(
    stale: &[usize],
    in_flight: impl IntoIterator<Item = bool>,
) -> Vec<usize> {
    if stale.is_empty() {
        return Vec::new();
    }
    in_flight
        .into_iter()
        .enumerate()
        .filter(|(_, in_flight)| *in_flight)
        .map(|(index, _)| index)
        .collect()
}

/// A UAC1 endpoint rate the stream open set after the alternate.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct Uac1RateReplay {
    pub(super) endpoint: u8,
    pub(super) rate: u32,
    /// The open proved the rate by an exact read-back: read it again.
    pub(super) read_back: bool,
}

/// What the reset sends, fixed when the stream opens.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct InterfaceResetPlan {
    pub(super) interface: u8,
    pub(super) alternate: u8,
    pub(super) uac1_rate: Option<Uac1RateReplay>,
}

/// The requests of a reset, apart from libusb so the host tests can record
/// them.
pub(super) trait InterfaceResetBus {
    /// SET_INTERFACE through the common helper (retry, interface delay).
    fn set_interface(&mut self, interface: u8, alternate: u8) -> Result<(), String>;
    /// UAC1 endpoint SAMPLING_FREQ_CONTROL SET_CUR.
    fn set_uac1_rate(&mut self, interface: u8, endpoint: u8, rate: u32) -> Result<(), String>;
    /// UAC1 endpoint SAMPLING_FREQ_CONTROL GET_CUR.
    fn get_uac1_rate(&mut self, interface: u8, endpoint: u8) -> Result<u32, String>;
}

/// How a reset ended when it did not fail.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) enum ResetOutcome {
    /// The interface is back on the stream's alternate, any rate as before.
    Restored,
    /// Back on the alternate, but the UAC1 rate the open proved could not be
    /// read again: the stream continues and must no longer be reported
    /// rate-verified.
    RateUnverified(String),
}

/// Alternate 0, the stream's alternate, then a UAC1 rate replay. A failed
/// SET_INTERFACE, a gone device, and a UAC1 read-back of another positive
/// rate end the stream.
pub(super) fn reset_interface(
    plan: &InterfaceResetPlan,
    bus: &mut impl InterfaceResetBus,
) -> Result<ResetOutcome, String> {
    bus.set_interface(plan.interface, 0).map_err(|error| {
        format!(
            "interface reset: alt 0 on interface {}: {error}",
            plan.interface
        )
    })?;
    bus.set_interface(plan.interface, plan.alternate)
        .map_err(|error| {
            format!(
                "interface reset: alt {} on interface {}: {error}",
                plan.alternate, plan.interface
            )
        })?;
    let Some(replay) = plan.uac1_rate else {
        return Ok(ResetOutcome::Restored);
    };
    // As at open, a stalled SET is not fatal by itself: the read-back says
    // whether the endpoint runs the rate.
    if let Err(error) = bus.set_uac1_rate(plan.interface, replay.endpoint, replay.rate) {
        if crate::error::is_device_gone(&error) {
            return Err(format!("interface reset: UAC1 rate: {error}"));
        }
        log_warn!(
            "[USB] interface reset: UAC1 endpoint 0x{:02x} SET_CUR {} Hz failed: {error}",
            replay.endpoint,
            replay.rate
        );
    }
    if !replay.read_back {
        return Ok(ResetOutcome::Restored);
    }
    match bus.get_uac1_rate(plan.interface, replay.endpoint) {
        Ok(rate) if rate == replay.rate => Ok(ResetOutcome::Restored),
        Ok(rate) if rate > 0 => Err(format!(
            "interface reset: UAC1 endpoint 0x{:02x} reads back {rate} Hz, not {} Hz",
            replay.endpoint, replay.rate
        )),
        Ok(_) => Ok(ResetOutcome::RateUnverified(
            "UAC1 rate read back as 0 Hz after the interface reset".into(),
        )),
        Err(error) if crate::error::is_device_gone(&error) => {
            Err(format!("interface reset: UAC1 rate: {error}"))
        }
        Err(error) => Ok(ResetOutcome::RateUnverified(format!(
            "UAC1 rate read-back failed after the interface reset: {error}"
        ))),
    }
}

/// A reset whose UAC1 rate can no longer be read back: with a verified rate
/// required (`DacConfig::require_verified_rate`, the default, or
/// `Quirk::RequireVerifiedRate`) the stream ends, as an open without the
/// proof would be refused; otherwise it continues and is reported
/// rate-unverified from now on.
pub(super) fn admit_unverified_after_reset(
    require_verified_rate: bool,
    reason: &str,
) -> Result<(), String> {
    if require_verified_rate {
        Err(format!("{reason}; a verified rate is required"))
    } else {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Clone, Copy, Debug, PartialEq, Eq)]
    enum Request {
        SetInterface(u8, u8),
        SetRate(u8, u32),
        GetRate(u8),
    }

    /// A fake device recording the reset's requests.
    #[derive(Default)]
    struct FakeDevice {
        requests: Vec<Request>,
        /// SET_INTERFACE to this alternate fails.
        fail_alternate: Option<u8>,
        set_rate_error: Option<String>,
        /// The UAC1 GET_CUR reply; `None` answers the rate last set.
        reported_rate: Option<Result<u32, String>>,
        rate: u32,
    }

    impl InterfaceResetBus for FakeDevice {
        fn set_interface(&mut self, interface: u8, alternate: u8) -> Result<(), String> {
            self.requests
                .push(Request::SetInterface(interface, alternate));
            if self.fail_alternate == Some(alternate) {
                return Err("No such device (os error 19)".into());
            }
            Ok(())
        }

        fn set_uac1_rate(&mut self, _interface: u8, endpoint: u8, rate: u32) -> Result<(), String> {
            self.requests.push(Request::SetRate(endpoint, rate));
            if let Some(error) = self.set_rate_error.clone() {
                return Err(error);
            }
            self.rate = rate;
            Ok(())
        }

        fn get_uac1_rate(&mut self, _interface: u8, endpoint: u8) -> Result<u32, String> {
            self.requests.push(Request::GetRate(endpoint));
            self.reported_rate.clone().unwrap_or(Ok(self.rate))
        }
    }

    fn uac2_plan() -> InterfaceResetPlan {
        InterfaceResetPlan {
            interface: 1,
            alternate: 2,
            uac1_rate: None,
        }
    }

    fn uac1_plan(read_back: bool) -> InterfaceResetPlan {
        InterfaceResetPlan {
            interface: 1,
            alternate: 1,
            uac1_rate: Some(Uac1RateReplay {
                endpoint: 0x01,
                rate: 48_000,
                read_back,
            }),
        }
    }

    /// The requests one flush sends, as the output loop decides them.
    fn flush(
        cancel_on_flush: bool,
        flagged: bool,
        restartable: bool,
    ) -> (FlushRestart, Vec<Request>) {
        let mut device = FakeDevice::default();
        let restart = flush_restart(cancel_on_flush, flagged, restartable);
        if restart == FlushRestart::ResetInterface {
            assert_eq!(
                reset_interface(&uac2_plan(), &mut device),
                Ok(ResetOutcome::Restored)
            );
        }
        (restart, device.requests)
    }

    // endpoint.c:1714-1719 then 1501-1533: stop marks the OUT interface for
    // setup; the restart sends alt 0, then alt N, and no clock request.
    #[test]
    fn a_flush_on_a_flagged_device_sends_alt_zero_then_the_stream_alternate() {
        assert_eq!(
            flush(true, true, true),
            (
                FlushRestart::ResetInterface,
                vec![Request::SetInterface(1, 0), Request::SetInterface(1, 2)]
            )
        );
    }

    #[test]
    fn an_unflagged_device_keeps_its_interface_across_a_flush() {
        assert_eq!(
            flush(true, false, true),
            (FlushRestart::CancelStale, vec![])
        );
        assert_eq!(
            flush(true, false, false),
            (FlushRestart::CancelStale, vec![])
        );
    }

    #[test]
    fn without_cancelling_nothing_stops_so_nothing_is_reset() {
        for (flagged, restartable) in [(true, true), (true, false), (false, true)] {
            assert_eq!(
                flush(false, flagged, restartable),
                (FlushRestart::PlayOut, vec![])
            );
        }
    }

    #[test]
    fn a_flagged_stream_that_cannot_restart_in_place_is_never_stopped() {
        assert_eq!(
            flush(true, true, false),
            (FlushRestart::PlayOutWithoutReset, vec![])
        );
    }

    #[test]
    fn the_reset_stops_everything_on_the_bus_but_only_when_the_flush_cuts_something() {
        // (in flight) per slot: old music, old silence, idle, new silence, new music.
        let in_flight = [true, true, false, true, true];
        assert_eq!(reset_targets(&[0, 1], in_flight), vec![0, 1, 3, 4]);
        assert!(reset_targets(&[], in_flight).is_empty());
    }

    // UAC1: the rate is per endpoint, set after the alternate at every
    // configuration (endpoint.c:1487-1491, 1510-1517), as the open does.
    #[test]
    fn a_uac1_endpoint_rate_is_set_again_after_the_alternate() {
        let mut device = FakeDevice::default();
        assert_eq!(
            reset_interface(&uac1_plan(true), &mut device),
            Ok(ResetOutcome::Restored)
        );
        assert_eq!(
            device.requests,
            vec![
                Request::SetInterface(1, 0),
                Request::SetInterface(1, 1),
                Request::SetRate(0x01, 48_000),
                Request::GetRate(0x01),
            ]
        );
        let mut device = FakeDevice::default();
        reset_interface(&uac1_plan(false), &mut device).unwrap();
        assert_eq!(
            device.requests.last(),
            Some(&Request::SetRate(0x01, 48_000))
        );
    }

    #[test]
    fn a_uac1_rate_that_reads_back_differently_ends_the_stream() {
        let mut device = FakeDevice {
            reported_rate: Some(Ok(44_100)),
            ..Default::default()
        };
        assert!(reset_interface(&uac1_plan(true), &mut device).is_err());
    }

    #[test]
    fn a_uac1_rate_that_cannot_be_read_again_is_no_longer_verified() {
        for reply in [Err("Broken pipe (os error 32)".to_string()), Ok(0)] {
            let mut device = FakeDevice {
                reported_rate: Some(reply.clone()),
                ..Default::default()
            };
            assert!(
                matches!(
                    reset_interface(&uac1_plan(true), &mut device),
                    Ok(ResetOutcome::RateUnverified(_))
                ),
                "{reply:?}"
            );
        }
        // A stalled SET is reported by the read-back, as at open.
        let mut device = FakeDevice {
            set_rate_error: Some("Broken pipe (os error 32)".into()),
            reported_rate: Some(Ok(48_000)),
            ..Default::default()
        };
        assert_eq!(
            reset_interface(&uac1_plan(true), &mut device),
            Ok(ResetOutcome::Restored)
        );
    }

    #[test]
    fn a_failed_set_interface_or_gone_device_ends_the_stream() {
        for alternate in [0, 2] {
            let mut device = FakeDevice {
                fail_alternate: Some(alternate),
                ..Default::default()
            };
            assert!(reset_interface(&uac2_plan(), &mut device).is_err());
        }
        let mut device = FakeDevice {
            set_rate_error: Some("No such device (os error 19)".into()),
            ..Default::default()
        };
        assert!(reset_interface(&uac1_plan(true), &mut device).is_err());
        let mut device = FakeDevice {
            reported_rate: Some(Err("No such device (os error 19)".into())),
            ..Default::default()
        };
        assert!(reset_interface(&uac1_plan(true), &mut device).is_err());
    }

    #[test]
    fn a_lost_rate_proof_ends_the_stream_only_when_a_verified_rate_is_required() {
        assert!(admit_unverified_after_reset(true, "read-back failed").is_err());
        assert_eq!(
            admit_unverified_after_reset(false, "read-back failed"),
            Ok(())
        );
    }
}
