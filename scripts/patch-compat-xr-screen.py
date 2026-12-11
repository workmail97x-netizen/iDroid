#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Support XR screen and modulation on the packed RGB plane.
For s in [0,1], u=(510*d+384)/1023:
 screen: u'=s*(894/1023)+(1-s)*u
 dest-out by color: u'=s*(384/1023)+(1-s)*u
 modulate: u'=(1-s)*(384/1023)+s*u
 Emit RGB t=s or 1-s and alpha k, use SRC_ALPHA and ONE_MINUS_SRC_COLOR.
 Alpha plane keeps its native independent equation. Extended RGB sources
 are clamped, so the precision warning remains.
"""
from pathlib import Path
import re
root = Path("work/src/metal2vulkan/crates/metal2vulkan/src")
def edit(p, old, new):
    s = p.read_text()
    assert s.count(old) == 1, (p, old)
    p.write_text(s.replace(old, new))

p = root / "pipeline/extended_blend.rs"
edit(p, """pub(crate) fn covered(pf: PixelFormat, b: &ExtendedUnormBlend) -> bool {
    let rgb = compat_transition_rgb(pf, b);
    compat_xr_multiply(pf, b) || reads(pf, rgb.as_ref().unwrap_or(b), false).is_some()
}""", """/// (invert source channel, constant output alpha) for RGB screen/modulation.
pub(crate) fn compat_xr_screen(pf: PixelFormat, b: &ExtendedUnormBlend) -> Option<(bool, f32)> {
    use BlendFactor as F;
    if !planes(pf) || b.rgb_operation != BlendOperation::Add {
        return None;
    }
    match (b.source_rgb, b.destination_rgb) {
        (F::One, F::OneMinusSourceColor) => Some((false, 894.0 / 1023.0)),
        (F::Zero, F::OneMinusSourceColor) => Some((false, 384.0 / 1023.0)),
        (F::Zero, F::SourceColor) => Some((true, 384.0 / 1023.0)),
        _ => None,
    }
}

pub(crate) fn covered(pf: PixelFormat, b: &ExtendedUnormBlend) -> bool {
    let rgb = compat_transition_rgb(pf, b);
    compat_xr_multiply(pf, b) || compat_xr_screen(pf, b).is_some()
        || reads(pf, rgb.as_ref().unwrap_or(b), false).is_some()
}""")
edit(p, """    let rgb = compat_transition_rgb(pf, &b);
    if rgb.is_some() {""", """    if compat_xr_screen(pf, &b).is_some() {
        static REPORTS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
        if REPORTS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) < 64 {
            eprintln!("compat722: XR screen/modulation path; RGB source clamped; native alpha retained; equation={:?}", b);
        }
        return Ok(Some(ExtendedBlend {
            state: BlendState {
                src_color: V::SRC_ALPHA,
                dst_color: V::ONE_MINUS_SRC_COLOR,
                color_op: vk::BlendOp::ADD,
                src_alpha: V::ZERO,
                dst_alpha: V::ZERO,
                alpha_op: vk::BlendOp::ADD,
            },
            lanes: None,
        }));
    }
    let rgb = compat_transition_rgb(pf, &b);
    if rgb.is_some() {""")
edit(p, """    if compat_xr_multiply(pf, b) || compat_transition_rgb(pf, b).is_some() { return false; }""",
"""    if compat_xr_multiply(pf, b) || compat_transition_rgb(pf, b).is_some()
        || compat_xr_screen(pf, b).is_some() { return false; }""")

p = root / "lower/stage_io/extended_unorm_color.rs"
edit(p, "use crate::pipeline::extended_blend::{compat_transition_rgb, compat_xr_multiply, covered, notes};",
        "use crate::pipeline::extended_blend::{compat_transition_rgb, compat_xr_multiply, compat_xr_screen, covered, notes};")
edit(p, """    if e.blend.is_some_and(|b| compat_xr_multiply(e.pixel_format, &b)) {""", """    if let Some((invert, weight)) = e.blend.and_then(|b| compat_xr_screen(e.pixel_format, &b)) {
        let zero = per_lane_f(fb, [0.0; 4])?;
        let one = per_lane_f(fb, [1.0; 4])?;
        let s = fb.glsl(GlslOp::NClamp, &[v, zero, one])?;
        let t = if invert { fb.binary(BinOp::FSub, one, s)? } else { s };
        let weight = per_lane_f(fb, [weight; 4])?;
        return fb.vector_shuffle(t, weight, &[0, 1, 2, 7]);
    }
    if e.blend.is_some_and(|b| compat_xr_multiply(e.pixel_format, &b)) {""")

p = root / "cache/mod.rs"
s = p.read_text()
s, n = re.subn(r"(pub const SEMANTICS_VERSION: u32 = )(\d+)(;)", lambda m: m[1] + str(int(m[2])+1) + m[3], s)
assert n == 1, "cache version not found"
p.write_text(s)

p = root / "pipeline/extended_blend/tests.rs"
edit(p, """                    if compat_xr_multiply(pf, &b) || compat_transition_rgb(pf, &b).is_some() {""",
"""                    if compat_xr_multiply(pf, &b) || compat_transition_rgb(pf, &b).is_some()
                        || compat_xr_screen(pf, &b).is_some() {""")
edit(p, '        ("modulate", two_plane(F::Zero, F::SourceColor, O::Add)),\n', "")
with p.open("a") as out:
    out.write("""
#[test]
fn compat722_xr_screen_and_modulation_codes() {
    use BlendFactor as F;
    use BlendOperation as O;
    use vk::BlendFactor as V;
    let p = crate::pipeline::testing::profile("lavapipe").expect("profile");
    for (src, dst, src_enabled, complement) in [
        (F::One, F::OneMinusSourceColor, true, true),
        (F::Zero, F::OneMinusSourceColor, false, true),
        (F::Zero, F::SourceColor, false, false),
    ] {
        let c = two_plane(src, dst, O::Add);
        let b = ExtendedUnormBlend::of(&c);
        let (invert, weight) = compat_xr_screen(c.pixel_format, &b).expect("screen/modulate");
        let state = extended_blend(&c, &p).expect("link").expect("blend").state;
        assert_eq!((state.src_color, state.dst_color), (V::SRC_ALPHA, V::ONE_MINUS_SRC_COLOR));
        let alpha = plane_blend(&c, &p).expect("native alpha").expect("blend");
        assert_eq!(alpha.dst_color, if complement { V::ONE_MINUS_SRC_COLOR } else { V::SRC_COLOR });
        assert_eq!(alpha.src_color, if src_enabled { V::ONE } else { V::ZERO });
        assert!(!window_holds(c.pixel_format, &b));
        assert!(compat_xr_screen(PixelFormat::BGR10XR, &b).is_none());
        for code in 0..=1023 {
            let u = f64::from(code) / 1023.0;
            let d = (f64::from(code)-384.0) / 510.0;
            for i in 0..=100 {
                let s = f64::from(i)/100.0;
                let t = if invert { 1.0-s } else { s };
                let actual = t*f64::from(weight) + (1.0-t)*u;
                let v = (if src_enabled { s } else { 0.0 }) + (if complement { 1.0-s } else { s })*d;
                let expected = (v*510.0+384.0)/1023.0;
                assert!((actual-expected).abs() < 1e-7);
            }
        }
    }
}
""")
print("XR screen/modulation compatibility applied; native alpha retained.")
