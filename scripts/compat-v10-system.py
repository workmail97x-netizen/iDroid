#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Apply after V0.8 backports. Preserve existing firmware and the V0.9 renderer."""
from pathlib import Path
def edit(path, old, new):
    p = Path(path)
    s = p.read_text()
    assert s.count(old) == 1, (path, old, s.count(old))
    p.write_text(s.replace(old,new))
# Adapt upstream 837c33ed's eager chronod fix to our earlier job-cache layout.
# A distinct stamp makes already installed roots re-prune exactly once.
p = Path("tools/fwprep/launchd.go")
s = p.read_text()
import re
s,n = re.subn(r'const launchdPruneVersion = "[^"]+"', r'const launchdPruneVersion = "compat722-v10-chronod\n"', s)
# re.sub replacement interprets backslash; ensure the Go literal contains an escape.
s = s.replace('const launchdPruneVersion = "compat722-v10-chronod\n"', 'const launchdPruneVersion = "compat722-v10-chronod\\n"')
assert n == 1
old = 'if launchdCoreKeepLabels[label] {'
assert s.count(old)==1
s = s.replace(old, 'if launchdCoreKeepLabels[label] || label == "com.apple.chronod" {')
p.write_text(s)
p = Path("tools/fwprep/launchd_test.go")
s = p.read_text()
assert 'job["RunAtLoad"] != nil' in s
s = s.replace('job["RunAtLoad"] != nil || job["MachServices"] == nil', 'job["RunAtLoad"] != true || job["MachServices"] == nil')
s = s.replace('want on demand', 'want eager RunAtLoad and Mach service')
p.write_text(s)
# Upstream bb08e3d: never parse a malformed command past its own allocation.
edit("gpu/host/gpu-host.cpp",
     'memcpy(&h, record.data() + o, sizeof h);\n          if (h.len < sizeof h || h.len % 8) break;',
     'memcpy(&h, record.data() + o, sizeof h);\n          if (h.len < sizeof h || h.len % 8 || h.len > record.size() - o) break;')
edit("gpu/host/gpu-host.cpp",
     'memcpy(&h, ops + o, sizeof h);\n          if (h.len < sizeof h || h.len % 8) break;',
     'memcpy(&h, ops + o, sizeof h);\n          if (h.len < sizeof h || h.len % 8 || h.len > words[1] - sizeof(RgfxCommandBuffer) - o) break;')
print("V1.0 system migration and GPU record bounds applied")
