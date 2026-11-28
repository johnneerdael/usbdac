//! Exact-ID Feature Unit rules from the Linux mixer (`references/linux/sound/usb/
//! mixer.c` and `mixer_maps.c`, pinned snapshot): units ALSA never sends a
//! request to, a unit it keeps out of the master volume, and the two master
//! and channel configuration quirks of `parse_audio_feature_unit`.
//!
//! These are safety rules: they stop the library touching a unit whose firmware
//! locks up or misbehaves, or reporting an attenuation through a control that
//! does not attenuate. So they apply under every [`QuirkPolicy`]
//! (crate::quirk::QuirkPolicy), the default `VerifiedOnly` included, and not
//! only under `SourceBacked`. None of them has been checked on hardware here.
//! Every row is keyed on the exact VID:PID (and unit ID) ALSA names.

/// What the volume discovery may do with one Feature Unit of one device.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum FeatureUnitRule {
    /// ALSA's `{ id, NULL }` map entry (`check_ignored_ctl`, mixer.c:133-139,
    /// applied before any request in `__build_feature_ctl`, mixer.c:1913-1915):
    /// no control request of any kind may reach the unit. The topology walk
    /// still passes through it.
    DoNotTouch,
    /// ALSA keeps the unit but renames it so that userspace does not adopt it
    /// as the stream's master volume. The library never uses it for the
    /// start-up attenuation or the volume control, and sends it no request.
    NotMasterVolume,
}

/// One `mixer_maps.c` row: the device, the unit, the rule, and the source line.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct FeatureUnitRuleEntry {
    pub(crate) vendor_id: u16,
    pub(crate) product_id: u16,
    pub(crate) unit_id: u8,
    pub(crate) rule: FeatureUnitRule,
    /// The `mixer_maps.c` line of the map entry.
    pub(crate) source_line: u32,
}

const fn entry(
    vendor_id: u16,
    product_id: u16,
    unit_id: u8,
    rule: FeatureUnitRule,
    source_line: u32,
) -> FeatureUnitRuleEntry {
    FeatureUnitRuleEntry {
        vendor_id,
        product_id,
        unit_id,
        rule,
        source_line,
    }
}

use FeatureUnitRule::{DoNotTouch, NotMasterVolume};

/// `mixer_maps.c` (pinned snapshot) rows that keep a playback volume route off a
/// unit. Rename-only rows that do not bear on volume adoption, dB-map rows
/// (VOL-6) and capture-only units are not here.
pub(crate) const FEATURE_UNIT_RULES: &[FeatureUnitRuleEntry] = &[
    // mixer_maps.c:325-331 (scms_usb3318_map): "some (all?) SCMS USB3318
    // devices are affected by a firmware lock up when anything attempts to
    // access FU 10 (control)". KEF X300A (658-662) and Arcam rPAC (663-667).
    entry(0x27ac, 0x1000, 10, DoNotTouch, 329),
    entry(0x25c4, 0x0003, 10, DoNotTouch, 329),
    // mixer_maps.c:364-375 (dell_alc4020_map, used at 617-620): the Dell dock's
    // ALC4020 "got screwed up when zero volume is passed; just skip it". Unit 4
    // is its extension unit, which the volume discovery never addresses; it is
    // listed so that the table matches the map.
    entry(0x0bda, 0x4014, 4, DoNotTouch, 371),
    entry(0x0bda, 0x4014, 16, DoNotTouch, 372),
    entry(0x0bda, 0x4014, 19, DoNotTouch, 373),
    // mixer_maps.c:516-540: Audient iD14 MkI (638-642), iD14 MkII (648-652) and
    // iD24 (653-657). FU 12 "sits in the monitor-mixer branch and does not apply
    // volume to all of its channels; when userspace adopts it as the master
    // playback volume, the left main output stays at 0 dB". ALSA names it
    // "Monitor Mix Playback" so that it is not the stream master.
    entry(0x2708, 0x0002, 12, NotMasterVolume, 525),
    entry(0x2708, 0x0008, 12, NotMasterVolume, 525),
    entry(0x2708, 0x000d, 12, NotMasterVolume, 538),
];

