#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Report the exact unsupported Metal blend equation; do not replace it with a wrong one."""
from pathlib import Path

root = Path("work/src/metal2vulkan/crates/metal2vulkan/src")
p = root / "pipeline/extended_blend.rs"
s = p.read_text()
old = """    let refused = || match planes(pf) {
        true => Error::from(Unsupported::format_use(FormatCause::TwoPlaneBlend)),
        false => Error::from(Unsupported::not_implemented(Feature::Format)),
    };"""
new = """    let refused = || match planes(pf) {
        true => {
            static REPORTS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
            if REPORTS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) < 64 {
                eprintln!("compat722: TwoPlaneBlend link refusal descriptor={:?}", a);
            }
            Error::from(Unsupported::format_use(FormatCause::TwoPlaneBlend))
        }
        false => Error::from(Unsupported::not_implemented(Feature::Format)),
    };"""
assert s.count(old) == 1, "unexpected extended_blend source"
p.write_text(s.replace(old, new))

p = root / "lower/stage_io/extended_unorm_color.rs"
s = p.read_text()
old = """        if !covered(e.pixel_format, &b) {
            return Err(match e.plane {"""
new = """        if !covered(e.pixel_format, &b) {
            if e.plane.is_some() {
                static REPORTS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
                if REPORTS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) < 64 {
                    eprintln!("compat722: TwoPlaneBlend shader refusal color={} format={:?} equation={:?}",
                        color, e.pixel_format, b);
                }
            }
            return Err(match e.plane {"""
assert s.count(old) == 1, "unexpected extended_unorm_color source"
p.write_text(s.replace(old, new))
print("TwoPlaneBlend diagnostics applied; strict blend refusals preserved.")
