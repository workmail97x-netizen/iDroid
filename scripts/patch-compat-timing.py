#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Keep per-command timing and all runtime warnings while avoiding the expensive
copy/decoder of every submitted GPU buffer unless detailed tracing is selected."""
from pathlib import Path
p = Path("gpu/host/gpu-host.cpp")
s = p.read_text()
def edit(old,new):
    global s
    assert s.count(old) == 1, (old,s.count(old))
    s = s.replace(old,new)
edit("bool g_trace = false;", "bool g_trace_timing = false;\nbool g_trace = false;")
edit("if (g_verbose) note_posted(*c, q);", "if (g_verbose && !g_trace_timing) note_posted(*c, q);")
edit("if (g_trace && words[1] >= sizeof(RgfxMsgHeader)) {", "if ((g_trace || g_trace_timing) && words[1] >= sizeof(RgfxMsgHeader)) {")
edit('    } else if (!strcmp(argv[arg], "--trace")) {', '''    } else if (!strcmp(argv[arg], "--trace-timing")) {
      g_trace_timing = g_verbose = true;
      say("compat722: lightweight continuous timing; detailed command decoding disabled");
    } else if (!strcmp(argv[arg], "--trace")) {''')
# No buffer-content sampling on the timing path. Preserve per-command completion
# timestamps above; GPU device timers can be absent on the Qualcomm driver.
edit("          note_gpu_time(c, done.gpu_start_ns, done.gpu_end_ns);", '''          if (!g_trace_timing) note_gpu_time(c, done.gpu_start_ns, done.gpu_end_ns);''')
# Preserve publish timings without enabling the full command decoder.
edit("const double before = g_trace ? trace_now_ms() : 0;", "const double before = (g_trace || g_trace_timing) ? trace_now_ms() : 0;")
edit('          if (g_trace)\n            say("pub %s:', '          if (g_trace || g_trace_timing)\n            say("pub %s:')
p.write_text(s)
print("Always-on low-overhead GPU timing path installed.")
