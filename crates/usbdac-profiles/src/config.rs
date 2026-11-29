//! The app-owned profile document.
//!
//! A profile is deliberately a *document*, not library state: the app persists it,
//! names it, and decides which one is active. The library validates it, applies it
//! and can explain it. A profile is a list of typed stages, so later stages
//! (hearing compensation, crossfeed, loudness, per-DAC preferences) can be added
//! without giving every app a second settings model.

use serde::{Deserialize, Serialize};

use crate::{Error, Result};

/// The only profile schema this build understands.
pub const PROFILE_SCHEMA: &str = "usbdac.profiles/v1";

/// AutoEq's default bass-boost shelf: 105 Hz, Q 0.7.
pub const BASS_BOOST_FC_HZ: f32 = 105.0;
/// AutoEq's default treble-boost shelf: 10 kHz, Q 0.7.
pub const TREBLE_BOOST_FC_HZ: f32 = 10_000.0;
/// The Q AutoEq uses for both boost shelves.
pub const BOOST_Q: f32 = 0.7;
/// AutoEq's optimizer default for `--max-gain`; a suggested starting point for
/// the ceiling, not the value already used by every shipped profile.
pub const AUTOEQ_DEFAULT_MAX_GAIN_DB: f32 = 6.0;
/// The widest boost/cut the stage accepts, in dB.
pub const MAX_BOOST_DB: f32 = 12.0;
/// The highest per-band ceiling the user may set.
pub const MAX_GAIN_CEILING_DB: f32 = 24.0;

fn default_schema() -> String {
    PROFILE_SCHEMA.to_string()
}

/// One headphone-correction stage: a reference into the shipped AutoEq catalogue.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HeadphoneCorrection {
    /// Catalogue id, for example `oratory1990/over-ear/Sennheiser HD 650`.
    /// The app stores this, not the filter coefficients, so a catalogue update can
    /// improve the correction without migrating every saved profile.
    pub profile: String,
    /// Extra attenuation on top of the profile's preamp, in dB. `0.0` is neutral;
    /// the value must be in `[-24.0, 0.0]`. Positive values are refused rather
    /// than silently clipped.
    #[serde(default)]
    pub extra_headroom_db: f32,
    /// Extra bass shelf on top of the AutoEq fit: a low shelf at 105 Hz, Q 0.7.
    /// `0.0` is neutral; `-12..=12` dB. Positive values add a boost, negative
    /// values a cut.
    #[serde(default)]
    pub bass_boost_db: f32,
    /// Extra treble shelf on top of the AutoEq fit: a high shelf at 10 kHz,
    /// Q 0.7. `0.0` is neutral; `-12..=12` dB.
    #[serde(default)]
    pub treble_boost_db: f32,
    /// Optional per-band ceiling for positive gains, in dB (`0..=24`). `null`
    /// keeps the AutoEq fit as shipped. This is a post-fit constraint, not a
    /// re-optimisation; the graph and the processor report the clamped result.
    #[serde(default)]
    pub max_gain_db: Option<f32>,
    /// Catalogue version the profile was selected against. Informational: the
    /// processor still applies a matching id, but the app can tell the user that
    /// the correction changed after a library update.
    #[serde(default)]
    pub catalog_version: Option<String>,
}

/// A typed profile stage.
///
/// The tag is the stable public name. A newer document with a stage this build
/// does not know is refused with [`Error::UnsupportedStage`], never applied
/// partially: playing something other than the profile the user saved is worse
/// than saying the profile needs a newer library.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum Stage {
    /// AutoEq parametric correction for one headphone model.
    HeadphoneCorrection(HeadphoneCorrection),
}

impl Stage {
    /// Stable stage name used in diagnostics and the JNI bridge.
    pub const fn kind(&self) -> &'static str {
        match self {
            Self::HeadphoneCorrection(_) => "headphone_correction",
        }
    }

    fn validate(&self) -> Result<()> {
        match self {
            Self::HeadphoneCorrection(correction) => correction.validate(),
        }
    }
}

/// A user-owned playback profile.
///
/// `enabled = false` is the default and means the driver receives the app's
/// samples unchanged. Disabling a profile keeps its stages so the listener does
/// not lose the settings by turning it off.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PassageProfile {
    #[serde(default = "default_schema")]
    pub schema: String,
    /// App-owned identity, preserved across a JSON round trip. The library does
    /// not generate ids or resolve duplicates.
    #[serde(default)]
    pub id: Option<String>,
    /// App-owned display name, preserved across a JSON round trip.
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub stages: Vec<Stage>,
}

impl Default for PassageProfile {
    fn default() -> Self {
        Self {
            schema: default_schema(),
            id: None,
            name: None,
            enabled: false,
            stages: Vec::new(),
        }
    }
}

