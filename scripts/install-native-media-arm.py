#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Install the opt-in Android video backend into the pinned reims host.
Does not modify guest binaries or the stable APK release workflow.
"""
from pathlib import Path
import shutil
import sys
root = Path(__file__).resolve().parents[1]
src = Path(sys.argv[1]) if len(sys.argv) > 1 else root / "work/src/reims-vgpu"
graphics = src / "crates/reims-vgpu/src/graphics.rs"
choice = src / "crates/reims-vgpu/src/graphics/video_choice.rs"
def replace_once(path, old, new):
    s = path.read_text()
    assert s.count(old) == 1, (path, old)
    path.write_text(s.replace(old,new))
replace_once(graphics, "mod video_choice;", '#[cfg(target_os = "android")]\nmod android_avc;\nmod video_choice;')
replace_once(choice, "    let _ = (device, runtime);\n    None", '''    #[cfg(target_os = "android")]
    if let Some(video) = super::android_avc::open::<reims_vgpu_vulkan::RtPlatform>() {
        return Some(video);
    }
    let _ = (device, runtime);
    None''')
shutil.copyfile(root/"gpu/media/android_avc.rs", choice.parent/"android_avc.rs")
print("Android AVC host arm installed; disabled unless IDROID_ENABLE_BASELINE_VT=1")
