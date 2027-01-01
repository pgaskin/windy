// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: AGPL-3.0-or-later

use material_colors::color::Argb;
use material_colors::hct::Hct;

// Android uses the CAM16 hue and CIELAB L* for the Material You palette, and
// requires a chroma of at least 5.

use crate::config::{Theme, ThemeColors};

// average color coverage for a few locations and default colors/params
const BG_SPEED_RATIO: f32 = 0.3110; // average mix from bg1 to bg2 (i.e., wind speed)
const FG_RATIO: f32 = 0.2141; // average screen coverage of streamlines if fully opaque
const FAST_COVERAGE: f32 = 0.0228; // average mix from slow to fast color (considering only streamlines)
const FAST_COVERAGE_WEIGHTED: f32 = 0.0061; // with twice the weight for the fast color (since most themes have different alphas for fast and slow)

// color adjustments for android
const MIN_CHROMA: f64 = 8.0; // minimum chroma to clamp tint to
const MAX_CHROMA: f64 = 60.0; // maximum chroma to clamp tint to
const MIN_TONE: f64 = 15.0; // minimum tone to clamp to (so it doesn't turn monochrome)
const MAX_TONE: f64 = 90.0; // minimum tone to clamp to (so it doesn't turn monochrome)

impl ThemeColors {
    fn all(&self) -> [[f32; 4]; 4] {
        [
            self.bg_color1,
            self.bg_color2,
            self.slow_wind_color,
            self.fast_wind_color,
        ]
    }

    /// Roughly estimate the percentage of a frame covered by each color.
    pub fn area(&self) -> [f32; 4] {
        // take streamlines out first, then split the rest for the background
        let slow_alpha = self.slow_wind_color[3];
        let extra_alpha = self.fast_wind_color[3] - slow_alpha;
        let slow = slow_alpha * (FG_RATIO - FAST_COVERAGE)
            + extra_alpha * (FAST_COVERAGE - FAST_COVERAGE_WEIGHTED);
        let fast = slow_alpha * FAST_COVERAGE + extra_alpha * FAST_COVERAGE_WEIGHTED;
        let bg = 1.0 - slow - fast;
        [bg * (1.0 - BG_SPEED_RATIO), bg * BG_SPEED_RATIO, slow, fast]
    }

    /// Compute the Android system wallpaper color for a theme.
    pub fn wallpaper_color(&self) -> [f32; 3] {
        let area = self.area();
        let mut best = hct(self.bg_color1);
        let mut best_weight = f32::MIN;
        for (color, area) in self.all().into_iter().zip(area) {
            let hct = hct(color);
            let chroma = hct.get_chroma() as f32;
            let weight = area.max(0.0) * chroma * chroma;
            if weight > best_weight {
                best = hct;
                best_weight = weight;
            }
        }
        rgb(Hct::from(
            best.get_hue(),
            best.get_chroma().clamp(MIN_CHROMA, MAX_CHROMA),
            best.get_tone().clamp(MIN_TONE, MAX_TONE),
        ))
    }

    /// Interpolate theme colors from self (0) to other (1) in OkLab..
    pub fn mix(&self, other: &ThemeColors, t: f32) -> ThemeColors {
        ThemeColors {
            slow_wind_color: mix_oklab(self.slow_wind_color, other.slow_wind_color, t),
            fast_wind_color: mix_oklab(self.fast_wind_color, other.fast_wind_color, t),
            bg_color1: mix_oklab(self.bg_color1, other.bg_color1, t),
            bg_color2: mix_oklab(self.bg_color2, other.bg_color2, t),
        }
    }
}

impl Theme {
    pub fn wallpaper_color(&self) -> [f32; 3] {
        self.colors.wallpaper_color()
    }
}

// Oklab, for interpolating between colors without the muddy midpoints with sRGB
// interpolation (https://bottosson.github.io/posts/oklab/). HCT would be the
// obvious choice since it's already used above, but mixing two themes should
// take the shortest path, rather than going through all hues.

/// Interpolates two `[r, g, b, a]` colors from `[0,1]` in the Oklab color
/// space, with `t` from 0 (`a`) to 1 (`b`). The alpha is interpolated directly.
pub fn mix_oklab(a: [f32; 4], b: [f32; 4], t: f32) -> [f32; 4] {
    if t.is_nan() || t <= 0.0 {
        return a;
    }
    if t >= 1.0 {
        return b;
    }
    let lerp = |x: f32, y: f32| x + (y - x) * t;
    let [l1, a1, b1] = oklab(a);
    let [l2, a2, b2] = oklab(b);
    let [r, g, bl] = oklab_rgb([lerp(l1, l2), lerp(a1, a2), lerp(b1, b2)]);
    [r, g, bl, lerp(a[3], b[3])]
}

