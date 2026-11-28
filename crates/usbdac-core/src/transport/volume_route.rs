//! The descriptor side of the Feature Unit volume route: the AudioControl
//! topology, the walk from a stream's USB Input Terminal to its Feature Units,
//! the unit set those resolve to, and the route type built from them. No
//! control transfer is sent here except through the `take` callback of
//! [`walk_volume_paths`].

use super::*;
use crate::volume_control::{SameRoute, VolumeCurve};

/// The Feature Units one playback route drives together: one per path from the
/// stream's USB Input Terminal to a non-USB Output Terminal, the first with a
/// usable volume walking from the IT (VOL-2 of the 2026-11-28 grounding review
/// and its controller ruling; units in series behind it are not touched). The start-up
/// step, the original-level record, hand-back, writes and mute cover all of
/// them; the route counts as controlled only if all of them were made safe.
///
/// Never empty. The first unit is the primary: its range is the control's range
/// and its level is the level the volume state reports. The others follow it in
/// dB (see `HardwareVolumeRoute::targets`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct HardwareVolumeRoute {
    pub(super) units: Vec<HardwareVolumeControl>,
    /// The candidate units the descriptors put on the route, which `units`
    /// were built from.
    pub(super) unit_set: VolumeUnitSet,
}

/// The Feature Units a stream's terminal resolves to from the descriptors
/// alone, before any control transfer: the AudioControl interface, the unit
/// IDs, sorted, and the stream's channel count (a unit without a master volume
/// is driven per channel, so a wider stream needs more of its channels). Two
/// streams with the same set play through the same units and channels.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct VolumeUnitSet {
    pub(super) interface_number: u8,
    pub(super) unit_ids: Vec<u8>,
    pub(super) channels: u16,
}

#[derive(Debug, Clone)]
pub(super) struct AudioControlTopology {
    pub(super) interface_number: u8,
    pub(super) protocol: AudioControlProtocol,
    pub(super) streaming_interfaces: Vec<u8>,
    pub(super) input_terminals: Vec<InputTerminal>,
    pub(super) feature_units: Vec<FeatureUnit>,
    pub(super) output_terminals: Vec<OutputTerminal>,
    pub(super) sources: Vec<(u8, Vec<u8>)>,
}

