// SPDX-FileCopyrightText: 2026 Patrick Gaskin
// SPDX-License-Identifier: AGPL-3.0-or-later

//! Perceptual color blending, for fading between two themes (e.g., day and
//! night).

use std::f32::consts::{PI, TAU};

use crate::ThemeColors;

/// Color space used for interpolating between two themes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum BlendSpace {
    /// Cartesian OKLab interpolation: uniform perceptual lightness without
    /// hue drift or muddy midpoints.
    #[default]
    Oklab,
    /// Polar OKLCH interpolation (shortest hue arc): preserves chroma through
    /// the midpoint for more vibrant transitions between different hues.
    Oklch,
}

/// Blends two `[r, g, b, a]` colors (sRGB-encoded, each in `[0, 1]`) in the
/// requested perceptual color space. `t` is clamped to `[0, 1]`, where 0 is
/// `a` and 1 is `b`. Alpha is blended linearly.
pub fn mix_rgba_in(a: [f32; 4], b: [f32; 4], t: f32, space: BlendSpace) -> [f32; 4] {
    let t = if t.is_finite() {
        t.clamp(0.0, 1.0)
    } else {
        0.0
    };
    if t == 0.0 {
        return a;
    }
    if t == 1.0 {
        return b;
    }
    let (la, lb) = (to_oklab(a), to_oklab(b));
    let lab = match space {
        BlendSpace::Oklab => [
            la[0] + (lb[0] - la[0]) * t,
            la[1] + (lb[1] - la[1]) * t,
            la[2] + (lb[2] - la[2]) * t,
        ],
        BlendSpace::Oklch => {
            let l = la[0] + (lb[0] - la[0]) * t;
            let ca = (la[1] * la[1] + la[2] * la[2]).sqrt();
            let cb = (lb[1] * lb[1] + lb[2] * lb[2]).sqrt();
            let c = ca + (cb - ca) * t;
            let h = match (ca < 1e-4, cb < 1e-4) {
                (true, true) => 0.0,
                (true, false) => lb[2].atan2(lb[1]),
                (false, true) => la[2].atan2(la[1]),
                (false, false) => {
                    let ha = la[2].atan2(la[1]);
                    let hb = lb[2].atan2(lb[1]);
                    let mut dh = hb - ha;
                    if dh > PI {
                        dh -= TAU;
                    } else if dh < -PI {
                        dh += TAU;
                    }
                    ha + dh * t
                }
            };
            [l, c * h.cos(), c * h.sin()]
        }
    };
    let [r, g, b_] = from_oklab(lab);
    [r, g, b_, a[3] + (b[3] - a[3]) * t]
}

/// Blends two `[r, g, b, a]` colors in OKLab.
pub fn mix_rgba(a: [f32; 4], b: [f32; 4], t: f32) -> [f32; 4] {
    mix_rgba_in(a, b, t, BlendSpace::Oklab)
}

/// Blends two themes' colors in the requested color space.
pub fn mix_colors_in(a: &ThemeColors, b: &ThemeColors, t: f32, space: BlendSpace) -> ThemeColors {
    ThemeColors {
        slow_wind_color: mix_rgba_in(a.slow_wind_color, b.slow_wind_color, t, space),
        fast_wind_color: mix_rgba_in(a.fast_wind_color, b.fast_wind_color, t, space),
        bg_color1: mix_rgba_in(a.bg_color1, b.bg_color1, t, space),
        bg_color2: mix_rgba_in(a.bg_color2, b.bg_color2, t, space),
    }
}

/// Blends two themes' colors in OKLab.
pub fn mix_colors(a: &ThemeColors, b: &ThemeColors, t: f32) -> ThemeColors {
    mix_colors_in(a, b, t, BlendSpace::Oklab)
}

fn srgb_to_linear(c: f32) -> f32 {
    if c <= 0.04045 {
        c / 12.92
    } else {
        ((c + 0.055) / 1.055).powf(2.4)
    }
}

fn linear_to_srgb(c: f32) -> f32 {
    let c = c.clamp(0.0, 1.0);
    if c <= 0.0031308 {
        c * 12.92
    } else {
        1.055 * c.powf(1.0 / 2.4) - 0.055
    }
}

fn to_oklab(rgba: [f32; 4]) -> [f32; 3] {
    let [r, g, b] = [
        srgb_to_linear(rgba[0]),
        srgb_to_linear(rgba[1]),
        srgb_to_linear(rgba[2]),
    ];
    let l = (0.412_221_47 * r + 0.536_332_55 * g + 0.051_445_995 * b).cbrt();
    let m = (0.211_903_5 * r + 0.680_699_5 * g + 0.107_396_96 * b).cbrt();
    let s = (0.088_302_46 * r + 0.281_718_85 * g + 0.629_978_7 * b).cbrt();
    [
        0.210_454_26 * l + 0.793_617_8 * m - 0.004_072_047 * s,
        1.977_998_5 * l - 2.428_592_2 * m + 0.450_593_7 * s,
        0.025_904_037 * l + 0.782_771_77 * m - 0.808_675_77 * s,
    ]
}