impl PassageProfile {
    /// Parses a profile. Unknown stage types are reported with their name; a
    /// malformed document is [`Error::InvalidConfig`]. Unknown *top-level*
    /// fields are ignored so app metadata can live beside the profile.
    pub fn from_json(json: &str) -> Result<Self> {
        let value: serde_json::Value =
            serde_json::from_str(json).map_err(|error| Error::InvalidConfig(error.to_string()))?;
        if let Some(stages) = value.get("stages").and_then(|stages| stages.as_array()) {
            for stage in stages {
                if let Some(kind) = stage.get("type").and_then(|kind| kind.as_str()) {
                    if kind != "headphoneCorrection" {
                        return Err(Error::UnsupportedStage(kind.to_string()));
                    }
                }
            }
        }
        let profile: Self = serde_json::from_value(value)
            .map_err(|error| Error::InvalidConfig(error.to_string()))?;
        profile.validate()?;
        Ok(profile)
    }

    /// Serialises the profile as the stable `usbdac.profiles/v1` document.
    pub fn to_json(&self) -> Result<String> {
        serde_json::to_string_pretty(self).map_err(|error| Error::InvalidConfig(error.to_string()))
    }

    /// Structural validation. Catalogue existence is checked when a processor is
    /// built, because a profile can be stored while the catalogue is unavailable.
    pub fn validate(&self) -> Result<()> {
        if self.schema != PROFILE_SCHEMA {
            return Err(Error::InvalidConfig(format!(
                "schema must be {PROFILE_SCHEMA}, found {}",
                self.schema
            )));
        }
        if self.enabled && self.stages.is_empty() {
            return Err(Error::InvalidConfig(
                "an enabled profile needs at least one stage".to_string(),
            ));
        }
        let corrections = self
            .stages
            .iter()
            .filter(|stage| matches!(stage, Stage::HeadphoneCorrection(_)))
            .count();
        if corrections > 1 {
            return Err(Error::InvalidConfig(
                "a profile may contain one headphone correction".to_string(),
            ));
        }
        for stage in &self.stages {
            stage.validate()?;
        }
        Ok(())
    }

    /// The headphone-correction stage, when the profile has one.
    pub fn headphone_correction(&self) -> Option<&HeadphoneCorrection> {
        self.stages.first().map(|stage| match stage {
            Stage::HeadphoneCorrection(correction) => correction,
        })
    }

    /// The stage names this build understands, in profile order.
    pub fn stage_kinds(&self) -> Vec<&'static str> {
        self.stages.iter().map(Stage::kind).collect()
    }
}

impl HeadphoneCorrection {
    fn validate(&self) -> Result<()> {
        if self.profile.trim().is_empty() {
            return Err(Error::InvalidConfig(
                "headphoneCorrection.profile must not be empty".to_string(),
            ));
        }
        if !self.extra_headroom_db.is_finite() || !(-24.0..=0.0).contains(&self.extra_headroom_db) {
            return Err(Error::InvalidConfig(format!(
                "headphoneCorrection.extraHeadroomDb must be between -24 and 0 dB, found {}",
                self.extra_headroom_db
            )));
        }
        for (name, value) in [
            ("bassBoostDb", self.bass_boost_db),
            ("trebleBoostDb", self.treble_boost_db),
        ] {
            if !value.is_finite() || !(-MAX_BOOST_DB..=MAX_BOOST_DB).contains(&value) {
                return Err(Error::InvalidConfig(format!(
                    "headphoneCorrection.{name} must be between {} and {} dB, found {value}",
                    -MAX_BOOST_DB, MAX_BOOST_DB
                )));
            }
        }
        if let Some(max_gain) = self.max_gain_db {
            if !max_gain.is_finite() || !(0.0..=MAX_GAIN_CEILING_DB).contains(&max_gain) {
                return Err(Error::InvalidConfig(format!(
                    "headphoneCorrection.maxGainDb must be between 0 and {} dB, found {max_gain}",
                    MAX_GAIN_CEILING_DB
                )));
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn minimal_document_round_trips() {
        let profile = PassageProfile::from_json(
            r#"{
                "schema": "usbdac.profiles/v1",
                "enabled": true,
                "stages": [
                    {
                        "type": "headphoneCorrection",
                        "profile": "oratory1990/over-ear/Sennheiser HD 650"
                    }
                ]
            }"#,
        )
        .unwrap();
        assert!(profile.enabled);
        assert_eq!(
            profile.headphone_correction().unwrap().profile,
            "oratory1990/over-ear/Sennheiser HD 650"
        );
        let json = profile.to_json().unwrap();
        let again = PassageProfile::from_json(&json).unwrap();
        assert_eq!(profile, again);
    }

    #[test]
    fn app_metadata_is_preserved() {
        let profile = PassageProfile::from_json(
            r#"{
                "schema": "usbdac.profiles/v1",
                "id": "8d3c1f2e",
                "name": "My HD 650",
                "enabled": false
            }"#,
        )
        .unwrap();
        assert_eq!(profile.id.as_deref(), Some("8d3c1f2e"));
        assert_eq!(profile.name.as_deref(), Some("My HD 650"));
        let again = PassageProfile::from_json(&profile.to_json().unwrap()).unwrap();
        assert_eq!(profile, again);
    }

    #[test]
    fn disabled_profile_keeps_its_stages() {
        let profile = PassageProfile::from_json(
            r#"{
                "schema": "usbdac.profiles/v1",
                "enabled": false,
                "stages": [{"type": "headphoneCorrection", "profile": "x"}]
            }"#,
        )
        .unwrap();
        assert!(!profile.enabled);
        assert_eq!(profile.stages.len(), 1);
    }