pub(super) fn parse_audio_control_topologies(
    device: &Device<Context>,
) -> Result<Vec<AudioControlTopology>, String> {
    let config_descriptor = device
        .active_config_descriptor()
        .map_err(|error| format!("Failed to read active USB config descriptor: {}", error))?;
    let parser = AudioControlParser;
    let mut topologies = Vec::new();

    for interface in config_descriptor.interfaces() {
        for descriptor in interface.descriptors() {
            if descriptor.class_code() != USB_CLASS_AUDIO
                || descriptor.sub_class_code() != USB_SUBCLASS_AUDIOCONTROL
            {
                continue;
            }

            if descriptor.protocol_code() == 0x30 {
                let mut topology = AudioControlTopology {
                    interface_number: descriptor.interface_number(),
                    protocol: AudioControlProtocol::Uac3,
                    streaming_interfaces: Vec::new(),
                    input_terminals: Vec::new(),
                    feature_units: Vec::new(),
                    output_terminals: Vec::new(),
                    sources: Vec::new(),
                };
                for d in DescriptorIter::new(descriptor.extra()).filter(|d| d.get(1) == Some(&0x24))
                {
                    match d.get(2).copied() {
                        Some(2) => {
                            let t = crate::descriptors::uac3::parse_input_terminal(d)
                                .map_err(|e| e.to_string())?;
                            topology.input_terminals.push(InputTerminal {
                                b_terminal_id: t.id,
                                w_terminal_type: t.terminal_type,
                                b_assoc_terminal: t.associated_terminal,
                                b_c_source_id: t.clock_id,
                                b_nr_channels: 0,
                                w_channel_config: 0,
                                i_terminal: 0,
                            });
                        }
                        Some(3) => {
                            let t = crate::descriptors::uac3::parse_output_terminal(d)
                                .map_err(|e| e.to_string())?;
                            topology.sources.push((t.id, vec![t.source_id]));
                            topology.output_terminals.push(OutputTerminal {
                                b_terminal_id: t.id,
                                w_terminal_type: t.terminal_type,
                                b_assoc_terminal: t.associated_terminal,
                                b_source_id: t.source_id,
                                i_terminal: 0,
                            });
                        }
                        Some(7) => {
                            let f = crate::descriptors::uac3::parse_feature_unit(d)
                                .map_err(|e| e.to_string())?;
                            topology.sources.push((f.id, vec![f.source_id]));
                            topology.feature_units.push(FeatureUnit {
                                b_unit_id: f.id,
                                b_source_id: f.source_id,
                                b_control_size: 4,
                                bma_controls: f.controls.iter().map(|c| c.0).collect(),
                            });
                        }
                        _ => {}
                    }
                }
                if !topology.input_terminals.is_empty() {
                    topologies.push(topology);
                }
                continue;
            }

            let mut topology = AudioControlTopology {
                interface_number: descriptor.interface_number(),
                protocol: match descriptor.protocol_code() {
                    0x00 => AudioControlProtocol::Uac1,
                    0x20 => AudioControlProtocol::Uac2,
                    _ => continue,
                },
                streaming_interfaces: Vec::new(),
                input_terminals: Vec::new(),
                feature_units: Vec::new(),
                output_terminals: Vec::new(),
                sources: Vec::new(),
            };

            for extra in DescriptorIter::new(descriptor.extra()) {
                if extra.get(1) != Some(&USB_DT_CS_INTERFACE) {
                    continue;
                }
                let is_v1 = topology.protocol == AudioControlProtocol::Uac1;
                match extra.get(2).copied() {
                    Some(1) if is_v1 => {
                        let header = parser
                            .parse_ac_header_v1(extra)
                            .map_err(|e| e.to_string())?;
                        topology.streaming_interfaces = header.ba_interface_nr;
                    }
                    Some(UAC2_INPUT_TERMINAL) => {
                        let terminal = if is_v1 {
                            parser.parse_input_terminal_v1(extra)
                        } else {
                            parser.parse_input_terminal(extra)
                        }
                        .map_err(|e| e.to_string())?;
                        topology.input_terminals.push(terminal);
                    }
                    Some(UAC2_OUTPUT_TERMINAL) => {
                        let terminal = if is_v1 {
                            parser.parse_output_terminal_v1(extra)
                        } else {
                            parser.parse_output_terminal(extra)
                        }
                        .map_err(|e| e.to_string())?;
                        topology
                            .sources
                            .push((terminal.b_terminal_id, vec![terminal.b_source_id]));
                        topology.output_terminals.push(terminal);
                    }
                    Some(UAC2_FEATURE_UNIT) => {
                        let unit = if is_v1 {
                            parser.parse_feature_unit_v1(extra)
                        } else {
                            parser.parse_feature_unit(extra)
                        }
                        .map_err(|e| e.to_string())?;
                        topology
                            .sources
                            .push((unit.b_unit_id, vec![unit.b_source_id]));
                        topology.feature_units.push(unit);
                    }
                    Some(4 | 5) => {
                        let count = extra.get(4).copied().unwrap_or(0) as usize;
                        if count == 0 || extra.len() < 6 + count {
                            return Err("malformed USB mixer/selector sources".to_string());
                        }
                        // Do not guess the active branch of a multi-input selector.
                        if extra[2] == 4 || count == 1 {
                            topology
                                .sources
                                .push((extra[3], extra[5..5 + count].to_vec()));
                        }
                    }
                    _ => {}
                }
            }

            if !topology.feature_units.is_empty() || !topology.output_terminals.is_empty() {
                topologies.push(topology);
            }
        }
    }

    Ok(topologies)
}