/// `[r, g, b, a]` from `[0,1]` to Oklab `[L, a, b]`, discarding the alpha.
fn oklab(rgba: [f32; 4]) -> [f32; 3] {
    let r = srgb_to_linear(rgba[0]);
    let g = srgb_to_linear(rgba[1]);
    let b = srgb_to_linear(rgba[2]);
    let l = (0.412_221_46 * r + 0.536_332_55 * g + 0.051_445_995 * b).cbrt();
    let m = (0.211_903_5 * r + 0.680_699_5 * g + 0.107_396_96 * b).cbrt();
    let s = (0.088_302_46 * r + 0.281_718_85 * g + 0.629_978_7 * b).cbrt();
    [
        0.210_454_26 * l + 0.793_617_8 * m - 0.004_072_047 * s,
        1.977_998_5 * l - 2.428_592_2 * m + 0.450_593_7 * s,
        0.025_904_037 * l + 0.782_771_77 * m - 0.808_675_77 * s,
    ]
}

/// Oklab `[L, a, b]` to `[r, g, b]` from `[0,1]`, clamped to the sRGB gamut.
fn oklab_rgb(lab: [f32; 3]) -> [f32; 3] {
    let [ll, aa, bb] = lab;
    let l = (ll + 0.396_337_78 * aa + 0.215_803_76 * bb).powi(3);
    let m = (ll - 0.105_561_346 * aa - 0.063_854_17 * bb).powi(3);
    let s = (ll - 0.089_484_18 * aa - 1.291_485_5 * bb).powi(3);
    [
        linear_to_srgb(4.076_741_7 * l - 3.307_711_6 * m + 0.230_969_94 * s),
        linear_to_srgb(-1.268_438 * l + 2.609_757_4 * m - 0.341_319_38 * s),
        linear_to_srgb(-0.004_196_086_3 * l - 0.703_418_6 * m + 1.707_614_7 * s),
    ]
}

fn srgb_to_linear(c: f32) -> f32 {
    let c = c.clamp(0.0, 1.0);
    if c <= 0.040_45 {
        c / 12.92
    } else {
        ((c + 0.055) / 1.055).powf(2.4)
    }
}

fn linear_to_srgb(c: f32) -> f32 {
    let c = c.clamp(0.0, 1.0);
    if c <= 0.003_130_8 {
        c * 12.92
    } else {
        1.055 * c.powf(1.0 / 2.4) - 0.055
    }
}

// theme generation from a seed color
const MIN_SEED_CHROMA: f64 = 24.0; // minimum chroma to clamp the seed to
const MAX_SEED_CHROMA: f64 = 55.0; // maximum chroma to clamp the seed to (so it stays usable)

/// Templates for generating a theme around a seed color.
#[derive(Clone, Copy, Debug)]
pub struct Style {
    pub name: &'static str,
    pub bg1: StyleColor,
    pub bg2: StyleColor,
    pub slow: StyleColor,
    pub fast: StyleColor, // near-white, so its chroma is absolute
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct StyleColor {
    pub hue: f64,    // degrees from the seed's hue
    pub chroma: f64, // multiple of the seed's chroma
    pub tone: f64,
    pub alpha: f32,
}

impl Style {
    /// Like the original "Windy, Blue" theme.
    pub const PLAIN: Style = Style {
        name: "Plain",
        bg1: part(0.0, 0.93, 28.0, 1.00),
        bg2: part(-10.0, 1.25, 51.0, 1.00),
        slow: part(-85.0, 1.28, 77.0, 0.30),
        fast: part(-141.0, 12.0, 95.0, 0.25),
    };

    /// Everything the same hue as the seed.
    pub const MONO: Style = Style {
        name: "Mono",
        bg1: part(0.0, 0.93, 26.0, 1.00),
        bg2: part(-8.0, 1.25, 50.0, 1.00),
        slow: part(0.0, 1.20, 78.0, 0.30),
        fast: part(0.0, 10.0, 96.0, 0.25),
    };

    /// Slow streamlines on the opposite hue.
    pub const CONTRAST: Style = Style {
        name: "Contrast",
        bg1: part(0.0, 0.95, 30.0, 1.00),
        bg2: part(-12.0, 1.20, 54.0, 1.00),
        slow: part(180.0, 1.10, 80.0, 0.32),
        fast: part(0.0, 14.0, 97.0, 0.30),
    };

    /// Dark, but not black, for OLED screens.
    pub const DARK: Style = Style {
        name: "Dark",
        bg1: part(0.0, 0.90, 2.0, 1.00),
        bg2: part(0.0, 1.00, 13.0, 1.00),
        slow: part(0.0, 1.00, 58.0, 0.22),
        fast: part(0.0, 6.0, 88.0, 0.16),
    };

