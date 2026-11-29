//! Per-alternate rate exclusions that Linux applies while it turns a UAC2
//! clock's RANGE into one alternate's rate table
//! (references/linux/sound/usb/format.c:421-480, `parse_uac2_sample_rate_range`).
//! Some interfaces report every rate of their shared clock on each alternate
//! although each alternate carries only some of them. The rules only remove
//! rates; they never add a rate or stand in for clock readback. The one rule
//! that adds a rate, Linux's fixed 48 kHz table for devices that do not answer
//! the RANGE request (`range_request_failed`), replaces a missing table and
//! never stands in for clock readback either. Like the
//! other source-backed descriptor corrections (`uac1_sampling_attribute_correction`
//! in `transport/clock.rs`) they apply only under `QuirkPolicy::SourceBacked`.

use super::*;
use crate::descriptors::DescriptorIter;

const CS_INTERFACE: u8 = 0x24;
/// UAC_AS_GENERAL and UAC_FORMAT_TYPE (include/uapi/linux/usb/audio.h:48-49).
const AS_GENERAL: u8 = 0x01;
const FORMAT_TYPE: u8 = 0x02;
/// MAX_NR_RATES (sound/usb/card.h:5).
const MAX_RATES: usize = 1024;

/// A device rule that limits which of the clock's rates one alternate carries.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum AlternateRateRule {
    /// PreSonus Studio 1810c `194f:010c`, 1824c `194f:010d` and 1824
    /// `194f:0107` (format.c:450-461), `s1810c_valid_sample_rate`
    /// (format.c:278-305): alt 1 up to 48 kHz, alt 2 88.2/96 kHz, alt 3 from
    /// 176.4 kHz, no rate on any other alternate. Upstream notes that
    /// configuring another rate hangs the device until a hard reset.
    PresonusStudio { alternate: u8 },
    /// Every Focusrite device, vendor `0x1235` as Linux matches it
    /// (format.c:463-466), `focusrite_valid_sample_rate` (format.c:322-406, the function at 340).
    /// `max_rate` is the 10-byte Format Type extension (bytes 6..9), or None
    /// for the alt 1/2/3 = 48/96/192 kHz convention.
    Focusrite {
        max_rate: Option<u32>,
        val_alt: bool,
        alternate: u8,
    },
}

/// First class-specific interface descriptor of this subtype, as
/// `snd_usb_find_csint_desc` finds it (sound/usb/helper.c:54-64).
fn find_csint(extra: &[u8], subtype: u8) -> Option<&[u8]> {
    DescriptorIter::new(extra).find(|descriptor| {
        descriptor.len() >= 3 && descriptor[1] == CS_INTERFACE && descriptor[2] == subtype
    })
}

impl AlternateRateRule {
    /// `alt_count` counts the interface's alternates including alt 0
    /// (`iface->num_altsetting`); `extra` is this alternate's class-specific
    /// interface descriptors.
    pub(super) fn for_alternate(
        source_backed: bool,
        usb_id: Option<(u16, u16)>,
        alternate: u8,
        alt_count: usize,
        extra: &[u8],
    ) -> Option<Self> {
        let (vendor, product) = usb_id.filter(|_| source_backed)?;
        if vendor == 0x194f && matches!(product, 0x010c | 0x010d | 0x0107) {
            return Some(Self::PresonusStudio { alternate });
        }
        if vendor != 0x1235 {
            return None;
        }
        let format = find_csint(extra, FORMAT_TYPE)?;
        let general = find_csint(extra, AS_GENERAL)?;
        // UAC2_AS_VAL_ALT_SETTINGS (0x02) readable: bmControls D2
        // (uac_v2v3_control_is_readable, include/linux/usb/audio-v2.h:34-37).
        let val_alt = general.get(4).is_some_and(|controls| controls & 0x04 != 0);
        if format[0] == 10 {
            let max_rate = u32::from_le_bytes(format.get(6..10)?.try_into().ok()?);
            return Some(Self::Focusrite {
                max_rate: Some(max_rate),
                val_alt,
                alternate,
            });
        }
        // No extension: only a VAL_ALT device with more than one streaming
        // alternate uses the alt-number convention (format.c:393-406).
        (val_alt && alt_count > 2 && (1..=3).contains(&alternate)).then_some(Self::Focusrite {
            max_rate: None,
            val_alt,
            alternate,
        })
    }