/// Walks the paths from the USB streaming Input Terminal `terminal_link` to the
/// Output Terminals that are not USB streaming terminals, and offers each
/// Feature Unit it meets, in walk order, to `take`, without the units an exact-ID
/// rule keeps out of the volume (quirk/mixer_units.rs), which the walk passes
/// through untouched. A unit `take` accepts ends every path through it: units
/// behind it (in series, or after a fan-out below it) are never offered. A unit
/// it refuses is passed through, so the next unit on that path is offered.
///
/// So the route is one unit per path, the first usable one walking from the IT
/// (controller ruling on VOL-2, 2026-11-28 grounding review). A unit shared by
/// several paths is the unit of all of them; only parallel branches whose first
/// unit differs give more than one. ALSA builds a control for every Feature
/// Unit reachable from every Output Terminal (references/linux/sound/usb/
/// mixer.c:3183-3241 parse_audio_unit, 2221-2353 parse_audio_feature_unit) and
/// leaves the choice to userspace; the KTMicro map (mixer_maps.c:396-401) names
/// a "Speaker Playback" and a "Headphone Playback" unit fed from one input. A
/// Volume Control is addressed per unit (UAC2 §5.2.5.7.2).
pub(super) fn walk_volume_paths<'a, E>(
    device: &UsbDevice,
    topology: &'a AudioControlTopology,
    terminal_link: u8,
    mut take: impl FnMut(&'a FeatureUnit) -> Result<bool, E>,
) -> Result<(), E> {
    // An OUT streaming terminal must be a USB input terminal, not capture.
    if !topology.input_terminals.iter().any(|terminal| {
        terminal.b_terminal_id == terminal_link && terminal.w_terminal_type == 0x0101
    }) {
        return Ok(());
    }
    let mut ancestors = HashSet::new();
    let mut pending: Vec<u8> = topology
        .output_terminals
        .iter()
        .filter(|terminal| terminal.w_terminal_type != 0x0101)
        .map(|terminal| terminal.b_terminal_id)
        .collect();
    while let Some(entity) = pending.pop() {
        if ancestors.insert(entity) {
            for (_, sources) in topology.sources.iter().filter(|(id, _)| *id == entity) {
                pending.extend(sources.iter().copied());
            }
        }
    }
    let mut pending = vec![terminal_link];
    let mut visited = HashSet::new();

    while let Some(entity_id) = pending.pop() {
        if !visited.insert(entity_id) {
            continue;
        }

        if let Some(feature_unit) = topology
            .feature_units
            .iter()
            .find(|feature_unit| feature_unit.b_unit_id == entity_id)
            .filter(|_| ancestors.contains(&entity_id))
        {
            match crate::quirk::feature_unit_rule(
                device.vendor_id,
                device.product_id,
                feature_unit.b_unit_id,
            ) {
                // mixer_maps.c rows (quirk/mixer_units.rs): no request reaches
                // the unit; the walk goes on past it.
                Some(rule) => log_info!(
                    "[USB] Feature unit {} of {:04x}:{:04x} skipped for volume: {rule:?} (mixer_maps.c)",
                    feature_unit.b_unit_id,
                    device.vendor_id,
                    device.product_id
                ),
                // The first usable unit on these paths: nothing behind it.
                None if take(feature_unit)? => continue,
                None => {}
            }
        }

        for (id, sources) in &topology.sources {
            if sources.contains(&entity_id) && ancestors.contains(id) {
                pending.push(*id);
            }
        }
    }
    Ok(())
}

/// The units [`walk_volume_paths`] would make the route of `terminal_link`,
/// judged from the descriptors alone: a unit counts as usable when its
/// bmaControls (after the exact-ID channel rule) give a writable volume for
/// `channels`. No control transfer is sent. The RANGE read can still find such
/// a unit unusable (MIN == MAX), and discovery then goes on past it; the list
/// is a deterministic function of the descriptors and `channels`, which is what
/// [`VolumeUnitSet`] needs.
pub(super) fn volume_unit_candidates<'a>(
    device: &UsbDevice,
    topology: &'a AudioControlTopology,
    terminal_link: u8,
    channels: u16,
) -> Vec<&'a FeatureUnit> {
    let mut candidates = Vec::new();
    let _ = walk_volume_paths(device, topology, terminal_link, |unit| {
        let usable = topology
            .protocol
            .volume_channels(&unit_controls(device, unit), channels)
            .is_some();
        if usable {
            candidates.push(unit);
        }
        Ok::<_, std::convert::Infallible>(usable)
    });
    candidates
}

/// `unit`'s bmaControls after the exact-ID master and channel quirks of
/// parse_audio_feature_unit (references/linux/sound/usb/mixer.c:2265-2280),
/// keyed on the VID:PID read from the opened device. They apply under every
/// quirk policy: they keep the start-up step off a control that takes the write
/// but does nothing.
pub(super) fn unit_controls(device: &UsbDevice, unit: &FeatureUnit) -> Vec<u32> {
    match crate::quirk::feature_unit_channel_rule(device.vendor_id, device.product_id) {
        Some(rule) => rule.apply(&unit.bma_controls),
        None => unit.bma_controls.clone(),
    }
}

/// A volume discovery that failed, with the unit set the stream's terminal
/// resolved to if the descriptors got that far.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct VolumeDiscoveryError {
    pub(super) message: String,
    pub(super) unit_set: Option<VolumeUnitSet>,
}

impl From<String> for VolumeDiscoveryError {
    /// A failure before the unit set was known.
    fn from(message: String) -> Self {
        Self {
            message,
            unit_set: None,
        }
    }
}