fn from_oklab(lab: [f32; 3]) -> [f32; 3] {
    let l = lab[0] + 0.396_337_78 * lab[1] + 0.215_803_76 * lab[2];
    let m = lab[0] - 0.105_561_346 * lab[1] - 0.063_854_17 * lab[2];
    let s = lab[0] - 0.089_484_18 * lab[1] - 1.291_485_5 * lab[2];
    let (l, m, s) = (l * l * l, m * m * m, s * s * s);
    [
        linear_to_srgb(4.076_741_7 * l - 3.307_711_6 * m + 0.230_969_94 * s),
        linear_to_srgb(-1.268_438 * l + 2.609_757_4 * m - 0.341_319_4 * s),
        linear_to_srgb(-0.004_196_086_3 * l - 0.703_418_6 * m + 1.707_614_7 * s),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    fn close(a: [f32; 4], b: [f32; 4], eps: f32) -> bool {
        a.iter().zip(b.iter()).all(|(x, y)| (x - y).abs() <= eps)
    }

    #[test]
    fn endpoints_are_exact() {
        let a = [0.1, 0.4, 0.9, 1.0];
        let b = [0.9, 0.2, 0.1, 0.5];
        for space in [BlendSpace::Oklab, BlendSpace::Oklch] {
            assert_eq!(mix_rgba_in(a, b, 0.0, space), a);
            assert_eq!(mix_rgba_in(a, b, 1.0, space), b);
            assert_eq!(mix_rgba_in(a, b, -3.0, space), a);
            assert_eq!(mix_rgba_in(a, b, 7.0, space), b);
            assert_eq!(mix_rgba_in(a, b, f32::NAN, space), a);
        }
    }

    #[test]
    fn oklab_round_trip() {
        for c in [
            [0.0, 0.0, 0.0, 1.0],
            [1.0, 1.0, 1.0, 1.0],
            [0.2, 0.5, 0.8, 1.0],
            [0.9, 0.1, 0.3, 1.0],
        ] {
            let [r, g, b] = from_oklab(to_oklab(c));
            assert!(close([r, g, b, 1.0], c, 1e-3), "{c:?} -> {r} {g} {b}");
        }
    }

    #[test]
    fn identical_colors_stay_put() {
        let c = [0.3, 0.6, 0.2, 0.8];
        for space in [BlendSpace::Oklab, BlendSpace::Oklch] {
            assert!(close(mix_rgba_in(c, c, 0.37, space), c, 1e-3));
        }
    }

    #[test]
    fn midpoint_is_between_in_lightness() {
        let black = [0.0, 0.0, 0.0, 1.0];
        let white = [1.0, 1.0, 1.0, 1.0];
        for space in [BlendSpace::Oklab, BlendSpace::Oklch] {
            let mid = mix_rgba_in(black, white, 0.5, space);
            // OKLab L=0.5 is linear-light 0.125, i.e., sRGB ~0.389
            assert!((mid[0] - 0.389).abs() < 0.005, "{space:?}: {mid:?}");
            assert!(close([mid[0], mid[0], mid[0], 1.0], mid, 1e-3));
        }
    }

    #[test]
    fn oklch_preserves_chroma_better_than_oklab() {
        let warm = [0.95, 0.55, 0.15, 1.0];
        let cool = [0.15, 0.45, 0.95, 1.0];
        let lab_mid = to_oklab(mix_rgba_in(warm, cool, 0.5, BlendSpace::Oklab));
        let lch_mid = to_oklab(mix_rgba_in(warm, cool, 0.5, BlendSpace::Oklch));
        let c_lab = (lab_mid[1] * lab_mid[1] + lab_mid[2] * lab_mid[2]).sqrt();
        let c_lch = (lch_mid[1] * lch_mid[1] + lch_mid[2] * lch_mid[2]).sqrt();
        assert!(
            c_lch > c_lab,
            "expected oklch chroma {c_lch} > oklab {c_lab}"
        );
    }

    #[test]
    fn alpha_is_linear() {
        let a = [0.5, 0.5, 0.5, 0.0];
        let b = [0.5, 0.5, 0.5, 1.0];
        assert!((mix_rgba(a, b, 0.25)[3] - 0.25).abs() < 1e-6);
    }
}