    // The order of this array defines the style index shared with the Android
    // app, which generates Styles.java from it.
    pub const ALL: &'static [Style] = &[Style::PLAIN, Style::MONO, Style::CONTRAST, Style::DARK];
}

const fn part(hue: f64, chroma: f64, tone: f64, alpha: f32) -> StyleColor {
    StyleColor {
        hue,
        chroma,
        tone,
        alpha,
    }
}

/// Generates a theme from a wallpaper color.
pub fn generate(seed: [f32; 3], style: &Style) -> ThemeColors {
    let seed = hct([seed[0], seed[1], seed[2], 1.0]);
    let hue = seed.get_hue();
    let chroma = seed.get_chroma().clamp(MIN_SEED_CHROMA, MAX_SEED_CHROMA);

    let color = |part: StyleColor, chroma: f64| {
        let [r, g, b] = rgb(Hct::from(hue + part.hue, chroma, part.tone));
        [r, g, b, part.alpha]
    };
    ThemeColors {
        slow_wind_color: color(style.slow, chroma * style.slow.chroma),
        fast_wind_color: color(style.fast, style.fast.chroma), // absolute chroma
        bg_color1: color(style.bg1, chroma * style.bg1.chroma),
        bg_color2: color(style.bg2, chroma * style.bg2.chroma),
    }
}

/// `[r, g, b, a]` from `[0,1]`, discarding the alpha.
fn argb(rgba: [f32; 4]) -> Argb {
    let to8 = |c: f32| (c.clamp(0.0, 1.0) * 255.0).round() as u8;
    Argb::new(255, to8(rgba[0]), to8(rgba[1]), to8(rgba[2]))
}

fn hct(rgba: [f32; 4]) -> Hct {
    Hct::new(argb(rgba))
}

fn rgb(hct: Hct) -> [f32; 3] {
    let argb = Argb::from(hct);
    [
        f32::from(argb.red) / 255.0,
        f32::from(argb.green) / 255.0,
        f32::from(argb.blue) / 255.0,
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn theme_tints() {
        // the tints the original themes shipped with (surprisingly, they pretty
        // much matched after tweaking the ratios slightly, so they must have
        // done something like this to create the official themes)
        for (theme, tint) in [
            (Theme::BLUE, 0x044866),
            (Theme::BLUSH, 0x4078C8),
            (Theme::SUNSET_WHIRLED, 0xE58186),
            (Theme::TURQUOISE_WHIRLED, 0x0093B9),
            (Theme::SKY_BLUE_WHIRLED, 0x75AAFA),
        ] {
            assert_eq!(hex(theme.wallpaper_color()), tint, "{}", theme.name);
        }
    }

    #[test]
    fn area_percent() {
        for theme in Theme::ALL {
            let area = theme.colors.area();
            let total: f32 = area.iter().sum();
            assert!((total - 1.0).abs() < 1e-4, "{}: {area:?}", theme.name);
            assert!(area.iter().all(|a| *a >= 0.0), "{}: {area:?}", theme.name);
        }
    }

    #[test]
    fn generate_round_trip() {
        for seed in [
            0x4285F4, 0x6750A4, 0xB3261E, 0x386A20, 0xB58392, 0x085173, 0x808080,
        ] {
            for style in Style::ALL {
                let want = hct([unhex(seed)[0], unhex(seed)[1], unhex(seed)[2], 1.0]);
                let [r, g, b] = generate(unhex(seed), style).wallpaper_color();
                let got = hct([r, g, b, 1.0]);
                let error = (want.get_hue() - got.get_hue()).abs();
                assert!(
                    error.min(360.0 - error) < 2.0,
                    "{seed:06X} {want:?} -> {got:?} ({})",
                    style.name
                );
            }
        }
    }

    #[test]
    fn mix_endpoints() {
        // themes must be identical while not transitioning
        let a = Theme::BLUE.colors;
        let b = Theme::MATRIX.colors;
        assert_eq!(a.mix(&b, 0.0), a);
        assert_eq!(a.mix(&b, 1.0), b);
        assert_eq!(a.mix(&b, -0.5), a);
        assert_eq!(a.mix(&b, 1.5), b);
        assert_eq!(a.mix(&b, f32::NAN), a);
    }

    #[test]
    fn mix_symmetry_and_alpha() {
        let a = [0.2, 0.6, 0.9, 0.25];
        let b = [0.8, 0.1, 0.3, 0.75];
        let ab = mix_oklab(a, b, 0.3);
        let ba = mix_oklab(b, a, 0.7);
        for i in 0..4 {
            assert!(
                (ab[i] - ba[i]).abs() < 1e-5,
                "channel {i}: {} vs {}",
                ab[i],
                ba[i]
            );
        }
        assert!((mix_oklab(a, b, 0.5)[3] - 0.5).abs() < 1e-6);
    }

    fn hex(rgb: [f32; 3]) -> u32 {
        let c = |x: f32| (x.clamp(0.0, 1.0) * 255.0).round() as u32;
        (c(rgb[0]) << 16) | (c(rgb[1]) << 8) | c(rgb[2])
    }

    fn unhex(hex: u32) -> [f32; 3] {
        [
            ((hex >> 16) & 0xff) as f32 / 255.0,
            ((hex >> 8) & 0xff) as f32 / 255.0,
            (hex & 0xff) as f32 / 255.0,
        ]
    }
}