impl From<HardwareVolumeControl> for HardwareVolumeRoute {
    fn from(unit: HardwareVolumeControl) -> Self {
        Self {
            unit_set: VolumeUnitSet {
                interface_number: unit.interface_number,
                unit_ids: vec![unit.feature_unit_id],
                // A unit built outside the walk (tests) names no channel count.
                channels: 0,
            },
            units: vec![unit],
        }
    }
}

impl HardwareVolumeRoute {
    /// `None` for no units: the route has no hardware volume.
    pub(super) fn new(units: Vec<HardwareVolumeControl>, unit_set: VolumeUnitSet) -> Option<Self> {
        (!units.is_empty()).then_some(Self { units, unit_set })
    }

    /// The descriptor-level unit set the route was built from.
    pub(super) fn unit_set(&self) -> &VolumeUnitSet {
        &self.unit_set
    }

    /// The unit whose range is the control's range and whose level is reported.
    pub(super) fn primary(&self) -> &HardwareVolumeControl {
        &self.units[0]
    }

    pub(super) fn units(&self) -> &[HardwareVolumeControl] {
        &self.units
    }

    /// Whether `other` drives the same units, in the same order, the same way.
    pub(super) fn same_route(&self, other: &HardwareVolumeRoute) -> bool {
        self.units.len() == other.units.len()
            && self
                .units
                .iter()
                .zip(&other.units)
                .all(|(unit, other)| unit.same_route(other))
    }

    /// Every unit has a writable master mute: muting the route mutes every
    /// branch, so a route with one unit that cannot mute has no mute.
    pub(super) fn has_mute(&self) -> bool {
        self.units.iter().all(|unit| unit.mute_channel.is_some())
    }

    /// The highest minimum of the route's units, in dB. Below it some unit
    /// cannot follow the primary, and its branch would be louder than the
    /// reported level, so the primary is never set below it.
    pub(super) fn floor_db(&self, curve: VolumeCurve) -> f64 {
        self.units
            .iter()
            .map(|unit| curve.range_db(volume_bounds(&unit.ranges).0, &unit.ranges))
            .fold(f64::NEG_INFINITY, f64::max)
    }

    /// The lowest step of the primary's lattice at or above `db` (its maximum
    /// if there is none): a primary level no unit that follows it exceeds.
    pub(super) fn primary_at_least(&self, db: f64, curve: VolumeCurve) -> i16 {
        let ranges = &self.primary().ranges;
        let min = volume_bounds(ranges).0;
        if db == f64::NEG_INFINITY {
            return min;
        }
        let below = curve.floor_db(db, ranges).unwrap_or(min);
        if curve.db(below, ranges) >= db {
            below
        } else {
            crate::volume_control::adjacent_raw(below, 1, ranges)
        }
    }

    /// The quietest raw level the control sets on the primary: its own minimum
    /// on a one-unit route, else the step at or above [`Self::floor_db`]
    /// (review fix 2 of the 2026-11-28 grounding review: the reported level is
    /// an upper bound on every branch).
    pub(super) fn primary_floor_raw(&self, curve: VolumeCurve) -> i16 {
        let own = volume_bounds(&self.primary().ranges).0;
        if self.units.len() == 1 {
            return own;
        }
        self.primary_at_least(self.floor_db(curve), curve).max(own)
    }

    /// The raw level of every unit, in unit order, when the primary is set to
    /// `primary_raw`. A unit with the primary's ranges takes the same value, so
    /// units that match move in step. A unit with other ranges takes the
    /// primary's level in dB, rounded down on its own lattice and clamped to its
    /// own range ([`VolumeCurve::follow_db`]).
    pub(super) fn targets(&self, primary_raw: i16, curve: VolumeCurve) -> Vec<i16> {
        let primary = self.primary();
        let db = curve.db(primary_raw, &primary.ranges);
        self.units
            .iter()
            .enumerate()
            .map(|(index, unit)| {
                if index == 0 {
                    return primary_raw;
                }
                // A silent primary: the others go to their minimum, never the
                // silence code (follow_db of -inf).
                if unit.ranges == primary.ranges && primary_raw != crate::volume::RAW_SILENCE {
                    primary_raw
                } else {
                    curve.follow_db(db, &unit.ranges)
                }
            })
            .collect()
    }
}

impl SameRoute for HardwareVolumeRoute {
    fn same_route(&self, other: &Self) -> bool {
        HardwareVolumeRoute::same_route(self, other)
    }
}
