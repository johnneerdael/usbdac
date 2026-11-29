//! Biquad filters used by the AutoEq headphone-correction stage.
//!
//! AutoEq's `ParametricEQ.txt` files contain peaking filters (`PK`) and shelving
//! filters with a Q (`LSC`, `HSC`). The coefficient equations are the standard
//! RBJ audio-EQ cookbook forms; the output of the catalogue build is checked
//! against the same equations in `tests/`.
//!
//! The processor runs transposed direct form II in `f64` and keeps one state per
//! channel and section. The filters are causal: the stage adds no buffered
//! latency. It does change phase, because a minimum-phase correction cannot
//! correct magnitude without it. That is a property of the correction, not a
//! defect, and the documentation says so.

/// The three filter shapes AutoEq 4.x emits.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FilterKind {
    /// `PK`: peaking filter.
    Peaking,
    /// `LSC` / `LS`: low shelf with a Q.
    LowShelf,
    /// `HSC` / `HS`: high shelf with a Q.
    HighShelf,
}

impl FilterKind {
    /// Stable lower-case name used in diagnostics and the JNI bridge.
    pub const fn code(self) -> &'static str {
        match self {
            Self::Peaking => "peaking",
            Self::LowShelf => "low_shelf",
            Self::HighShelf => "high_shelf",
        }
    }
}

/// One correction band, exactly as AutoEq stores it.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Filter {
    pub kind: FilterKind,
    /// Centre frequency in Hz.
    pub freq_hz: f32,
    /// Gain in dB at the centre frequency (peaking) or in the shelf plateau.
    pub gain_db: f32,
    /// Quality factor. AutoEq limits peaking to 0.182..6.0 and shelves to 0.4..0.7.
    pub q: f32,
}

impl Filter {
    /// Magnitude response at `freq_hz` for a filter running at `sample_rate_hz`,
    /// in dB. The catalogue stores the curve the profile was fitted to; this is
    /// the same evaluation, used for the headroom guard and the UI curve.
    pub fn magnitude_db(&self, sample_rate_hz: u32, freq_hz: f64) -> f64 {
        let coefficients = Coefficients::new(self, sample_rate_hz as f64);
        coefficients.magnitude_db(sample_rate_hz as f64, freq_hz)
    }
}

/// The largest boost of a cascade at `sample_rate_hz`, over the audible band.
///
/// The catalogue stores the value at its design rate; the processor recomputes
/// it at the rate actually in use, after any bass/treble/max-gain customisation.
pub(crate) fn cascade_max_gain_db(filters: &[Filter], sample_rate_hz: u32) -> f64 {
    let top = 20_000f64.min(sample_rate_hz as f64 * 0.45);
    if top <= 20.0 {
        return 0.0;
    }
    let steps = 480usize;
    let mut maximum = f64::NEG_INFINITY;
    for index in 0..=steps {
        let fraction = index as f64 / steps as f64;
        let freq = 20.0 * (top / 20.0).powf(fraction);
        let response = filters
            .iter()
            .map(|filter| filter.magnitude_db(sample_rate_hz, freq))
            .sum::<f64>();
        maximum = maximum.max(response);
    }
    maximum
}

/// Normalised biquad coefficients, standard RBJ sign convention:
/// `H(z) = (b0 + b1 z^-1 + b2 z^-2) / (1 + a1 z^-1 + a2 z^-2)`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub(crate) struct Coefficients {
    pub(crate) b0: f64,
    pub(crate) b1: f64,
    pub(crate) b2: f64,
    pub(crate) a1: f64,
    pub(crate) a2: f64,
}