    #[test]
    fn enabled_profile_without_a_stage_is_refused() {
        let error =
            PassageProfile::from_json(r#"{"schema": "usbdac.profiles/v1", "enabled": true}"#)
                .unwrap_err();
        assert!(matches!(error, Error::InvalidConfig(_)));
    }

    #[test]
    fn positive_headroom_is_refused() {
        let error = PassageProfile::from_json(
            r#"{
                "schema": "usbdac.profiles/v1",
                "enabled": true,
                "stages": [{"type": "headphoneCorrection", "profile": "x", "extraHeadroomDb": 3.0}]
            }"#,
        )
        .unwrap_err();
        assert!(matches!(error, Error::InvalidConfig(_)));
    }

    #[test]
    fn unknown_stage_is_named() {
        let error = PassageProfile::from_json(
            r#"{
                "schema": "usbdac.profiles/v1",
                "enabled": true,
                "stages": [{"type": "crossfeed", "amount": 0.3}]
            }"#,
        )
        .unwrap_err();
        assert_eq!(error, Error::UnsupportedStage("crossfeed".to_string()));
    }

    #[test]
    fn customization_fields_round_trip() {
        let profile = PassageProfile::from_json(
            r#"{
                "schema": "usbdac.profiles/v1",
                "enabled": true,
                "stages": [{
                    "type": "headphoneCorrection",
                    "profile": "oratory1990/over-ear/Sennheiser HD 650",
                    "bassBoostDb": 4.5,
                    "trebleBoostDb": -2.0,
                    "maxGainDb": 6.0
                }]
            }"#,
        )
        .unwrap();
        let correction = profile.headphone_correction().unwrap();
        assert_eq!(correction.bass_boost_db, 4.5);
        assert_eq!(correction.treble_boost_db, -2.0);
        assert_eq!(correction.max_gain_db, Some(6.0));
        let json = profile.to_json().unwrap();
        assert!(json.contains("\"bassBoostDb\": 4.5"));
        assert!(json.contains("\"maxGainDb\": 6.0"));
        let again = PassageProfile::from_json(&json).unwrap();
        assert_eq!(profile, again);
    }

    #[test]
    fn out_of_range_customization_is_refused() {
        for fragment in [
            r#""bassBoostDb": 13.0"#,
            r#""trebleBoostDb": -13.0"#,
            r#""maxGainDb": -1.0"#,
            r#""maxGainDb": 25.0"#,
        ] {
            let json = format!(
                r#"{{
                    "schema": "usbdac.profiles/v1",
                    "enabled": true,
                    "stages": [{{"type": "headphoneCorrection", "profile": "x", {fragment}}}]
                }}"#
            );
            assert!(
                matches!(
                    PassageProfile::from_json(&json),
                    Err(Error::InvalidConfig(_))
                ),
                "accepted {fragment}"
            );
        }
    }

    #[test]
    fn two_headphone_corrections_are_refused() {
        let error = PassageProfile::from_json(
            r#"{
                "schema": "usbdac.profiles/v1",
                "enabled": true,
                "stages": [
                    {"type": "headphoneCorrection", "profile": "a"},
                    {"type": "headphoneCorrection", "profile": "b"}
                ]
            }"#,
        )
        .unwrap_err();
        assert!(
            matches!(error, Error::InvalidConfig(message) if message.contains("one headphone correction"))
        );
    }

    #[test]
    fn wrong_schema_is_refused() {
        let error =
            PassageProfile::from_json(r#"{"schema": "usbdac.profiles/v2", "enabled": false}"#)
                .unwrap_err();
        assert!(matches!(error, Error::InvalidConfig(_)));
    }

    #[test]
    fn unknown_top_level_fields_are_ignored() {
        let profile = PassageProfile::from_json(
            r#"{
                "schema": "usbdac.profiles/v1",
                "enabled": false,
                "name": "My listening profile"
            }"#,
        )
        .unwrap();
        assert!(!profile.enabled);
        assert!(profile.stage_kinds().is_empty());
    }
}
