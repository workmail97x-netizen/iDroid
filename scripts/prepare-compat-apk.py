#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare a distinct test APK identity as required by upstream TRADEMARKS.md.
Keep the guest protocol, firmware files, download behavior and GPU stack unchanged.
Run in a fresh build checkout, before scripts/build-apk.sh.
"""
from pathlib import Path

root = Path(__file__).resolve().parent.parent
app = root / "app"
old, new = "dev.idroid.panel", "dev.vulkanbridge.stability722"
name = "Vulkan Bridge 722 Stability"

for path in [app / "AndroidManifest.xml", *app.glob("src/**/*.java"), *app.glob("res/**/*.xml"), *app.glob("jni/**/*.c")]:
    s = path.read_text()
    s = s.replace(old, new).replace("Java_dev_idroid_panel_", "Java_dev_vulkanbridge_stability722_")
    if path.name == "AndroidManifest.xml" or path.name == "strings.xml":
        s = s.replace("iDroid", name)
    if path.name == "UpdateCheck.java":
        s = s.replace('REPO = "tiann/iDroid"', 'REPO = "workmail97x-netizen/iDroid"')
    path.write_text(s)

# Unique geometric launcher marks rather than the original project logo.
for suffix, color in [("foreground", "#60A5FA"), ("monochrome", "#FFFFFF")]:
    (app / "res/drawable" / f"ic_launcher_{suffix}.xml").write_text(f'''<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp"
    android:viewportWidth="108" android:viewportHeight="108">
    <path android:fillColor="{color}" android:pathData="M32,34L43,34L54,61L65,34L76,34L54,78Z"/>
    <path android:fillColor="{color}" android:pathData="M35,79L73,79L73,84L35,84Z"/>
</vector>
''')

# Same splash layout and public methods, with a distinct pulsing geometric mark.
boot = app / "src/dev/idroid/panel/BootAnimation.java"
boot.write_text('''// SPDX-License-Identifier: GPL-3.0-or-later
package dev.vulkanbridge.stability722;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
final class BootAnimation {
    static final float INTRO = 1.2f;
    static final float WIDTH = 232, TOP = -116, BOTTOM = 116;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mark = new Path();
    BootAnimation() {
        mark.moveTo(-100,-90); mark.lineTo(-53,-90); mark.lineTo(0,38);
        mark.lineTo(53,-90); mark.lineTo(100,-90); mark.lineTo(0,108);
        mark.close();
    }
    void draw(Canvas c, float cx, float cy, float unit, float t) {
        c.save(); c.translate(cx,cy); c.scale(unit,unit);
        fill.setColor(0xFF60A5FA);
        fill.setAlpha((int)(255*Math.min(1,Math.max(0,t/0.5f))));
        c.drawPath(mark,fill); c.restore();
    }
}
''')
# Java files need not be moved for javac; the generated R class and JNI symbols
# match the new package. The upstream protocol identifiers remain untouched.
print("Prepared distinct APK identity:", new)