impl Coefficients {
    pub(crate) fn new(filter: &Filter, sample_rate_hz: f64) -> Self {
        let a = 10f64.powf(filter.gain_db as f64 / 40.0);
        let w0 = std::f64::consts::TAU * filter.freq_hz as f64 / sample_rate_hz;
        let cos_w0 = w0.cos();
        let alpha = w0.sin() / (2.0 * filter.q as f64);
        let sqrt_a = a.sqrt();
        let two_sqrt_a_alpha = 2.0 * sqrt_a * alpha;
        match filter.kind {
            FilterKind::Peaking => {
                let a0 = 1.0 + alpha / a;
                Self {
                    b0: (1.0 + alpha * a) / a0,
                    b1: (-2.0 * cos_w0) / a0,
                    b2: (1.0 - alpha * a) / a0,
                    a1: (-2.0 * cos_w0) / a0,
                    a2: (1.0 - alpha / a) / a0,
                }
            }
            FilterKind::LowShelf => {
                let a0 = (a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha;
                Self {
                    b0: a * ((a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha) / a0,
                    b1: 2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0) / a0,
                    b2: a * ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha) / a0,
                    a1: -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0) / a0,
                    a2: ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha) / a0,
                }
            }
            FilterKind::HighShelf => {
                let a0 = (a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha;
                Self {
                    b0: a * ((a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha) / a0,
                    b1: -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0) / a0,
                    b2: a * ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha) / a0,
                    a1: 2.0 * ((a - 1.0) - (a + 1.0) * cos_w0) / a0,
                    a2: ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha) / a0,
                }
            }
        }
    }

    pub(crate) fn magnitude_db(&self, sample_rate_hz: f64, freq_hz: f64) -> f64 {
        let w = std::f64::consts::TAU * freq_hz / sample_rate_hz;
        let (sin_w, cos_w) = w.sin_cos();
        // z^-1 = cos(w) - j sin(w); z^-2 = cos(2w) - j sin(2w).
        let cos_2w = cos_w * cos_w - sin_w * sin_w;
        let sin_2w = 2.0 * sin_w * cos_w;

        let numerator_re = self.b0 + self.b1 * cos_w + self.b2 * cos_2w;
        let numerator_im = -self.b1 * sin_w - self.b2 * sin_2w;
        let denominator_re = 1.0 + self.a1 * cos_w + self.a2 * cos_2w;
        let denominator_im = -self.a1 * sin_w - self.a2 * sin_2w;

        let numerator_mag = numerator_re.hypot(numerator_im);
        let denominator_mag = denominator_re.hypot(denominator_im);
        if denominator_mag == 0.0 || numerator_mag == 0.0 {
            return f64::NEG_INFINITY;
        }
        20.0 * (numerator_mag / denominator_mag).log10()
    }

    /// Processes one sample through a transposed direct-form II section.
    pub(crate) fn process(&self, state: &mut SectionState, x: f64) -> f64 {
        let y = self.b0 * x + state.z1;
        state.z1 = self.b1 * x - self.a1 * y + state.z2;
        state.z2 = self.b2 * x - self.a2 * y;
        y
    }
}

/// State of one biquad section for one channel.
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub(crate) struct SectionState {
    pub(crate) z1: f64,
    pub(crate) z2: f64,
}

#[cfg(test)]
mod tests {
    use super::*;

    const FS: f64 = 48_000.0;

    fn filter(kind: FilterKind, freq_hz: f32, gain_db: f32, q: f32) -> Filter {
        Filter {
            kind,
            freq_hz,
            gain_db,
            q,
        }
    }

    #[test]
    fn peaking_has_gain_at_centre_and_unity_at_the_edges() {
        let f = filter(FilterKind::Peaking, 1_000.0, 6.0, 1.0);
        assert!((f.magnitude_db(48_000, 1_000.0) - 6.0).abs() < 1e-6);
        assert!(f.magnitude_db(48_000, 20.0).abs() < 0.01);
        assert!(f.magnitude_db(48_000, 20_000.0).abs() < 0.05);
    }

    #[test]
    fn low_shelf_reaches_its_gain_at_dc_and_unity_at_nyquist() {
        let f = filter(FilterKind::LowShelf, 105.0, 6.4, 0.70);
        assert!((f.magnitude_db(48_000, 0.0) - 6.4).abs() < 1e-6);
        assert!(f.magnitude_db(48_000, 20_000.0).abs() < 0.01);
    }

    #[test]
    fn high_shelf_is_unity_at_dc_and_reaches_its_gain_at_nyquist() {
        let f = filter(FilterKind::HighShelf, 10_000.0, -2.1, 0.70);
        assert!(f.magnitude_db(48_000, 0.0).abs() < 1e-6);
        assert!((f.magnitude_db(48_000, 24_000.0) + 2.1).abs() < 1e-6);
    }

    #[test]
    fn processing_matches_the_declared_magnitude() {
        let f = filter(FilterKind::Peaking, 1_000.0, 6.0, 1.0);
        let coefficients = Coefficients::new(&f, FS);
        let mut state = SectionState::default();
        let amplitude = 0.1;
        let mut output = Vec::with_capacity(48_000);
        for index in 0..48_000 {
            let x = amplitude * (std::f64::consts::TAU * 1_000.0 * index as f64 / FS).sin();
            output.push(coefficients.process(&mut state, x));
        }
        // Ignore the start-up transient.
        let rms =
            (output[4_800..].iter().map(|x| x * x).sum::<f64>() / (48_000 - 4_800) as f64).sqrt();
        let measured_db = 20.0 * (rms / (amplitude / 2f64.sqrt())).log10();
        assert!(
            (measured_db - 6.0).abs() < 0.05,
            "measured {measured_db} dB"
        );
    }
}