/// The rule for `unit_id` of the device `vendor_id:product_id`, if any.
pub(crate) fn feature_unit_rule(
    vendor_id: u16,
    product_id: u16,
    unit_id: u8,
) -> Option<FeatureUnitRule> {
    FEATURE_UNIT_RULES
        .iter()
        .find(|row| {
            row.vendor_id == vendor_id && row.product_id == product_id && row.unit_id == unit_id
        })
        .map(|row| row.rule)
}

/// The master and channel configuration quirks of `parse_audio_feature_unit`
/// (mixer.c:2265-2280), which apply to every Feature Unit of the device.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum FeatureUnitChannelRule {
    /// TI PCM2702, USB_ID(0x08bb, 0x2702): "disable non-functional volume
    /// control", `master_bits &= ~UAC_CONTROL_BIT(UAC_FU_VOLUME)`. The per-channel
    /// volumes are the ones that work (linex_map, mixer_maps.c:212-216:
    /// "FU: master volume - left / right / mute").
    ClearMasterVolumeBit,
    /// Tenx TP6911 Audio Headset, USB_ID(0x1130, 0xf211): "disable non-functional
    /// volume control", `channels = 0`. Only the master controls are built.
    NoChannelControls,
}

/// The channel rule of `vendor_id:product_id`, if any.
pub(crate) fn feature_unit_channel_rule(
    vendor_id: u16,
    product_id: u16,
) -> Option<FeatureUnitChannelRule> {
    match (vendor_id, product_id) {
        (0x08bb, 0x2702) => Some(FeatureUnitChannelRule::ClearMasterVolumeBit),
        (0x1130, 0xf211) => Some(FeatureUnitChannelRule::NoChannelControls),
        _ => None,
    }
}

impl FeatureUnitChannelRule {
    /// The unit's bmaControls as ALSA sees them after the rule. The bit ALSA
    /// clears is `UAC_CONTROL_BIT(UAC_FU_VOLUME)`, `1 << (2 - 1)`, of the master
    /// word: the volume bit of a UAC 1.0 unit (`audio_feature_info` index 1), as
    /// the PCM2702 is. On a UAC 2.0 or 3.0 unit the same bit is the write half of
    /// the master mute pair, and clearing it there, as ALSA does, leaves the
    /// master mute read-only.
    pub(crate) fn apply(self, controls: &[u32]) -> Vec<u32> {
        match self {
            Self::ClearMasterVolumeBit => {
                let mut controls = controls.to_vec();
                if let Some(master) = controls.first_mut() {
                    *master &= !(1 << 1);
                }
                controls
            }
            // Only the master word is left.
            Self::NoChannelControls => controls.iter().take(1).copied().collect(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rules_are_exact_to_the_device_and_the_unit() {
        assert_eq!(feature_unit_rule(0x27ac, 0x1000, 10), Some(DoNotTouch));
        assert_eq!(feature_unit_rule(0x25c4, 0x0003, 10), Some(DoNotTouch));
        assert_eq!(feature_unit_rule(0x27ac, 0x1000, 11), None);
        assert_eq!(feature_unit_rule(0x27ac, 0x1001, 10), None);
        assert_eq!(feature_unit_rule(0x0bda, 0x4014, 16), Some(DoNotTouch));
        assert_eq!(feature_unit_rule(0x0bda, 0x4014, 19), Some(DoNotTouch));
        assert_eq!(feature_unit_rule(0x0bda, 0x4015, 16), None);
        for product in [0x0002, 0x0008, 0x000d] {
            assert_eq!(
                feature_unit_rule(0x2708, product, 12),
                Some(NotMasterVolume)
            );
        }
        // EVO4 only renames FU 10 to "Master Playback" (mixer_maps.c:508-514).
        assert_eq!(feature_unit_rule(0x2708, 0x0006, 12), None);
        assert_eq!(feature_unit_rule(0x2708, 0x0006, 10), None);
    }

    #[test]
    fn the_channel_rules_follow_parse_audio_feature_unit() {
        let rule = feature_unit_channel_rule(0x08bb, 0x2702).unwrap();
        assert_eq!(rule.apply(&[0b11, 0b10, 0b10]), vec![0b01, 0b10, 0b10]);
        let rule = feature_unit_channel_rule(0x1130, 0xf211).unwrap();
        assert_eq!(rule.apply(&[0b11, 0b10, 0b10]), vec![0b11]);
        assert_eq!(feature_unit_channel_rule(0x08bb, 0x2703), None);
        assert_eq!(feature_unit_channel_rule(0x1130, 0xf212), None);
    }
}