    pub(super) fn allows(self, rate: u32) -> bool {
        match self {
            Self::PresonusStudio { alternate } => match alternate {
                1 => rate <= 48_000,
                2 => rate == 88_200 || rate == 96_000,
                3 => rate >= 176_400,
                _ => false,
            },
            Self::Focusrite {
                max_rate: None,
                alternate,
                ..
            } => match alternate {
                1 => focusrite_rate_pair(rate, 48_000),
                2 => focusrite_rate_pair(rate, 96_000),
                3 => focusrite_rate_pair(rate, 192_000),
                _ => true,
            },
            Self::Focusrite {
                max_rate: Some(max_rate),
                val_alt: true,
                ..
            } => focusrite_rate_pair(rate, max_rate),
            // Without VAL_ALT every pair up to the maximum is valid
            // (format.c:374-388, the fallthrough switch).
            Self::Focusrite {
                max_rate: Some(max_rate),
                val_alt: false,
                ..
            } => match max_rate {
                192_000 | 96_000 | 48_000 => [48_000, 96_000, 192_000]
                    .into_iter()
                    .take_while(|&pair| pair <= max_rate)
                    .any(|pair| focusrite_rate_pair(rate, pair)),
                _ => true,
            },
        }
    }
}

/// `focusrite_rate_pair` (format.c:311-320).
fn focusrite_rate_pair(rate: u32, max_rate: u32) -> bool {
    match max_rate {
        48_000 => rate == 44_100 || rate == 48_000,
        96_000 => rate == 88_200 || rate == 96_000,
        192_000 => rate == 176_400 || rate == 192_000,
        _ => true,
    }
}

/// The discrete rates of `ranges` that `allows` keeps, each as a single-rate
/// range. Linux announces a RES = 1 triplet as a continuous range and builds
/// no table, so no rule applies to it (format.c:436-446); a RES = 0 triplet
/// is its minimum only (format.c:477-479).
pub(super) fn filter_alternate_rates(
    ranges: &[SamplingFrequencySubrange],
    allows: impl Fn(u32) -> bool,
) -> Vec<SamplingFrequencySubrange> {
    if ranges.iter().any(|range| range.res == 1) {
        return ranges.to_vec();
    }
    let mut kept = Vec::new();
    for range in ranges.iter().filter(|range| range.max >= range.min) {
        let mut rate = u64::from(range.min);
        while rate <= u64::from(range.max) && kept.len() < MAX_RATES {
            let hz = rate as u32;
            if allows(hz) {
                kept.push(SamplingFrequencySubrange {
                    min: hz,
                    max: hz,
                    res: 0,
                });
            }
            if range.res == 0 {
                break;
            }
            rate += u64::from(range.res);
        }
    }
    kept
}

/// Devices that do not answer the UAC2 sampling-frequency RANGE request and
/// run only at 48 kHz: Line 6 Helix, Helix Rack, Helix LT, HX Stomp, HX Stomp
/// XL, Pod Go (both IDs) and the Helix models from firmware 2.82, and the
/// RODECaster Pro (`line6_parse_audio_format_rates_quirk`,
/// references/linux/sound/usb/format.c:485-508).
const RANGE_UNSUPPORTED_48K: [(u16, u16); 11] = [
    (0x0e41, 0x4241),
    (0x0e41, 0x4242),
    (0x0e41, 0x4244),
    (0x0e41, 0x4246),
    (0x0e41, 0x4253),
    (0x0e41, 0x4247),
    (0x0e41, 0x4248),
    (0x0e41, 0x4249),
    (0x0e41, 0x424a),
    (0x0e41, 0x424b),
    (0x19f7, 0x0011),
];

/// The rate table for a UAC2 clock whose sampling-frequency RANGE request
/// failed at the transfer. On the exact IDs above Linux substitutes a fixed
/// 48 kHz table (`set_fixed_rate(fp, 48000, ...)`), but only when the first
/// RANGE read fails (format.c:646-661, `parse_audio_format_rates_v2v3`); a
/// reply that arrives malformed keeps its error. Every other device keeps
/// the error, so no rate is published.
///
/// SourceBacked only. Unlike the alternate rules above, this adds a rate the
/// device never reported, it is unverified on hardware, and a one-rate table
/// lets the clock count as always valid as on Linux (clock.c:197-207,
/// `fmt->nr_rates == 1`). Under the default policy an exact 48 kHz request
/// still negotiates as before.
pub(super) fn range_request_failed(
    usb_id: Option<(u16, u16)>,
    source_backed: bool,
    error: String,
) -> Result<Vec<SamplingFrequencySubrange>, String> {
    // A vanished device is not one that lacks the request: keep the error, so
    // it is reported as a lost device rather than masked by the fixed table.
    if !source_backed
        || !usb_id.is_some_and(|id| RANGE_UNSUPPORTED_48K.contains(&id))
        || crate::error::is_device_gone(&error)
    {
        return Err(error);
    }
    log_info!("[USB] Sampling-frequency RANGE unavailable ({error}); using the fixed 48 kHz table");
    Ok(vec![SamplingFrequencySubrange {
        min: 48_000,
        max: 48_000,
        res: 0,
    }])
}

