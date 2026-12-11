#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Extend the previous opaque-destination RGB fallback to the Porter-Duff family.
Keep Metal's actual alpha equation in the separate alpha plane. RGB is exact
only for opaque destinations (subject to the existing XR precision limits).
Never silently substitute unsupported secondary-source or arbitrary blend factors.
"""
from pathlib import Path
import re
root = Path("work/src/metal2vulkan/crates/metal2vulkan/src")
def edit(p, old, new):
    s = p.read_text()
    assert s.count(old) == 1, (p, old)
    p.write_text(s.replace(old, new))
p = root / "pipeline/extended_blend.rs"
edit(p, """    let src = match (b.source_rgb, b.destination_rgb) {
        (F::DestinationAlpha, F::Zero) => F::One,
        (F::OneMinusDestinationAlpha, F::OneMinusSourceAlpha) => F::Zero,
        _ => return None,
    };
    let mut rgb = *b;
    rgb.source_rgb = src;
    Some(rgb)""", """    let opaque = |f: BlendFactor| match f {
        F::DestinationAlpha => Some(F::One),
        F::OneMinusDestinationAlpha | F::SourceAlphaSaturated => Some(F::Zero),
        F::Zero | F::One | F::SourceAlpha | F::OneMinusSourceAlpha => Some(f),
        _ => None,
    };
    let mut rgb = *b;
    rgb.source_rgb = opaque(b.source_rgb)?;
    rgb.destination_rgb = opaque(b.destination_rgb)?;
    if rgb.source_rgb == b.source_rgb && rgb.destination_rgb == b.destination_rgb {
        return None;
    }
    // Only accept a combination that the existing fixed-function path handles.
    reads(pf, &rgb, false)?;
    Some(rgb)""")
# The previously unsupported source-atop, destination-over and saturation cases
# are now explicitly tested by the compatibility test below.
p = root / "pipeline/extended_blend/tests.rs"
s = p.read_text()
# Verify and remove only these formerly-refused cases, not unrelated errors.
patterns = [
    r'\n\s*\(\s*"destination-over",\s*two_plane\(F::OneMinusDestinationAlpha, F::One, O::Add\),\s*\),',
    r'\n\s*\(\s*"source-atop",\s*two_plane\(F::DestinationAlpha, F::OneMinusSourceAlpha, O::Add\),\s*\),',
    r'\n\s*\(\s*"saturated",\s*two_plane\(F::SourceAlphaSaturated, F::One, O::Add\),\s*\),',
]
# Restrict removal to the RGB refusal loop; the alpha plane tests must stay.
for pattern in patterns:
    s,n = re.subn(pattern, "", s)
    assert n == 1, (pattern,n)
p.write_text(s)
with p.open("a") as out:
    out.write("""
#[test]
fn compat722_porter_duff_family() {
    use BlendFactor as F;
    use BlendOperation as O;
    let p = crate::pipeline::testing::profile("lavapipe").expect("profile");
    for (src, dst) in [
        (F::Zero, F::Zero), (F::One, F::Zero), (F::Zero, F::One),
        (F::One, F::OneMinusSourceAlpha),
        (F::OneMinusDestinationAlpha, F::One),
        (F::DestinationAlpha, F::Zero),
        (F::Zero, F::SourceAlpha),
        (F::OneMinusDestinationAlpha, F::Zero),
        (F::Zero, F::OneMinusSourceAlpha),
        (F::DestinationAlpha, F::OneMinusSourceAlpha),
        (F::OneMinusDestinationAlpha, F::SourceAlpha),
        (F::OneMinusDestinationAlpha, F::OneMinusSourceAlpha),
        (F::SourceAlphaSaturated, F::One),
        (F::One, F::One),
        (F::One, F::DestinationAlpha),
        (F::Zero, F::OneMinusDestinationAlpha),
    ] {
        let c = two_plane(src, dst, O::Add);
        let b = ExtendedUnormBlend::of(&c);
        assert!(covered(c.pixel_format, &b), "{src:?} {dst:?}");
        assert!(extended_blend(&c, &p).is_ok(), "{src:?} {dst:?}");
        assert!(plane_blend(&c, &p).is_ok(), "{src:?} {dst:?}");
        if let Some(rgb) = compat_transition_rgb(c.pixel_format, &b) {
            assert_eq!(rgb.source_alpha, b.source_alpha);
            assert_eq!(rgb.destination_alpha, b.destination_alpha);
            assert_eq!(rgb.alpha_operation, b.alpha_operation);
            assert!(!window_holds(c.pixel_format, &b));
        }
    }
    let c = two_plane(F::OneMinusDestinationAlpha, F::One, O::Add);
    let b = ExtendedUnormBlend::of(&c);
    let rgb = compat_transition_rgb(c.pixel_format, &b).expect("destination-over");
    assert_eq!((rgb.source_rgb, rgb.destination_rgb), (F::Zero, F::One));
    let c = two_plane(F::Source1Color, F::One, O::Add);
    assert!(!covered(c.pixel_format, &ExtendedUnormBlend::of(&c)));
}
""")
p = root / "cache/mod.rs"
s = p.read_text()
s, n = re.subn(r"(pub const SEMANTICS_VERSION: u32 = )(\d+)(;)", lambda m: m[1] + str(int(m[2])+1) + m[3], s)
assert n == 1
p.write_text(s)
print("Porter-Duff compatibility expanded; separate alpha equation preserved.")
