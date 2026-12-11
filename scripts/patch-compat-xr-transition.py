#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Emergency compatibility for two-plane Core Animation transitions.
The packed RGB plane has no destination alpha. Approximate it as opaque
for the observed unsupported RGB factors only. The separate R8 alpha
plane retains the original Metal blend equation, not the approximation.
This is not a general or exact implementation of destination-alpha blend.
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
    compat_xr_multiply(pf, b) || reads(pf, b, false).is_some()
}""", """// Keep the exact alpha plane equation; approximate only RGB where the
// destination alpha cannot be read from this format's packed color plane.
pub(crate) fn compat_transition_rgb(pf: PixelFormat, b: &ExtendedUnormBlend) -> Option<ExtendedUnormBlend> {
    use BlendFactor as F;
    if !planes(pf) || b.rgb_operation != BlendOperation::Add {
        return None;
    }
    let src = match (b.source_rgb, b.destination_rgb) {
        (F::DestinationAlpha, F::Zero) => F::One,
        (F::OneMinusDestinationAlpha, F::OneMinusSourceAlpha) => F::Zero,
        _ => return None,
    };
    let mut rgb = *b;
    rgb.source_rgb = src;
    Some(rgb)
}

pub(crate) fn covered(pf: PixelFormat, b: &ExtendedUnormBlend) -> bool {
    let rgb = compat_transition_rgb(pf, b);
    compat_xr_multiply(pf, b) || reads(pf, rgb.as_ref().unwrap_or(b), false).is_some()
}""")
edit(p, """    let (reads, [rgb_op, alpha_op]) = reads(pf, &b, first_alpha).ok_or_else(refused)?;""", """    let rgb = compat_transition_rgb(pf, &b);
    if rgb.is_some() {
        static TRANSITIONS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
        if TRANSITIONS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) < 64 {
            eprintln!("compat722: XR transition approximate RGB destination alpha=1; native alpha retained; equation={:?}", b);
        }
    }
    let (reads, [rgb_op, alpha_op]) = reads(pf, rgb.as_ref().unwrap_or(&b), first_alpha).ok_or_else(refused)?;""")
edit(p, """    if compat_xr_multiply(pf, b) { return false; }""", """    if compat_xr_multiply(pf, b) || compat_transition_rgb(pf, b).is_some() { return false; }""")
p = root / "lower/stage_io/extended_unorm_color.rs"
edit(p, "use crate::pipeline::extended_blend::{compat_xr_multiply, covered, notes};",
        "use crate::pipeline::extended_blend::{compat_transition_rgb, compat_xr_multiply, covered, notes};")
edit(p, """        Some(b) if blended => {
            let color = corrected(
                fb,
                b.source_rgb,
                b.destination_rgb,
                b.rgb_operation,""", """        Some(b) if blended => {
            let rgb = compat_transition_rgb(e.pixel_format, &b).unwrap_or(b);
            let color = corrected(
                fb,
                rgb.source_rgb,
                rgb.destination_rgb,
                rgb.rgb_operation,""")
p = root / "cache/mod.rs"
s = p.read_text()
s, n = re.subn(r"(pub const SEMANTICS_VERSION: u32 = )(\d+)(;)", lambda m: m[1] + str(int(m[2])+1) + m[3], s)
assert n == 1, "cache version not found"
p.write_text(s)
p = root / "pipeline/extended_blend/tests.rs"
edit(p, """                    if compat_xr_multiply(pf, &b) {""", """                    if compat_xr_multiply(pf, &b) || compat_transition_rgb(pf, &b).is_some() {""")
with p.open("a") as out:
    out.write("""
#[test]
fn compat722_transition_rgb_keeps_native_alpha() {
    use BlendFactor as F;
    use BlendOperation as O;
    use vk::BlendFactor as V;
    let p = crate::pipeline::testing::profile("lavapipe").expect("profile");
    for (src, dst, expected_rgb, expected_alpha) in [
        (F::DestinationAlpha, F::Zero, F::One, V::DST_COLOR),
        (F::OneMinusDestinationAlpha, F::OneMinusSourceAlpha, F::Zero, V::ONE_MINUS_DST_COLOR),
    ] {
        let c = two_plane(src, dst, O::Add);
        let b = ExtendedUnormBlend::of(&c);
        let rgb = compat_transition_rgb(c.pixel_format, &b).expect("observed transition");
        assert_eq!(rgb.source_rgb, expected_rgb);
        assert_eq!(rgb.source_alpha, b.source_alpha);
        assert_eq!(rgb.destination_alpha, b.destination_alpha);
        assert!(covered(c.pixel_format, &b));
        assert!(!window_holds(c.pixel_format, &b));
        assert!(extended_blend(&c, &p).expect("link").is_some());
        assert_eq!(plane_blend(&c, &p).expect("native alpha").expect("blend").src_color, expected_alpha);
        assert!(compat_transition_rgb(PixelFormat::BGR10XR, &b).is_none());
    }
}
""")
print("XR transition compatibility applied (approximate RGB, unchanged native alpha).")
