use rusb::{SyncType, TransferType, UsageType};

#[derive(Debug, Clone, Copy)]
pub(crate) struct FeedbackEndpointCandidate {
    pub alt_setting: u8,
    pub address: u8,
    pub transfer_type: TransferType,
    pub usage_type: UsageType,
    pub interval: u8,
    pub max_packet_size: u16,
}

/// The IN endpoint a playback data endpoint's bSynchAddress names.
///
/// UAC1 §3.7.2.2 (`references/usb-if/text/uac1_audio10.txt:1461-1463`) says
/// bSynchAddress "contains the address of the synch endpoint"; some devices
/// omit the direction bit. ALSA's generic rule compares it with the IN bit
/// forced (`references/linux/sound/usb/pcm.c:391-394`,
/// snd_usb_audioformat_set_sync_ep: `bSynchAddress | USB_DIR_IN`). Zero stays
/// zero: no synch endpoint is named.
pub(crate) fn playback_synch_address(synch_address: u8) -> u8 {
    if synch_address == 0 {
        0
    } else {
        synch_address | 0x80
    }
}

/// Select explicit feedback within one interface, only from the data endpoint's
/// selected alternate setting. Repeated addresses in inactive alts are not ambiguity.
pub(crate) fn select_explicit_feedback_endpoint(
    selected_alt: u8,
    synch_address: u8,
    sync_type: SyncType,
    endpoints: impl IntoIterator<Item = FeedbackEndpointCandidate>,
) -> Result<Option<FeedbackEndpointCandidate>, Vec<u8>> {
    let endpoints: Vec<_> = endpoints
        .into_iter()
        .filter(|endpoint| {
            endpoint.alt_setting == selected_alt
                && (endpoint.address & 0x80) != 0
                && matches!(
                    endpoint.transfer_type,
                    TransferType::Isochronous | TransferType::Interrupt
                )
                && endpoint.interval > 0
                && (endpoint.max_packet_size & 0x07ff) >= 3
        })
        .collect();

    // UAC1 and some UAC2 devices link the feedback endpoint explicitly. ALSA
    // takes the named endpoint whatever its usage bits (pcm.c:391-410; only
    // usage 10 makes it implicit), so a usage-00 endpoint is accepted here,
    // but only because bSynchAddress names it.
    let synch_address = playback_synch_address(synch_address);
    if synch_address != 0 {
        return Ok(endpoints
            .iter()
            .find(|endpoint| {
                endpoint.address == synch_address && endpoint.usage_type != UsageType::FeedbackData
            })
            .copied());
    }

    if sync_type != SyncType::Asynchronous {
        return Ok(None);
    }

    // rusb maps usage 0b01 to Feedback, but 0b10 (FeedbackData) carries
    // implicit-feedback audio, not a fixed-point explicit clock report.
    let candidates: Vec<_> = endpoints
        .into_iter()
        .filter(|endpoint| endpoint.usage_type == UsageType::Feedback)
        .collect();
    match candidates.as_slice() {
        [] => Ok(None),
        [endpoint] => Ok(Some(*endpoint)),
        _ => Err(candidates.iter().map(|endpoint| endpoint.address).collect()),
    }
}

#[cfg(test)]
mod implicit_link_tests {
    use super::*;
    fn endpoint(address: u8, usage_type: UsageType) -> FeedbackEndpointCandidate {
        FeedbackEndpointCandidate {
            alt_setting: 1,
            address,
            transfer_type: TransferType::Isochronous,
            usage_type,
            interval: 1,
            max_packet_size: 4,
        }
    }
    #[test]
    fn declared_marked_data_never_falls_through_to_unrelated_explicit_pipe() {
        let explicit = endpoint(0x81, UsageType::Feedback);
        let marked = endpoint(0x82, UsageType::FeedbackData);
        assert!(select_explicit_feedback_endpoint(
            1,
            0x82,
            SyncType::Asynchronous,
            [explicit, marked]
        )
        .unwrap()
        .is_none());
        assert!(select_explicit_feedback_endpoint(
            1,
            0x83,
            SyncType::Asynchronous,
            [explicit, marked]
        )
        .unwrap()
        .is_none());
        assert_eq!(
            select_explicit_feedback_endpoint(1, 0, SyncType::Asynchronous, [explicit, marked])
                .unwrap()
                .unwrap()
                .address,
            0x81
        );
    }
}