#[cfg(test)]
mod tests {
    use super::*;

    const FOCUSRITE: Option<(u16, u16)> = Some((0x1235, 0x8211));

    // DESC2-3: Line 6 Helix/HX/Pod Go and the RØDECaster Pro do not answer
    // the UAC2 sampling-frequency RANGE request; Linux then uses a fixed
    // 48 kHz table (line6_parse_audio_format_rates_quirk, format.c:485-508,
    // applied when the first RANGE read fails, format.c:646-661).
    #[test]
    fn a_failed_range_request_gets_the_fixed_48k_table_on_the_listed_ids_only() {
        let fixed = vec![SamplingFrequencySubrange {
            min: 48_000,
            max: 48_000,
            res: 0,
        }];
        let ids = [
            (0x0e41, 0x4241),
            (0x0e41, 0x4242),
            (0x0e41, 0x4244),
            (0x0e41, 0x4246),
            (0x0e41, 0x4253),
            (0x0e41, 0x4247),
            (0x0e41, 0x4248),
            (0x0e41, 0x4249),
            (0x0e41, 0x424a),
            (0x0e41, 0x424b),
            (0x19f7, 0x0011),
        ];
        for id in ids {
            assert_eq!(
                range_request_failed(Some(id), true, "stall".into()),
                Ok(fixed.clone()),
                "{id:04x?}"
            );
            // SourceBacked only.
            assert_eq!(
                range_request_failed(Some(id), false, "stall".into()),
                Err("stall".into())
            );
        }
        // The alternate publishes 48 kHz, which both planners enumerate.
        assert_eq!(
            super::super::clock::representative_sample_rates_from_ranges(&fixed),
            vec![48_000]
        );
        // Exact VID:PID, as Linux matches chip->usb_id.
        for other in [
            Some((0x0e41, 0x4240)),
            Some((0x0e41, 0x5241)),
            Some((0x19f7, 0x0012)),
            None,
        ] {
            assert_eq!(
                range_request_failed(other, true, "stall".into()),
                Err("stall".into())
            );
        }
    }

    // A device that vanished is not one that does not support RANGE: the
    // error stays an error (DeviceLost upstream), on the listed ids too.
    #[test]
    fn a_vanished_device_keeps_its_range_error() {
        for error in [
            "Failed to read sampling-frequency range: No such device (it may have been disconnected)",
            "Failed to read sampling-frequency range: Input/Output Error (os error 19)",
        ] {
            assert_eq!(
                range_request_failed(Some((0x0e41, 0x4241)), true, error.into()),
                Err(error.into())
            );
        }
    }

    /// UAC2 AS_GENERAL (Table 4-27) with the given bmControls.
    fn as_general(controls: u8) -> Vec<u8> {
        vec![16, 0x24, 0x01, 1, controls, 1, 1, 0, 0, 0, 2, 0, 0, 0, 0, 0]
    }

    /// UAC2 Format Type I, standard 6 bytes or Focusrite's 10 with max rate.
    fn format_type(max_rate: Option<u32>) -> Vec<u8> {
        let mut bytes = vec![6, 0x24, 0x02, 0x01, 4, 24];
        if let Some(rate) = max_rate {
            bytes[0] = 10;
            bytes.extend_from_slice(&rate.to_le_bytes());
        }
        bytes
    }

    fn extra(controls: u8, max_rate: Option<u32>) -> Vec<u8> {
        [as_general(controls), format_type(max_rate)].concat()
    }

    const ALL: [u32; 6] = [44_100, 48_000, 88_200, 96_000, 176_400, 192_000];

    fn allowed(rule: Option<AlternateRateRule>) -> Vec<u32> {
        let rule = rule.expect("rule applies");
        ALL.into_iter().filter(|&rate| rule.allows(rate)).collect()
    }

    #[test]
    fn focusrite_max_rate_without_val_alt_allows_every_pair_up_to_it() {
        let rule =
            AlternateRateRule::for_alternate(true, FOCUSRITE, 2, 4, &extra(0x00, Some(96_000)));
        assert_eq!(allowed(rule), vec![44_100, 48_000, 88_200, 96_000]);
        let rule =
            AlternateRateRule::for_alternate(true, FOCUSRITE, 3, 4, &extra(0x00, Some(192_000)));
        assert_eq!(allowed(rule), ALL.to_vec());
    }

