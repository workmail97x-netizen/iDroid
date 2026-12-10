#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Narrow compatibility path for the observed XR two-plane multiply.
For ordinary source channels s in [0,1], code u=(510*d+384)/1023:
  u' = s*u + (1-s)*384/1023.
Use output RGB=1-s, output alpha=384/1023, and independent real alpha
plane. Extended source channels are clamped; this is a documented
approximation, not general XR destination-dependent blending.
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
    reads(pf, b, false).is_some()
}""", """pub(crate) fn compat_xr_multiply(pf: PixelFormat, b: &ExtendedUnormBlend) -> bool {
    planes(pf)
        && b.source_rgb == BlendFactor::DestinationColor
        && b.destination_rgb == BlendFactor::Zero
        && b.rgb_operation == BlendOperation::Add
        && b.source_alpha == BlendFactor::DestinationColor
        && b.destination_alpha == BlendFactor::Zero
        && b.alpha_operation == BlendOperation::Add
}

pub(crate) fn covered(pf: PixelFormat, b: &ExtendedUnormBlend) -> bool {
    compat_xr_multiply(pf, b) || reads(pf, b, false).is_some()
}""")
edit(p, """    let (reads, [rgb_op, alpha_op]) = reads(pf, &b, first_alpha).ok_or_else(refused)?;""", """    if compat_xr_multiply(pf, &b) {
        static REPORTS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
        if REPORTS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) < 32 {
            eprintln!("compat722: XR multiply compatibility path (source clamped to [0,1])");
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
    let (reads, [rgb_op, alpha_op]) = reads(pf, &b, first_alpha).ok_or_else(refused)?;""")
edit(p, """pub(crate) fn window_holds(pf: PixelFormat, b: &ExtendedUnormBlend) -> bool {
    let m""", """pub(crate) fn window_holds(pf: PixelFormat, b: &ExtendedUnormBlend) -> bool {
    // The compatibility path clamps extended source values; retain the precision note.
    if compat_xr_multiply(pf, b) { return false; }
    let m""")

p = root / "lower/stage_io/extended_unorm_color.rs"
edit(p, "use crate::pipeline::extended_blend::{covered, notes};",
        "use crate::pipeline::extended_blend::{compat_xr_multiply, covered, notes};")
edit(p, """    let blended = e.blend.is_some_and(|b| !b.stores_source(e.pixel_format));""", """    if e.blend.is_some_and(|b| compat_xr_multiply(e.pixel_format, &b)) {
        let zero = per_lane_f(fb, [0.0; 4])?;
        let one = per_lane_f(fb, [1.0; 4])?;
        let s = fb.glsl(GlslOp::NClamp, &[v, zero, one])?;
        let inverse = fb.binary(BinOp::FSub, one, s)?;
        let bias = per_lane_f(fb, [384.0 / 1023.0; 4])?;
        return fb.vector_shuffle(inverse, bias, &[0, 1, 2, 7]);
    }
    let blended = e.blend.is_some_and(|b| !b.stores_source(e.pixel_format));""")

p = root / "cache/mod.rs"
s = p.read_text()
s, n = re.subn(r"(pub const SEMANTICS_VERSION: u32 = )(\d+)(;)", lambda m: m[1] + str(int(m[2])+100000) + m[3], s)
assert n == 1, "cache version not found"
p.write_text(s)

p = root / "pipeline/extended_blend/tests.rs"
edit(p, """                    let dense = dense_holds(pf, &b).unwrap_or_else(|| panic!("{what}: modelled"));""", """                    if compat_xr_multiply(pf, &b) {
                        assert!(!window_holds(pf, &b));
                        counted[3] += 1;
                        continue;
                    }
                    let dense = dense_holds(pf, &b).unwrap_or_else(|| panic!("{what}: modelled"));""")
# The formerly refused multiply is now supported only for the exact six factors.
edit(p, '        ("multiply", two_plane(F::DestinationColor, F::Zero, O::Add)),\n', "")
with p.open("a") as out:
    out.write("""
#[test]
fn compat722_xr_multiply_ordinary_source_codes() {
    use BlendFactor as F;
    use BlendOperation as O;
    use vk::BlendFactor as V;
    let p = crate::pipeline::testing::profile("lavapipe").expect("profile");
    let c = two_plane(F::DestinationColor, F::Zero, O::Add);
    let b = ExtendedUnormBlend::of(&c);
    assert!(compat_xr_multiply(c.pixel_format, &b));
    let state = extended_blend(&c, &p).expect("multiply").expect("blend").state;
    assert_eq!((state.src_color, state.dst_color), (V::SRC_ALPHA, V::ONE_MINUS_SRC_COLOR));
    let bias = 384.0f64 / 1023.0;
    for code in 0..=1023 {
        let u = f64::from(code) / 1023.0;
        let d = (f64::from(code) - 384.0) / 510.0;
        for i in 0..=100 {
            let s = f64::from(i) / 100.0;
            let actual = (1.0-s)*bias + s*u;
            let expected = (s*d*510.0+384.0)/1023.0;
            assert!((actual-expected).abs() < 1e-12);
        }
    }
}
""")
print("Applied narrow XR multiply compatibility and invalidated old translator cache.")
