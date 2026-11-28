use super::*;
use crate::config::StartupVolume;
use crate::volume::StartupVolumeReport;
use crate::volume::{raw_to_db, VolumeRange as PublicVolumeRange, VolumeState};
use crate::volume_control::{
    plan_startup_attenuation, single_level, step_target_raw, HardwareVolumeSnapshot, SameRoute,
    VolumeCurve,
};

pub(super) fn playback_volume_curve() -> VolumeCurve {
    if settings().has(crate::Quirk::MixerPlaybackLinearVolume) {
        VolumeCurve::LinearAmplitude
    } else {
        VolumeCurve::Decibels {
            minimum_is_mute: settings().has(crate::Quirk::MixerPlaybackMinMute),
        }
    }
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

pub(super) fn read_feature_unit_i16_control(
    device: &UsbDevice,
    interface_number: u8,
    feature_unit_id: u8,
    channel: u16,
    request: u8,
    control_selector: u16,
) -> Result<i16, String> {
    let request_type = USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_INTERFACE;
    let value = control_selector | (channel & 0xff);
    let index = (interface_number as u16) | ((feature_unit_id as u16) << 8);
    let mut data = [0u8; 2];
    let transferred = device
        .feature_unit_control(request_type, request, value, index, &mut data)
        .map_err(|error| format!(
            "USB volume read request=0x{request:02x} interface={interface_number} unit={feature_unit_id} channel={channel} selector=0x{control_selector:04x}: {error}"
        ))?;
    if transferred < data.len() {
        return Err(format!(
            "USB volume read request=0x{request:02x} interface={interface_number} unit={feature_unit_id} channel={channel} returned {} bytes, expected {}",
            transferred,
            data.len()
        ));
    }
    Ok(i16::from_le_bytes(data))
}

pub(super) fn write_feature_unit_i16_control(
    device: &UsbDevice,
    interface_number: u8,
    feature_unit_id: u8,
    channel: u16,
    control_selector: u16,
    value_raw: i16,
) -> Result<(), String> {
    let request_type = USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_INTERFACE;
    let value = control_selector | (channel & 0xff);
    let index = (interface_number as u16) | ((feature_unit_id as u16) << 8);
    let mut data = value_raw.to_le_bytes();
    let transferred = device
        .feature_unit_control(request_type, UAC2_REQUEST_SET_CUR, value, index, &mut data)
        .map_err(|error| format!(
            "USB volume SET_CUR interface={interface_number} unit={feature_unit_id} channel={channel} selector=0x{control_selector:04x}: {error}"
        ))?;
    if transferred != data.len() {
        return Err(format!(
            "short USB volume SET_CUR interface={interface_number} unit={feature_unit_id} channel={channel}: {transferred}/{} bytes", data.len()
        ));
    }
    Ok(())
}

pub(super) fn read_feature_unit_bool_control(
    device: &UsbDevice,
    interface_number: u8,
    feature_unit_id: u8,
    channel: u16,
    protocol: AudioControlProtocol,
    control_selector: u16,
) -> Result<bool, String> {
    let request_type = USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_INTERFACE;
    let value = control_selector | (channel & 0xff);
    let index = (interface_number as u16) | ((feature_unit_id as u16) << 8);
    let mut data = [0u8; 1];
    let transferred = device
        .feature_unit_control(
            request_type,
            protocol.current_request(),
            value,
            index,
            &mut data,
        )
        .map_err(|error| format!(
            "USB mute {protocol:?} GET_CUR interface={interface_number} unit={feature_unit_id} channel={channel}: {error}"
        ))?;
    if transferred < data.len() {
        return Err(format!(
            "USB mute {protocol:?} GET_CUR interface={interface_number} unit={feature_unit_id} channel={channel} returned {} bytes, expected {}",
            transferred,
            data.len()
        ));
    }
    Ok(data[0] != 0)
}

pub(super) fn write_feature_unit_bool_control(
    device: &UsbDevice,
    interface_number: u8,
    feature_unit_id: u8,
    channel: u16,
    control_selector: u16,
    enabled: bool,
) -> Result<(), String> {
    let request_type = USB_DIR_OUT | USB_TYPE_CLASS | USB_RECIP_INTERFACE;
    let value = control_selector | (channel & 0xff);
    let index = (interface_number as u16) | ((feature_unit_id as u16) << 8);
    let mut data = [u8::from(enabled)];
    let transferred = device
        .feature_unit_control(request_type, UAC2_REQUEST_SET_CUR, value, index, &mut data)
        .map_err(|error| format!(
            "USB mute SET_CUR interface={interface_number} unit={feature_unit_id} channel={channel}: {error}"
        ))?;
    if transferred != data.len() {
        return Err(format!(
            "short USB mute SET_CUR interface={interface_number} unit={feature_unit_id} channel={channel}: {transferred}/{} bytes", data.len()
        ));
    }
    Ok(())
}

pub(super) fn read_feature_unit_volume_range(
    device: &UsbDevice,
    interface_number: u8,
    feature_unit_id: u8,
    channel: u16,
    protocol: AudioControlProtocol,
) -> Result<Vec<RawRange>, String> {
    if protocol != AudioControlProtocol::Uac1 {
        // Read the count first, then request exactly the advertised response.
        // Some DAC firmware rejects an oversized RANGE request.
        let request_type = USB_DIR_IN | USB_TYPE_CLASS | USB_RECIP_INTERFACE;
        let value = UAC2_FEATURE_UNIT_VOLUME_CONTROL | (channel & 0xff);
        let index = interface_number as u16 | (feature_unit_id as u16) << 8;
        let mut count_bytes = [0u8; 2];
        let transferred = device.feature_unit_control(
            request_type, UAC2_REQUEST_GET_RANGE, value, index,
            &mut count_bytes,
        ).map_err(|e| format!("USB volume RANGE count interface={interface_number} unit={feature_unit_id} channel={channel}: {e}"))?;
        if transferred != count_bytes.len() {
            return Err(format!("short USB volume RANGE count interface={interface_number} unit={feature_unit_id} channel={channel}: {transferred}/2 bytes"));
        }
        let count = u16::from_le_bytes(count_bytes) as usize;
        if !(1..=64).contains(&count) {
            return Err(format!("invalid USB volume RANGE count interface={interface_number} unit={feature_unit_id} channel={channel}: {count}"));
        }
        let mut data = [0u8; 386];
        let expected = 2 + count * 6;
        let transferred = device.feature_unit_control(
            request_type, UAC2_REQUEST_GET_RANGE, value, index,
            &mut data[..expected],
        ).map_err(|e| format!("USB volume RANGE interface={interface_number} unit={feature_unit_id} channel={channel}: {e}"))?;
        if transferred != expected {
            return Err(format!("short USB volume RANGE interface={interface_number} unit={feature_unit_id} channel={channel}: {transferred}/{expected} bytes"));
        }
        return parse_uac2_volume_ranges(&data[..transferred]);
    }
    Ok(vec![RawRange {
        min: read_feature_unit_i16_control(
            device,
            interface_number,
            feature_unit_id,
            channel,
            UAC1_REQUEST_GET_MIN,
            UAC2_FEATURE_UNIT_VOLUME_CONTROL,
        )?,
        max: read_feature_unit_i16_control(
            device,
            interface_number,
            feature_unit_id,
            channel,
            UAC1_REQUEST_GET_MAX,
            UAC2_FEATURE_UNIT_VOLUME_CONTROL,
        )?,
        resolution: read_feature_unit_i16_control(
            device,
            interface_number,
            feature_unit_id,
            channel,
            UAC1_REQUEST_GET_RES,
            UAC2_FEATURE_UNIT_VOLUME_CONTROL,
        )?,
    }
    .validate()?])
}

pub(super) fn build_hardware_volume_control_from_feature_unit(
    device: &UsbDevice,
    topology: &AudioControlTopology,
    feature_unit: &FeatureUnit,
    channels: u16,
) -> Result<Option<HardwareVolumeControl>, String> {
    if let Some(rule) = crate::quirk::feature_unit_channel_rule(device.vendor_id, device.product_id)
    {
        log_info!(
            "[USB] Feature unit {} of {:04x}:{:04x}: {rule:?} (mixer.c parse_audio_feature_unit)",
            feature_unit.b_unit_id,
            device.vendor_id,
            device.product_id
        );
    }
    let controls = unit_controls(device, feature_unit);
    let Some(volume_channels) = topology.protocol.volume_channels(&controls, channels) else {
        return Ok(None);
    };
    let mut ranges = Vec::new();
    for &channel in &volume_channels {
        let channel_ranges = read_feature_unit_volume_range(
            device,
            topology.interface_number,
            feature_unit.b_unit_id,
            channel,
            topology.protocol,
        )?;
        if ranges.is_empty() {
            ranges = channel_ranges;
        } else if ranges != channel_ranges {
            return Err(
                "per-channel USB volume ranges differ; unified control refused".to_string(),
            );
        }
    }
    let (min_volume_raw, max_volume_raw) = volume_bounds(&ranges);
    if min_volume_raw == max_volume_raw {
        return Ok(None);
    }
    // Master mute only: muting one channel would not mute playback.
    let mute_channel = topology.protocol.writable(controls[0], 1).then_some(0);
    let resolution_raw = ranges
        .iter()
        .map(|range| range.resolution)
        .min()
        .unwrap_or(0);
    Ok(Some(HardwareVolumeControl {
        interface_number: topology.interface_number,
        feature_unit_id: feature_unit.b_unit_id,
        protocol: topology.protocol,
        volume_channels,
        ranges,
        mute_channel,
        min_volume_raw,
        max_volume_raw,
        resolution_raw,
    }))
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
fn walk_volume_paths<'a, E>(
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
fn unit_controls(device: &UsbDevice, unit: &FeatureUnit) -> Vec<u32> {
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

/// The volume route of `terminal_link`: every candidate unit
/// ([`volume_unit_candidates`]) that has a usable volume control. The first is
/// the route's primary, the unit a single-unit walk found.
pub(super) fn discover_hardware_volume_control_for_terminal(
    device: &UsbDevice,
    topology: &AudioControlTopology,
    terminal_link: u8,
    channels: u16,
) -> Result<Option<HardwareVolumeRoute>, VolumeDiscoveryError> {
    let mut unit_ids: Vec<u8> = volume_unit_candidates(device, topology, terminal_link, channels)
        .iter()
        .map(|unit| unit.b_unit_id)
        .collect();
    unit_ids.sort_unstable();
    let unit_set = VolumeUnitSet {
        interface_number: topology.interface_number,
        unit_ids,
        channels,
    };
    let mut units = Vec::new();
    walk_volume_paths(device, topology, terminal_link, |feature_unit| {
        match build_hardware_volume_control_from_feature_unit(
            device,
            topology,
            feature_unit,
            channels,
        ) {
            Ok(Some(control)) => {
                units.push(control);
                Ok(true)
            }
            // No usable volume here: the next unit on the path is offered.
            Ok(None) => Ok(false),
            Err(error)
                if settings().has(crate::Quirk::IgnoreOptionalControlErrors)
                    && !crate::error::is_device_gone(&error) =>
            {
                log_warn!("[USB] Optional mixer unit {} unavailable: {}; startup attenuation and mandatory control failures remain strict",
                    feature_unit.b_unit_id,error);
                Ok(false)
            }
            Err(message) => Err(VolumeDiscoveryError {
                message,
                unit_set: Some(unit_set.clone()),
            }),
        }
    })?;
    Ok(HardwareVolumeRoute::new(units, unit_set))
}

pub(super) fn discover_android_usb_hardware_volume_control(
    descriptors: &Device<Context>,
    device: &UsbDevice,
    terminal_link: Option<u8>,
    interface_number: u8,
    channels: u16,
    clock_interface: Option<u8>,
) -> Result<Option<HardwareVolumeRoute>, VolumeDiscoveryError> {
    let terminal =
        terminal_link.ok_or_else(|| "no playback terminal link for USB volume".to_string())?;
    let config = descriptors
        .active_config_descriptor()
        .map_err(|e| e.to_string())?;
    let is_adc3 = config
        .interfaces()
        .flat_map(|i| i.descriptors())
        .any(|d| d.interface_number() == interface_number && d.protocol_code() == 0x30);
    if is_adc3 {
        let claimed = wrap_android_usb_handle(device)?;
        if let Some(topology) = adc3_badd_volume_topology(
            descriptors,
            &claimed.handle,
            interface_number,
            terminal,
            channels,
        )? {
            return discover_hardware_volume_control_for_terminal(
                device, &topology, terminal, channels,
            );
        }
    }
    let topologies = parse_audio_control_topologies(descriptors)?;
    let matches: Vec<_> = topologies
        .iter()
        .filter(|topology| {
            clock_interface.map_or(true, |interface| topology.interface_number == interface)
                && (topology.protocol != AudioControlProtocol::Uac1
                    || topology.streaming_interfaces.contains(&interface_number))
                && topology
                    .input_terminals
                    .iter()
                    .any(|input| input.b_terminal_id == terminal)
        })
        .collect();
    if matches.len() != 1 {
        return Err("USB playback AudioControl topology is missing or ambiguous"
            .to_string()
            .into());
    }
    discover_hardware_volume_control_for_terminal(device, matches[0], terminal, channels)
}

pub(super) fn refresh_android_usb_hardware_volume_snapshot(
    device: &UsbDevice,
    control: &HardwareVolumeControl,
) -> Result<HardwareVolumeSnapshot, String> {
    const GET_CUR_RETRIES: u32 = 3;
    const RETRY_DELAY_MS: u64 = 10;

    let mut last_err = None;
    for attempt in 0..GET_CUR_RETRIES {
        let read = read_hardware_volume_snapshot(
            &control.volume_channels,
            &control.ranges,
            |channel| {
                read_feature_unit_i16_control(
                    device,
                    control.interface_number,
                    control.feature_unit_id,
                    channel,
                    control.protocol.current_request(),
                    UAC2_FEATURE_UNIT_VOLUME_CONTROL,
                )
            },
            || {
                control
                    .mute_channel
                    .map(|channel| {
                        read_feature_unit_bool_control(
                            device,
                            control.interface_number,
                            control.feature_unit_id,
                            channel,
                            control.protocol,
                            UAC2_FEATURE_UNIT_MUTE_CONTROL,
                        )
                    })
                    .transpose()
            },
        );
        match read {
            Ok(mut snapshot) => {
                let curve = playback_volume_curve();
                snapshot.db = curve.db(snapshot.raw, &control.ranges);
                snapshot.volume = curve.fraction(snapshot.raw, &control.ranges);
                if let Some(error) = &snapshot.mute_error {
                    log_warn!("[USB] Hardware volume remains available; optional mute unavailable: {error}");
                }
                return Ok(snapshot);
            }
            Err(e) => {
                dev_eprintln!("[VolFlow] GET_CUR attempt {} failed: {e}", attempt + 1);
                // A vanished device will not answer a retry.
                if crate::error::is_device_gone(&e) {
                    return Err(e);
                }
                last_err = Some(e);
                if attempt < GET_CUR_RETRIES - 1 {
                    std::thread::sleep(Duration::from_millis(RETRY_DELAY_MS));
                }
            }
        }
    }
    Err(last_err.unwrap_or_else(|| "GET_CUR failed with no error recorded".to_string()))
}

impl SameRoute for HardwareVolumeControl {
    fn same_route(&self, other: &Self) -> bool {
        HardwareVolumeControl::same_route(self, other)
    }
}

impl HardwareVolumeControl {
    /// Whether `other` drives the same Feature Unit the same way.
    pub(super) fn same_route(&self, other: &HardwareVolumeControl) -> bool {
        self.interface_number == other.interface_number
            && self.feature_unit_id == other.feature_unit_id
            && self.protocol == other.protocol
            && self.volume_channels == other.volume_channels
            && self.ranges == other.ranges
            && self.mute_channel == other.mute_channel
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

/// The primary unit's snapshot, with the route's mute (muted only when every
/// unit reads muted), and the level each unit reads, in unit order.
pub(super) fn refresh_route_snapshot(
    device: &UsbDevice,
    route: &HardwareVolumeRoute,
) -> Result<(HardwareVolumeSnapshot, Vec<i16>), String> {
    let mut snapshots = route
        .units()
        .iter()
        .map(|unit| refresh_android_usb_hardware_volume_snapshot(device, unit))
        .collect::<Result<Vec<_>, _>>()?;
    let raws = snapshots.iter().map(|snapshot| snapshot.raw).collect();
    let mutes: Vec<_> = snapshots.iter().map(|snapshot| snapshot.muted).collect();
    let levels: Vec<f64> = snapshots.iter().map(|snapshot| snapshot.db).collect();
    let mut primary = snapshots.swap_remove(0);
    if mutes.len() > 1 {
        primary.muted = combined_mute(&mutes);
        // Review round 2, fix 1: the reported level is the loudest unit's, an
        // upper bound on every branch, also when the units are not in step
        // (a cut that stopped part-way, a knob on the DAC). `raw` stays the
        // primary's: it is what the next write starts from.
        if let Some(&db) = levels
            .iter()
            .max_by(|a, b| a.total_cmp(b))
            .filter(|&&db| db > primary.db)
        {
            primary.db = db;
            primary.volume = loudest_fraction(route, db);
        }
    }
    Ok((primary, raws))
}

/// Muted only when every unit reads muted, unmuted only when every unit reads
/// unmuted; otherwise unknown.
fn combined_mute(mutes: &[Option<bool>]) -> Option<bool> {
    match mutes.first().copied().flatten() {
        Some(first) if mutes.iter().all(|muted| *muted == Some(first)) => Some(first),
        _ => None,
    }
}

/// The 0..1 position of `db` on the primary's curve: that of the lowest
/// primary step at or above it.
fn loudest_fraction(route: &HardwareVolumeRoute, db: f64) -> f64 {
    let curve = playback_volume_curve();
    if db == f64::NEG_INFINITY {
        return 0.0;
    }
    curve.fraction(route.primary_at_least(db, curve), &route.primary().ranges)
}

/// What a multi-unit route really is at after a sequence stopped part-way: the
/// loudest level of any unit (an upper bound on every branch) and the combined
/// mute. A unit that cannot be read counts at `believed`, the level this library
/// last knew it at (the louder of before and target for a SET that failed, as
/// it may have reached the DAC). `None` when a unit is unknown either way.
fn honest_route_state(
    device: &UsbDevice,
    route: &HardwareVolumeRoute,
    believed: Option<&[Vec<i16>]>,
) -> Option<VolumeState> {
    let curve = playback_volume_curve();
    let mut loudest = f64::NEG_INFINITY;
    let mut primary_raw = None;
    let mut mutes = Vec::new();
    for (index, unit) in route.units().iter().enumerate() {
        let levels = read_channel_volumes(device, unit)
            .ok()
            .or_else(|| believed.and_then(|known| known.get(index).cloned()))?;
        for &raw in &levels {
            loudest = loudest.max(curve.db(raw, &unit.ranges));
        }
        if index == 0 {
            primary_raw = levels.iter().copied().max();
        }
        mutes.push(unit.mute_channel.and_then(|channel| {
            read_feature_unit_bool_control(
                device,
                unit.interface_number,
                unit.feature_unit_id,
                channel,
                unit.protocol,
                UAC2_FEATURE_UNIT_MUTE_CONTROL,
            )
            .ok()
        }));
    }
    let primary = route.primary();
    let fraction = match primary_raw {
        Some(raw) if curve.db(raw, &primary.ranges) >= loudest => {
            curve.fraction(raw, &primary.ranges)
        }
        _ => loudest_fraction(route, loudest),
    };
    Some(VolumeState {
        db: loudest,
        fraction,
        muted: combined_mute(&mutes),
    })
}

/// Publishes `state`, or forgets the cached level when it is unknown, so a
/// stale level that may be quieter than a branch is not left in place.
fn publish_or_forget(generation: u64, state: Option<VolumeState>) {
    match state {
        Some(state) => {
            let _ = publish_hardware_volume_snapshot(generation, state);
        }
        None => {
            if let Some(current) = SESSION_STATE
                .lock()
                .as_mut()
                .filter(|current| current.hardware_volume_generation == generation)
            {
                current.hardware_volume_state = None;
            }
        }
    }
}
pub(super) fn volume_state_of(snapshot: &HardwareVolumeSnapshot) -> VolumeState {
    VolumeState {
        db: snapshot.db,
        fraction: snapshot.volume,
        muted: snapshot.muted,
    }
}

/// Reads the level every channel of every unit holds and writes each unit's
/// target (`targets`, in unit order) to its channels, with best-effort rollback
/// of everything already written if one write fails, then verifies by reading
/// every unit back. Caller holds HARDWARE_VOLUME_MUTEX.
pub(super) fn apply_android_usb_hardware_volume(
    device: &UsbDevice,
    route: &HardwareVolumeRoute,
    generation: u64,
    targets: &[i16],
    keep_quieter: bool,
) -> Result<HardwareVolumeSnapshot, String> {
    let primary = route.primary();
    dev_eprintln!(
        "[VolFlow] min={} max={} res={} -> raw={targets:?}",
        primary.min_volume_raw,
        primary.max_volume_raw,
        primary.resolution_raw
    );
    // Snapshot every channel before a grouped write, for best-effort rollback.
    let previous = route
        .units()
        .iter()
        .map(|unit| read_channel_volumes(device, unit))
        .collect::<Result<Vec<_>, _>>()?;
    let multi = route.units().len() > 1;
    // Review round 4, fixes 1 and 2: with `keep_quieter` (the bottom of the
    // control, a step down) each channel takes the lower of its target and
    // the level it reads now, so no channel is raised, and a channel at CUR
    // 0x8000 (silence, below MIN: UAC2 5.2.5.7.2) stays silent rather than
    // rising to MIN. The clamp uses the same read as the rollback below.
    let channel_targets: Vec<Vec<i16>> = previous
        .iter()
        .zip(targets)
        .map(|(channels, &target)| {
            channels
                .iter()
                .map(|&now| {
                    if keep_quieter {
                        target.min(now)
                    } else {
                        target
                    }
                })
                .collect()
        })
        .collect();
    // What each channel is at, as far as this library knows.
    let mut believed = previous.clone();
    let mut written: Vec<(usize, usize)> = Vec::new();
    for (unit_index, (unit, unit_targets)) in route.units().iter().zip(&channel_targets).enumerate()
    {
        for (channel_index, &channel) in unit.volume_channels.iter().enumerate() {
            let unchanged = SESSION_STATE
                .lock()
                .as_ref()
                .is_some_and(|current| current.hardware_volume_generation == generation);
            if !unchanged {
                let error = "USB volume route changed before write".to_string();
                return stop_route_write(
                    device,
                    route,
                    generation,
                    &previous,
                    &channel_targets,
                    &written,
                    believed,
                    error,
                );
            }
            let target = unit_targets[channel_index];
            // On a route of several units a channel already at its target is
            // not written (a silent primary is never sent the silence code).
            // On one unit only a channel kept below its target is skipped (a
            // silent one), so every other one-unit transfer is as before.
            if previous[unit_index][channel_index] == target
                && (multi || target != targets[unit_index])
            {
                continue;
            }
            written.push((unit_index, channel_index));
            if let Err(error) = write_feature_unit_i16_control(
                device,
                unit.interface_number,
                unit.feature_unit_id,
                channel,
                UAC2_FEATURE_UNIT_VOLUME_CONTROL,
                target,
            ) {
                if !multi {
                    return Err(error);
                }
                // The SET may have reached the DAC: count the louder of both.
                let known = &mut believed[unit_index][channel_index];
                *known = (*known).max(target);
                return stop_route_write(
                    device,
                    route,
                    generation,
                    &previous,
                    &channel_targets,
                    &written,
                    believed,
                    error,
                );
            }
            // Not confirmed by a read yet (review round 3, fix 1): the unit may
            // still be at the louder of before and after.
            let known = &mut believed[unit_index][channel_index];
            *known = (*known).max(target);
        }
    }

    let (snapshot, raws) = match refresh_route_snapshot(device, route) {
        Ok(read) => read,
        Err(error) if multi => {
            return stop_route_write(
                device,
                route,
                generation,
                &previous,
                &channel_targets,
                &written,
                believed,
                error,
            )
        }
        Err(error) => return Err(error),
    };
    // What the read-back observed is what each unit is at.
    for (known, &raw) in believed.iter_mut().zip(&raws) {
        known.iter_mut().for_each(|level| *level = raw);
    }
    for (((unit, &requested), channels), raw) in route
        .units()
        .iter()
        .zip(targets)
        .zip(&channel_targets)
        .zip(raws)
    {
        let expected = crate::volume_control::common_channel_volume(channels);
        let target = expected.unwrap_or(requested);
        if expected != Some(raw) {
            dev_eprintln!(
                "[VolFlow] post-SET_CUR volume mismatch on unit {}: expected raw {target} got {raw}",
                unit.feature_unit_id
            );
            if !multi {
                return Err(format!(
                    "volume verification failed: wrote raw {target}, the DAC reads {raw}"
                ));
            }
            let error = format!(
                "volume verification failed on feature unit {}: wrote raw {target}, the DAC reads {raw}",
                unit.feature_unit_id
            );
            return stop_route_write(
                device,
                route,
                generation,
                &previous,
                &channel_targets,
                &written,
                believed,
                error,
            );
        }
    }
    Ok(snapshot)
}

/// A multi-unit volume write stopped part-way (a failed SET, a route change, a
/// read-back that failed or disagrees). Review rounds 1 and 2: channels that
/// were being raised are put back, best effort; channels that were being
/// lowered keep the progress made (a branch the user turned down is not turned
/// back up). Then the honest state is published: the loudest unit's level,
/// from a fresh read or, for a unit that cannot be read, from what this
/// library last knew. Returns `error`.
#[allow(clippy::too_many_arguments)]
fn stop_route_write(
    device: &UsbDevice,
    route: &HardwareVolumeRoute,
    generation: u64,
    previous: &[Vec<i16>],
    targets: &[Vec<i16>],
    written: &[(usize, usize)],
    mut believed: Vec<Vec<i16>>,
    error: String,
) -> Result<HardwareVolumeSnapshot, String> {
    for &(unit_index, channel_index) in written {
        let unit = &route.units()[unit_index];
        let was = previous[unit_index][channel_index];
        if targets[unit_index][channel_index] <= was {
            continue;
        }
        if write_feature_unit_i16_control(
            device,
            unit.interface_number,
            unit.feature_unit_id,
            unit.volume_channels[channel_index],
            UAC2_FEATURE_UNIT_VOLUME_CONTROL,
            was,
        )
        .is_ok()
        {
            // Unconfirmed as well: it moves the belief up, never down.
            let known = &mut believed[unit_index][channel_index];
            *known = (*known).max(was);
        }
    }
    publish_or_forget(
        generation,
        honest_route_state(device, route, Some(&believed)),
    );
    Err(error)
}
/// The route the next write or read applies to.
fn volume_route() -> Result<(SessionState, HardwareVolumeRoute), String> {
    let state = SESSION_STATE
        .lock()
        .as_ref()
        .cloned()
        .ok_or_else(|| "no DAC is open".to_string())?;
    let route = state
        .hardware_volume_control
        .clone()
        .ok_or_else(|| "the DAC has no usable hardware volume control".to_string())?;
    Ok((state, route))
}

/// Whether the DAC has a usable hardware volume control right now.
pub(crate) fn has_hardware_volume() -> bool {
    SESSION_STATE
        .lock()
        .as_ref()
        .is_some_and(|state| state.hardware_volume_control.is_some())
}

pub(crate) fn hardware_volume_range() -> Option<PublicVolumeRange> {
    let guard = SESSION_STATE.lock();
    let route = guard.as_ref()?.hardware_volume_control.as_ref()?;
    let control = route.primary();
    let min_raw = route.primary_floor_raw(playback_volume_curve());
    Some(PublicVolumeRange {
        min_db: playback_volume_curve().range_db(min_raw, &control.ranges),
        max_db: playback_volume_curve().range_db(control.max_volume_raw, &control.ranges),
        res_db: if playback_volume_curve() == VolumeCurve::LinearAmplitude {
            0.0
        } else {
            raw_to_db(control.resolution_raw.max(1))
        },
    })
}

/// The last level this library read or wrote.
pub(crate) fn cached_volume_state() -> Option<VolumeState> {
    SESSION_STATE.lock().as_ref()?.hardware_volume_state
}

/// Reads the live level from the DAC.
pub(crate) fn read_volume_state() -> Result<VolumeState, String> {
    let _hold = HARDWARE_VOLUME_MUTEX.lock();
    let (state, route) = volume_route()?;
    let (snapshot, _) = refresh_route_snapshot(&state.device, &route)
        .inspect_err(|e| set_hardware_volume_error(Some(e.clone())))?;
    let volume = volume_state_of(&snapshot);
    publish_hardware_volume_snapshot(state.hardware_volume_generation, volume)?;
    Ok(volume)
}

/// Sets the primary unit to `target_raw` and every other unit to follow it.
/// `step_up` is a step up: the host asked to raise the level, also from
/// silence to the floor. Caller holds HARDWARE_VOLUME_MUTEX.
fn write_volume_raw_locked(
    state: &SessionState,
    route: &HardwareVolumeRoute,
    target_raw: i16,
    step_up: bool,
) -> Result<VolumeState, String> {
    let curve = playback_volume_curve();
    let floor = route.primary_floor_raw(curve);
    // A level at or below the floor (set_db(-inf) and set_fraction(0) map to
    // MIN, which is the floor on one unit) is the bottom of the control.
    let bottom = !step_up && target_raw <= floor;
    // Never below what every unit can follow (review fix 2). A one-unit route
    // has no such floor.
    let target_raw = if route.units().len() > 1 {
        target_raw.max(floor)
    } else {
        target_raw
    };
    let targets = route.targets(target_raw, curve);
    // Review round 4, fixes 1 and 2: at the bottom every unit, the primary
    // included, keeps its level where that is quieter than its target, as a
    // step down does (round 3, fix 3). A silent unit is never lifted out of
    // silence, on one unit or several, and no unit is raised to the floor.
    write_targets_locked(state, route, &targets, bottom)
}

/// Writes one level per unit (`targets`, in unit order) and publishes the
/// state read back. With `keep_quieter`, a channel already below its target
/// stays where it is. Caller holds HARDWARE_VOLUME_MUTEX.
fn write_targets_locked(
    state: &SessionState,
    route: &HardwareVolumeRoute,
    targets: &[i16],
    keep_quieter: bool,
) -> Result<VolumeState, String> {
    let snapshot = apply_android_usb_hardware_volume(
        &state.device,
        route,
        state.hardware_volume_generation,
        targets,
        keep_quieter,
    )
    .inspect_err(|e| {
        dev_eprintln!("[VolFlow] SET_CUR failed: {e}");
        set_hardware_volume_error(Some(e.clone()));
    })?;
    let volume = volume_state_of(&snapshot);
    publish_hardware_volume_snapshot(state.hardware_volume_generation, volume)?;
    dev_eprintln!("[VolFlow] SET_CUR OK: {:.2} dB", volume.db);
    Ok(volume)
}

pub(crate) fn write_volume_db(db: f64) -> Result<VolumeState, String> {
    let _hold = HARDWARE_VOLUME_MUTEX.lock();
    let (state, route) = volume_route()?;
    let target_raw = playback_volume_curve().target_db(db, &route.primary().ranges);
    write_volume_raw_locked(&state, &route, target_raw, false)
}

pub(crate) fn write_volume_fraction(fraction: f64) -> Result<VolumeState, String> {
    let _hold = HARDWARE_VOLUME_MUTEX.lock();
    let (state, route) = volume_route()?;
    let target_raw = playback_volume_curve().target_fraction(fraction, &route.primary().ranges);
    write_volume_raw_locked(&state, &route, target_raw, false)
}

/// Moves the level by `1/steps` of the 0..1 curve, and by at least one DAC
/// step, in the direction of `direction`'s sign. At the end of the range this
/// reads and returns the current level.
pub(crate) fn step_volume(direction: i8, steps: u8) -> Result<VolumeState, String> {
    let _hold = HARDWARE_VOLUME_MUTEX.lock();
    let (state, route) = volume_route()?;
    let (snapshot, raws) = refresh_route_snapshot(&state.device, &route)
        .inspect_err(|e| set_hardware_volume_error(Some(e.clone())))?;
    if direction == 0 {
        let volume = volume_state_of(&snapshot);
        publish_hardware_volume_snapshot(state.hardware_volume_generation, volume)?;
        return Ok(volume);
    }
    let ranges = &route.primary().ranges;
    let target_raw = if playback_volume_curve() == VolumeCurve::LinearAmplitude {
        let target = playback_volume_curve().target_fraction(
            snapshot.volume + f64::from(direction.signum()) / f64::from(steps.max(1)),
            ranges,
        );
        if target == snapshot.raw {
            crate::volume_control::adjacent_raw(snapshot.raw, direction, ranges)
        } else {
            target
        }
    } else {
        step_target_raw(snapshot.raw, snapshot.volume, direction, steps, ranges)
    };
    let multi = route.units().len() > 1;
    // The floor of a multi-unit route (review fix 2), but a step down never
    // raises the level (review round 2, fix 3: from the silence code, the
    // floor or the minimum would be louder).
    let target_raw = if multi {
        target_raw.max(route.primary_floor_raw(playback_volume_curve()))
    } else {
        target_raw
    };
    let target_raw = if direction < 0 && target_raw > snapshot.raw {
        snapshot.raw
    } else {
        target_raw
    };
    if multi && direction < 0 {
        // Review round 3, fix 3: a step down on a route of several units moves
        // each unit to its follow target or keeps it where it is if that is
        // quieter. Units out of step (a cut that stopped part-way) come down
        // even when the primary is already at the floor; no unit is raised.
        let targets: Vec<i16> = route
            .targets(target_raw, playback_volume_curve())
            .into_iter()
            .zip(&raws)
            .map(|(target, &now)| target.min(now))
            .collect();
        if targets != raws {
            return write_targets_locked(&state, &route, &targets, true);
        }
    }
    if target_raw == snapshot.raw {
        let volume = volume_state_of(&snapshot);
        publish_hardware_volume_snapshot(state.hardware_volume_generation, volume)?;
        return Ok(volume);
    }
    write_volume_raw_locked(&state, &route, target_raw, direction > 0)
}

/// Sets the master mute of every unit and verifies it by reading it back.
pub(crate) fn write_mute(muted: bool) -> Result<VolumeState, String> {
    let _hold = HARDWARE_VOLUME_MUTEX.lock();
    let (state, route) = volume_route()?;
    if !route.has_mute() {
        return Err("the DAC has no writable mute".to_string());
    }
    let multi = route.units().len() > 1;
    // Review round 2, fixes 2 and 5: only an unmute (the raising direction) on
    // a route of several units is rolled back, so only it reads the mutes
    // first. Muting reads nothing first, and a unit muted before another one
    // failed stays muted.
    let previous = if multi && !muted {
        route
            .units()
            .iter()
            .map(|unit| {
                read_feature_unit_bool_control(
                    &state.device,
                    unit.interface_number,
                    unit.feature_unit_id,
                    unit.mute_channel.unwrap_or(0),
                    unit.protocol,
                    UAC2_FEATURE_UNIT_MUTE_CONTROL,
                )
            })
            .collect::<Result<Vec<_>, _>>()?
    } else {
        Vec::new()
    };
    let stop = |count: usize, error: String| {
        for (unit, &was) in route.units().iter().zip(&previous).take(count) {
            let _ = write_feature_unit_bool_control(
                &state.device,
                unit.interface_number,
                unit.feature_unit_id,
                unit.mute_channel.unwrap_or(0),
                UAC2_FEATURE_UNIT_MUTE_CONTROL,
                was,
            );
        }
        publish_or_forget(
            state.hardware_volume_generation,
            honest_route_state(&state.device, &route, None),
        );
        Err(error)
    };
    for (index, unit) in route.units().iter().enumerate() {
        let mute_channel = unit
            .mute_channel
            .ok_or_else(|| "the DAC has no writable mute".to_string())?;
        if !SESSION_STATE.lock().as_ref().is_some_and(|current| {
            current.hardware_volume_generation == state.hardware_volume_generation
        }) {
            let error = "USB mute route changed before write".to_string();
            return if multi {
                stop(index, error)
            } else {
                Err(error)
            };
        }
        if let Err(error) = write_feature_unit_bool_control(
            &state.device,
            unit.interface_number,
            unit.feature_unit_id,
            mute_channel,
            UAC2_FEATURE_UNIT_MUTE_CONTROL,
            muted,
        ) {
            // The failed one too: the SET may have reached the DAC.
            return if multi {
                stop(index + 1, error)
            } else {
                Err(error)
            };
        }
    }
    let (snapshot, _) = refresh_route_snapshot(&state.device, &route)?;
    // Publish the observed state even when mute readback fails or disagrees.
    // Healthy volume must remain usable, and an unknown mute must not stay cached.
    let volume = volume_state_of(&snapshot);
    publish_hardware_volume_snapshot(state.hardware_volume_generation, volume)?;
    if snapshot.muted != Some(muted) {
        let error = "USB mute write did not match readback".to_string();
        return if multi {
            stop(route.units().len(), error)
        } else {
            Err(error)
        };
    }
    Ok(volume)
}

/// Installs `control` as the route volume calls use, unless it is the route
/// already installed (then nothing changes, in-flight writes stay valid).
pub(super) fn install_volume_control(control: Option<HardwareVolumeRoute>) {
    let mut guard = SESSION_STATE.lock();
    let Some(state) = guard.as_mut() else {
        return;
    };
    let same = match (&state.hardware_volume_control, &control) {
        (Some(current), Some(new)) => current.same_route(new),
        (None, None) => true,
        _ => false,
    };
    if same {
        return;
    }
    state.hardware_volume_control = control;
    state.hardware_volume_generation = HARDWARE_VOLUME_GENERATION.fetch_add(1, Ordering::Relaxed);
    state.hardware_volume_state = None;
}

/// Finds the hardware volume control of the terminal a stream (or, at open, the
/// first playback stream) feeds, records the DAC's original level the first
/// time, and caches the current level. Failure only means "no hardware volume":
/// it is logged and never stops a stream.
pub(super) fn refresh_stream_volume_control(
    device: &UsbDevice,
    descriptors: &Device<Context>,
    terminal_link: Option<u8>,
    interface_number: u8,
    channels: u16,
    clock_interface: Option<u8>,
) {
    let _hold = HARDWARE_VOLUME_MUTEX.lock();
    let discovered = discover_android_usb_hardware_volume_control(
        descriptors,
        device,
        terminal_link,
        interface_number,
        channels,
        clock_interface,
    );
    settle_discovered_volume_route(device, discovered);
}

/// What a stream's volume discovery leaves installed. Caller holds
/// HARDWARE_VOLUME_MUTEX.
pub(super) fn settle_discovered_volume_route(
    device: &UsbDevice,
    discovered: Result<Option<HardwareVolumeRoute>, VolumeDiscoveryError>,
) {
    let route = match discovered {
        Ok(route) => {
            set_hardware_volume_error(if route.is_none() {
                Some("no writable volume on the active USB playback topology".to_string())
            } else {
                None
            });
            route
        }
        Err(error) => {
            log_error!("[USB] Hardware volume discovery failed: {}", error.message);
            // A failed rediscovery is not proof that the volume went away, so a
            // route on the same units (already lowered, read back) stays. On any
            // other units, or when the descriptors did not get as far as naming
            // them, the stream may play through a unit the start-up step never
            // lowered: the route goes, so the required-volume guard
            // (`ensure_volume_if_required`, decisions-volume.md §11) refuses it.
            // No ALSA counterpart: ALSA has no start-up attenuation.
            let same_units = SESSION_STATE
                .lock()
                .as_ref()
                .and_then(|state| state.hardware_volume_control.as_ref())
                .zip(error.unit_set.as_ref())
                .is_some_and(|(installed, resolved)| installed.unit_set() == resolved);
            if !same_units {
                install_volume_control(None);
            }
            set_hardware_volume_error(Some(error.message));
            return;
        }
    };
    adopt_volume_control(device, route);
}

/// Installs what discovery found as the route volume calls use, records the
/// original level of every unit and runs the start-up step on every unit before
/// anything can play through it, then caches the level. A route whose start-up
/// step fails on any unit is not offered: the branch behind that unit would
/// play at whatever the DAC had. Caller holds HARDWARE_VOLUME_MUTEX.
pub(super) fn adopt_volume_control(device: &UsbDevice, route: Option<HardwareVolumeRoute>) {
    install_volume_control(route.clone());
    let Some(route) = route else {
        log_info!("[USB] No hardware volume control discovered");
        return;
    };
    for control in route.units() {
        // Before any write of this library's own.
        note_original_hardware_volume(device, control);
        log_info!(
            "[USB] Hardware volume control found: feature_unit={}, interface={}, min={}, max={}, res={}, protocol={:?}, channels={:?}, mute_channel={:?}",
            control.feature_unit_id,
            control.interface_number,
            control.min_volume_raw,
            control.max_volume_raw,
            control.resolution_raw,
            control.protocol,
            control.volume_channels,
            control.mute_channel
        );
    }
    // The start-up step, once per route and session, before anything can be
    // played through it. A route that comes back (the stream's terminal is the
    // one found at open) keeps the level the host has set since.
    if startup_volume_pending(&route) {
        match run_startup_volume(device, &route) {
            Ok(status) => {
                log_info!(
                    "[USB] Start-up volume: original {:?} dB, now {:?} dB, limit {:.2} dB{}",
                    status.report.original_db,
                    status.report.applied_db,
                    status.report.limit_db,
                    if status.report.clamped_to_minimum {
                        " (clamped to the DAC's minimum)"
                    } else {
                        ""
                    },
                );
                set_startup_volume(status);
            }
            Err(error) => {
                // Without a verified, safe level the control is not offered:
                // a stream through it would play at whatever the DAC had.
                log_error!("[USB] Start-up volume protection failed, the volume control is unusable: {error}");
                install_volume_control(None);
                set_hardware_volume_error(Some(format!(
                    "start-up volume protection failed: {error}"
                )));
                return;
            }
        }
    }
    let generation = SESSION_STATE
        .lock()
        .as_ref()
        .map(|state| state.hardware_volume_generation)
        .unwrap_or_default();
    match refresh_route_snapshot(device, &route) {
        Ok((snapshot, _)) => {
            let volume = volume_state_of(&snapshot);
            log_info!(
                "[USB] Hardware volume initial: {:.2} dB (raw {}), muted={:?}",
                volume.db,
                snapshot.raw,
                volume.muted
            );
            let _ = publish_hardware_volume_snapshot(generation, volume);
        }
        Err(error) => {
            log_error!(
                "[USB] Failed to read the hardware volume of feature unit {} on interface {}: {}",
                route.primary().feature_unit_id,
                route.primary().interface_number,
                error
            );
            install_volume_control(None);
            set_hardware_volume_error(Some(error));
        }
    }
}

/// At open, before any stream: finds the volume control through the first PCM
/// playback stream so volume works without one.
pub(crate) fn discover_idle_volume_control() {
    let Some(device) = SESSION_STATE
        .lock()
        .as_ref()
        .map(|state| state.device.clone())
    else {
        return;
    };
    let usb_device = {
        let guard = IDLE_LOCK.lock();
        match guard.as_ref() {
            Some(lock) => lock.handle.device(),
            None => return,
        }
    };
    let Some((interface_number, terminal_link, channels)) = first_playback_stream(&usb_device)
    else {
        return;
    };
    refresh_stream_volume_control(
        &device,
        &usb_device,
        Some(terminal_link),
        interface_number,
        channels,
        None,
    );
}

pub(super) fn original_volume_device_key(device: &UsbDevice) -> String {
    if let Some(key) = context::current().volume_key() {
        return key;
    }
    format!(
        "{}:{:04x}:{:04x}",
        device.device_name.as_deref().unwrap_or_default(),
        device.vendor_id,
        device.product_id
    )
}

pub(super) fn read_channel_volumes(
    device: &UsbDevice,
    control: &HardwareVolumeControl,
) -> Result<Vec<i16>, String> {
    control
        .volume_channels
        .iter()
        .map(|&channel| {
            read_feature_unit_i16_control(
                device,
                control.interface_number,
                control.feature_unit_id,
                channel,
                control.protocol.current_request(),
                UAC2_FEATURE_UNIT_VOLUME_CONTROL,
            )
        })
        .collect()
}

/// Remembers the level every channel of a DAC has the first time its volume
/// control is found during an attachment, which is before this library has
/// written to it. Caller holds HARDWARE_VOLUME_MUTEX.
pub(super) fn note_original_hardware_volume(device: &UsbDevice, control: &HardwareVolumeControl) {
    let key = original_volume_device_key(device);
    if ORIGINAL_HARDWARE_VOLUME
        .lock()
        .is_route_recorded(&key, control)
    {
        return;
    }
    match read_channel_volumes(device, control) {
        Ok(channels) => {
            log_info!(
                "[USB] Original hardware volume of '{}': raw={channels:?}",
                device.product_name
            );
            ORIGINAL_HARDWARE_VOLUME
                .lock()
                .note(&key, control.clone(), channels);
        }
        Err(error) => log_warn!("[USB] Original hardware volume not recorded: {error}"),
    }
}

/// What the device clear that follows does with the recorded original level:
/// write it back (the host hands the DAC to another driver), forget it (the DAC
/// is gone) or keep it (the host holds on or takes the DAC straight back).
pub(crate) fn set_original_volume_action(action: u32) -> bool {
    if action > ORIGINAL_VOLUME_FORGET {
        return false;
    }
    context::current().keep_original(action == ORIGINAL_VOLUME_KEEP);
    ORIGINAL_VOLUME_ACTION.store(action, Ordering::SeqCst);
    true
}

/// The recorded original level in dB of the route's primary unit, if every
/// channel of it had the same one. Hand-back restores every unit's own record.
pub(crate) fn original_volume_db() -> Option<f64> {
    let (device, control) = {
        let guard = SESSION_STATE.lock();
        let state = guard.as_ref()?;
        let route = state.hardware_volume_control.as_ref()?;
        (state.device.clone(), route.primary().clone())
    };
    ORIGINAL_HARDWARE_VOLUME
        .lock()
        .peek(&original_volume_device_key(&device), &control)
        .and_then(|original| original.common())
        .map(|raw| playback_volume_curve().db(raw, &control.ranges))
}

/// Writes the recorded original level of every channel back now and ends the
/// record. `Ok(false)` when there is none or the DAC already holds it.
pub(crate) fn hand_back_original_volume() -> Result<bool, String> {
    let _hold = HARDWARE_VOLUME_MUTEX.lock();
    let device = SESSION_STATE
        .lock()
        .as_ref()
        .map(|state| state.device.clone())
        .ok_or_else(|| "no DAC is open".to_string())?;
    let originals = ORIGINAL_HARDWARE_VOLUME
        .lock()
        .take_all(&original_volume_device_key(&device));
    let mut restored = false;
    let mut failure = None;
    for original in originals {
        match restore_original_hardware_volume(&device, &original.control, &original.channels) {
            Ok(wrote) => restored |= wrote,
            Err(error) => failure = failure.or(Some(error)),
        }
    }
    match failure {
        Some(error) => Err(error),
        None => Ok(restored),
    }
}

/// Settles the original level as the device is cleared, which is when another
/// driver gets the DAC back. The stream has stopped by then; the control
/// transfers need only the registered device. Best effort: a failure is logged,
/// and the record ends either way. Caller holds HARDWARE_VOLUME_MUTEX.
pub(super) fn finish_original_hardware_volume() {
    match ORIGINAL_VOLUME_ACTION.swap(ORIGINAL_VOLUME_KEEP, Ordering::SeqCst) {
        ORIGINAL_VOLUME_FORGET => ORIGINAL_HARDWARE_VOLUME.lock().forget(),
        ORIGINAL_VOLUME_RESTORE => {
            let Some(device) = SESSION_STATE
                .lock()
                .as_ref()
                .map(|state| state.device.clone())
            else {
                return;
            };
            let originals = ORIGINAL_HARDWARE_VOLUME
                .lock()
                .take_all(&original_volume_device_key(&device));
            for original in originals {
                match restore_original_hardware_volume(
                    &device,
                    &original.control,
                    &original.channels,
                ) {
                    Ok(true) => log_info!(
                        "[USB] Restored original hardware volume: raw={:?}",
                        original.channels
                    ),
                    Ok(false) => {}
                    Err(error) => log_warn!("[USB] Original hardware volume not restored: {error}"),
                }
            }
        }
        _ => {}
    }
}

/// Writes each channel's `channels` level, exactly as the DAC reported it, back
/// and reads them back. Ok(false) when they were already there.
pub(super) fn restore_original_hardware_volume(
    device: &UsbDevice,
    control: &HardwareVolumeControl,
    channels: &[i16],
) -> Result<bool, String> {
    if read_channel_volumes(device, control)? == channels {
        return Ok(false);
    }
    for (&channel, &raw) in control.volume_channels.iter().zip(channels) {
        write_feature_unit_i16_control(
            device,
            control.interface_number,
            control.feature_unit_id,
            channel,
            UAC2_FEATURE_UNIT_VOLUME_CONTROL,
            raw,
        )?;
    }
    let readback = read_channel_volumes(device, control)?;
    if readback != channels {
        return Err(format!("read back {readback:?} after writing {channels:?}"));
    }
    Ok(true)
}

/// What the start-up step left behind for one route.
#[derive(Debug, Clone)]
pub(super) struct StartupVolumeStatus {
    pub(super) route: HardwareVolumeRoute,
    pub(super) report: StartupVolumeReport,
    /// This open wrote to the DAC (an earlier attenuation that a `Keep` hand-back
    /// left in place is not this open's change).
    pub(super) lowered: bool,
}

/// Whether the start-up step has yet to run for `control` in this session.
pub(super) fn startup_volume_pending(control: &HardwareVolumeRoute) -> bool {
    SESSION_STATE.lock().as_ref().is_some_and(|state| {
        !state
            .startup_volume
            .as_ref()
            .is_some_and(|status| status.route.same_route(control))
    })
}

fn set_startup_volume(status: StartupVolumeStatus) {
    if let Some(state) = SESSION_STATE.lock().as_mut() {
        state.startup_volume = Some(status);
    }
}

/// Runs the configured start-up step on every unit of `route`: reads every
/// channel, lowers what is louder than the ceiling and verifies the result by
/// reading it back. Any unit that fails fails the route. The originals must be
/// recorded first (they are the report's `original_db` and what hand-back
/// restores). Caller holds HARDWARE_VOLUME_MUTEX.
///
/// The report is the primary unit's (its channels are the ones the control
/// shows), except that `clamped_to_minimum` is set when any unit was clamped
/// (that branch is above the ceiling) and `limit_db` is the quietest original
/// channel of any unit.
pub(super) fn run_startup_volume(
    device: &UsbDevice,
    route: &HardwareVolumeRoute,
) -> Result<StartupVolumeStatus, String> {
    let multi = route.units().len() > 1;
    let mut combined: Option<(StartupVolumeReport, bool)> = None;
    for control in route.units() {
        let (report, lowered) = run_unit_startup_volume(device, control).map_err(|error| {
            if multi {
                format!("feature unit {}: {error}", control.feature_unit_id)
            } else {
                error
            }
        })?;
        combined = Some(match combined {
            None => (report, lowered),
            Some((mut primary, any_lowered)) => {
                primary.clamped_to_minimum |= report.clamped_to_minimum;
                primary.limit_db = primary.limit_db.min(report.limit_db);
                (primary, any_lowered || lowered)
            }
        });
    }
    let (mut report, mut lowered) = combined.ok_or_else(|| "the route has no units".to_string())?;
    if multi {
        lowered |= align_route_units(device, route, &mut report)?;
    }
    Ok(StartupVolumeStatus {
        route: route.clone(),
        report,
        lowered,
    })
}

/// Review fix 1: after each unit's own start-up step, brings every unit of a
/// multi-unit route down to one level, the quietest unit's (but not below the
/// route's highest minimum, [`HardwareVolumeRoute::floor_db`]), each on its own
/// lattice, so that the primary is not quieter than any branch. Runs under
/// `StartupVolume::Keep` too. Review round 2, fix 4: it only ever lowers. A
/// silent primary stays silent and the others go to their minimum; an
/// off-lattice primary is not rounded up; a primary below another unit's
/// minimum, which only a raise could make honest, refuses the route. Every write
/// is read back. Updates the report's `applied_db` and `attenuated` for the
/// primary; returns whether it wrote. Caller holds HARDWARE_VOLUME_MUTEX.
fn align_route_units(
    device: &UsbDevice,
    route: &HardwareVolumeRoute,
    report: &mut StartupVolumeReport,
) -> Result<bool, String> {
    let curve = playback_volume_curve();
    let primary = route.primary();
    let current = route
        .units()
        .iter()
        .map(|unit| read_channel_volumes(device, unit))
        .collect::<Result<Vec<_>, _>>()?;
    let quietest = route
        .units()
        .iter()
        .zip(&current)
        .flat_map(|(unit, raws)| raws.iter().map(|&raw| curve.db(raw, &unit.ranges)))
        .fold(f64::INFINITY, f64::min);
    let floor = route.floor_db(curve);
    // Review round 2, fix 4: alignment only ever lowers. The primary's target
    // is never above its own quietest channel: a silent primary stays silent
    // (every other unit then goes to its minimum), an off-lattice level is not
    // rounded up.
    let primary_now = current[0]
        .iter()
        .copied()
        .min()
        .unwrap_or(primary.min_volume_raw);
    let primary_target = if primary_now == crate::volume::RAW_SILENCE {
        primary_now
    } else {
        if curve.db(primary_now, &primary.ranges) < floor {
            return Err(format!(
                "feature unit {} is below the minimum of another unit of the route; one level would need raising it",
                primary.feature_unit_id
            ));
        }
        route
            .primary_at_least(quietest.max(floor), curve)
            .min(primary_now)
    };
    let primary_db = curve.db(primary_target, &primary.ranges);
    // The other units follow on their own lattice (a value a DAC may round, or
    // the silence code it may refuse, is never written to them): the step at or
    // below the primary's level, their minimum under a silent primary.
    let follow: Vec<i16> = route
        .units()
        .iter()
        .enumerate()
        .map(|(index, unit)| {
            if index == 0 {
                primary_target
            } else {
                curve.follow_db(primary_db, &unit.ranges)
            }
        })
        .collect();
    let mut wrote = false;
    let mut targets = Vec::new();
    for (index, (unit, raws)) in route.units().iter().zip(&current).enumerate() {
        let unit_targets: Vec<i16> = raws.iter().map(|&raw| raw.min(follow[index])).collect();
        // The invariant: no branch above the reported (primary) level, except
        // a unit at its minimum under a silent primary.
        if primary_target != crate::volume::RAW_SILENCE
            && unit_targets
                .iter()
                .any(|&target| curve.db(target, &unit.ranges) > primary_db)
        {
            return Err(format!(
                "feature unit {} cannot come down to the level of feature unit {}",
                unit.feature_unit_id, primary.feature_unit_id
            ));
        }
        for ((&channel, &raw), &target) in unit.volume_channels.iter().zip(raws).zip(&unit_targets)
        {
            if target == raw {
                continue;
            }
            write_feature_unit_i16_control(
                device,
                unit.interface_number,
                unit.feature_unit_id,
                channel,
                UAC2_FEATURE_UNIT_VOLUME_CONTROL,
                target,
            )
            .map_err(|error| format!("feature unit {}: {error}", unit.feature_unit_id))?;
            wrote = true;
        }
        targets.push(unit_targets);
    }
    if wrote {
        for (unit, targets) in route.units().iter().zip(&targets) {
            let after = read_channel_volumes(device, unit)?;
            if &after != targets {
                return Err(format!(
                    "feature unit {}: the alignment could not be verified: wrote {targets:?}, the DAC reads {after:?}",
                    unit.feature_unit_id
                ));
            }
        }
    }
    // Review round 3, fix 4: the report agrees with the published state, whose
    // level is the loudest unit's (a unit at its minimum under a silent
    // primary), and `attenuated` counts every unit.
    let loudest = route
        .units()
        .iter()
        .zip(&targets)
        .flat_map(|(unit, raws)| raws.iter().map(|&raw| curve.db(raw, &unit.ranges)))
        .fold(f64::NEG_INFINITY, f64::max);
    report.applied_db = targets[0]
        .iter()
        .map(|&raw| curve.db(raw, &primary.ranges).max(loudest))
        .collect();
    let key = original_volume_device_key(device);
    let records = ORIGINAL_HARDWARE_VOLUME.lock();
    report.attenuated =
        route
            .units()
            .iter()
            .zip(&targets)
            .zip(&current)
            .any(|((unit, targets), now)| {
                let originals = records
                    .peek(&key, unit)
                    .map(|original| original.channels.clone())
                    .unwrap_or_else(|| now.clone());
                targets
                    .iter()
                    .zip(&originals)
                    .any(|(applied, original)| applied < original)
            });
    Ok(wrote)
}

/// The start-up step on one unit. Caller holds HARDWARE_VOLUME_MUTEX.
fn run_unit_startup_volume(
    device: &UsbDevice,
    control: &HardwareVolumeControl,
) -> Result<(StartupVolumeReport, bool), String> {
    let startup = settings().config.startup_volume;
    let current = read_channel_volumes(device, control)?;
    let originals = ORIGINAL_HARDWARE_VOLUME
        .lock()
        .peek(&original_volume_device_key(device), control)
        .map(|original| original.channels.clone())
        .unwrap_or_else(|| current.clone());
    apply_startup_volume(
        startup,
        &originals,
        current,
        &control.ranges,
        playback_volume_curve(),
        |channel_index, raw| {
            write_feature_unit_i16_control(
                device,
                control.interface_number,
                control.feature_unit_id,
                control.volume_channels[channel_index],
                UAC2_FEATURE_UNIT_VOLUME_CONTROL,
                raw,
            )
        },
        || read_channel_volumes(device, control),
    )
}

/// The start-up step against any DAC that can write and read a channel. Returns
/// the report and whether anything was written.
///
/// `originals` are the levels before the library first touched the DAC, `current`
/// the levels now (the same on a first open). Each channel is lowered to
/// `min(its level, max_db)`; if that leaves channels at different levels, the
/// louder ones follow the quietest so the control, which holds one level, stays
/// usable. Only channels that change are written, and every channel is read back
/// and compared with what was meant: any difference is an error and the caller
/// treats the control as unusable.
pub(super) fn apply_startup_volume(
    startup: StartupVolume,
    originals: &[i16],
    current: Vec<i16>,
    ranges: &[RawRange],
    curve: VolumeCurve,
    mut write: impl FnMut(usize, i16) -> Result<(), String>,
    mut read_back: impl FnMut() -> Result<Vec<i16>, String>,
) -> Result<(StartupVolumeReport, bool), String> {
    let (targets, clamped_to_minimum, max_db) = match startup {
        StartupVolume::Keep => (current.clone(), false, None),
        StartupVolume::Attenuate { max_db } => {
            if matches!(curve, VolumeCurve::Decibels { .. }) {
                let plan = plan_startup_attenuation(&current, ranges, max_db);
                (
                    single_level(plan.targets),
                    plan.clamped_to_minimum,
                    Some(max_db),
                )
            } else {
                let min = volume_bounds(ranges).0;
                let ceiling = curve.floor_db(max_db, ranges);
                let targets = current
                    .iter()
                    .map(|raw| (*raw).min(ceiling.unwrap_or(min)))
                    .collect();
                (single_level(targets), ceiling.is_none(), Some(max_db))
            }
        }
    };
    let mut lowered = false;
    for (index, (&target, &now)) in targets.iter().zip(&current).enumerate() {
        if target != now {
            write(index, target)?;
            lowered = true;
        }
    }
    if lowered {
        let after = read_back()?;
        if after != targets {
            return Err(format!(
                "the attenuation could not be verified: wrote {targets:?}, the DAC reads {after:?}"
            ));
        }
    }
    let db = |raws: &[i16]| {
        raws.iter()
            .map(|&raw| curve.db(raw, ranges))
            .collect::<Vec<_>>()
    };
    let original_db = db(originals);
    let limit_db = original_db.iter().copied().fold(f64::INFINITY, f64::min);
    let report = StartupVolumeReport {
        attenuated: targets
            .iter()
            .zip(originals)
            .any(|(&applied, &original)| applied < original),
        limit_db: if limit_db.is_finite() {
            limit_db
        } else {
            db(&targets).first().copied().unwrap_or(0.0)
        },
        original_db,
        applied_db: db(&targets),
        clamped_to_minimum,
        max_db,
    };
    Ok((report, lowered))
}

/// What the start-up step did for the route in use now.
pub(crate) fn startup_report() -> Option<StartupVolumeReport> {
    let guard = SESSION_STATE.lock();
    let state = guard.as_ref()?;
    let control = state.hardware_volume_control.as_ref()?;
    state
        .startup_volume
        .as_ref()
        .filter(|status| status.route.same_route(control))
        .map(|status| status.report.clone())
}

/// Whether the start-up step lowered the level while this DAC was opened, with
/// the level it left.
pub(crate) fn startup_lowered_volume() -> Option<VolumeState> {
    let guard = SESSION_STATE.lock();
    let state = guard.as_ref()?;
    state
        .startup_volume
        .as_ref()
        .filter(|status| status.lowered)?;
    state.hardware_volume_state
}

/// `Err(VolumeUnavailable)` when a hardware volume control is required and the
/// DAC has no usable one.
pub(crate) fn ensure_volume_if_required(required: bool) -> Result<(), crate::Error> {
    if !required || has_hardware_volume() {
        return Ok(());
    }
    let reason = SESSION_STATE
        .lock()
        .as_ref()
        .and_then(|state| state.hardware_volume_error.clone())
        .unwrap_or_else(|| "no volume control was found".to_string());
    log_warn!("[USB] No usable hardware volume and one is required: {reason}");
    Err(crate::Error::VolumeUnavailable)
}
