#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Capture IOSurface metadata on refusals, without guessing the guest's pitch."""
from pathlib import Path
p = Path("work/src/reims-vgpu/crates/reims-vgpu-vulkan/src/rt_platform/buffer.rs")
s = p.read_text()
old = """            Ok(self.texture(sel, descriptor, plane.offset, plane.bytes_per_row))
        });"""
new = """            let made = self.texture(sel, descriptor, plane.offset, plane.bytes_per_row);
            if made.is_none() {
                static REPORTS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
                if REPORTS.fetch_add(1, std::sync::atomic::Ordering::Relaxed) < 64 {
                    eprintln!("compat722: IOSurface refused format={} plane={:?}",
                        descriptor.desc().pixel_format, plane);
                }
            }
            Ok(made)
        });"""
assert s.count(old) == 1, "unexpected IOSurface source"
p.write_text(s.replace(old, new))
print("IOSurface plane diagnostics enabled; original memory bounds preserved.")