    #[test]
    fn focusrite_max_rate_with_val_alt_allows_only_its_pair() {
        // bmControls D3..2 = 0b01: Valid Alternate Settings readable.
        let rule =
            AlternateRateRule::for_alternate(true, FOCUSRITE, 2, 4, &extra(0x04, Some(96_000)));
        assert_eq!(allowed(rule), vec![88_200, 96_000]);
        let rule =
            AlternateRateRule::for_alternate(true, FOCUSRITE, 1, 4, &extra(0x04, Some(48_000)));
        assert_eq!(allowed(rule), vec![44_100, 48_000]);
    }

    #[test]
    fn focusrite_convention_needs_val_alt_and_several_alternates() {
        // Scarlett 18i8 3rd Gen playback: no max rate, VAL_ALT, alt 1..3.
        for (alternate, pair) in [
            (1, [44_100, 48_000]),
            (2, [88_200, 96_000]),
            (3, [176_400, 192_000]),
        ] {
            let rule =
                AlternateRateRule::for_alternate(true, FOCUSRITE, alternate, 4, &extra(0x04, None));
            assert_eq!(allowed(rule), pair.to_vec());
        }
        // num_altsetting <= 2 (alt 0 and one more), no VAL_ALT, or alt 4: no rule.
        assert_eq!(
            AlternateRateRule::for_alternate(true, FOCUSRITE, 1, 2, &extra(0x04, None)),
            None
        );
        assert_eq!(
            AlternateRateRule::for_alternate(true, FOCUSRITE, 1, 4, &extra(0x00, None)),
            None
        );
        assert_eq!(
            AlternateRateRule::for_alternate(true, FOCUSRITE, 4, 5, &extra(0x04, None)),
            None
        );
        // Missing class-specific descriptors: no rule.
        assert_eq!(
            AlternateRateRule::for_alternate(true, FOCUSRITE, 1, 4, &as_general(0x04)),
            None
        );
        assert_eq!(
            AlternateRateRule::for_alternate(true, FOCUSRITE, 1, 4, &format_type(Some(48_000))),
            None
        );
    }

    #[test]
    fn focusrite_rule_is_vendor_scoped_and_source_backed() {
        let bytes = extra(0x04, Some(48_000));
        assert_eq!(
            AlternateRateRule::for_alternate(true, Some((0x1234, 0x8211)), 1, 4, &bytes),
            None
        );
        assert_eq!(
            AlternateRateRule::for_alternate(false, FOCUSRITE, 1, 4, &bytes),
            None
        );
        assert_eq!(
            AlternateRateRule::for_alternate(true, None, 1, 4, &bytes),
            None
        );
    }

    #[test]
    fn presonus_studio_rates_follow_the_alternate() {
        for product in [0x010c, 0x010d, 0x0107] {
            let id = Some((0x194f, product));
            let rule = |alternate| AlternateRateRule::for_alternate(true, id, alternate, 4, &[]);
            assert_eq!(allowed(rule(1)), vec![44_100, 48_000]);
            assert_eq!(allowed(rule(2)), vec![88_200, 96_000]);
            assert_eq!(allowed(rule(3)), vec![176_400, 192_000]);
            assert_eq!(allowed(rule(4)), Vec::<u32>::new());
            assert!(rule(1).unwrap().allows(32_000));
        }
        assert_eq!(
            AlternateRateRule::for_alternate(true, Some((0x194f, 0x010b)), 1, 4, &[]),
            None
        );
        assert_eq!(
            AlternateRateRule::for_alternate(false, Some((0x194f, 0x010c)), 1, 4, &[]),
            None
        );
    }

    #[test]
    fn filtering_expands_discrete_ranges_and_leaves_continuous_ones() {
        let range = |min, max, res| SamplingFrequencySubrange { min, max, res };
        let fixed = |rate| range(rate, rate, 0);
        let pair_48 = |rate: u32| rate == 44_100 || rate == 48_000;
        assert_eq!(
            filter_alternate_rates(&[fixed(44_100), range(48_000, 192_000, 48_000)], pair_48),
            vec![fixed(44_100), fixed(48_000)]
        );
        let continuous = [range(44_100, 192_000, 1)];
        assert_eq!(
            filter_alternate_rates(&continuous, pair_48),
            continuous.to_vec()
        );
        assert!(filter_alternate_rates(&[fixed(96_000)], pair_48).is_empty());
    }
}
