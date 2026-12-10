#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Standalone GPU probe for the compatibility branch. No firmware, no guest boot.
set -euo pipefail
cd "$(dirname "$0")/.."
SDK="$ANDROID_HOME"
BT="$SDK/build-tools/36.0.0"
JAR="$SDK/platforms/android-36/android.jar"
O=build/compat-probe
rm -rf "$O"
mkdir -p "$O/src/dev/compat722/probe" "$O/classes" "$O/dex" "$O/lib/arm64-v8a"
PKG="$O/src/dev/compat722/probe"
sed 's/dev\.idroid\.panel/dev.compat722.probe/g' app/src/dev/idroid/panel/Gpu.java > "$PKG/Gpu.java"
cat > "$PKG/Kernel.java" <<'JAVA'
// SPDX-License-Identifier: GPL-3.0-or-later
package dev.compat722.probe;
import android.content.Context;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Collections;
final class Kernel {
    static File home(Context c) { return c.getFilesDir(); }
    static List<String> lines(File f) {
        try { return Files.readAllLines(f.toPath()); }
        catch (java.io.IOException e) { return Collections.emptyList(); }
    }
}
JAVA
cat > "$PKG/MainActivity.java" <<'JAVA'
// SPDX-License-Identifier: GPL-3.0-or-later
package dev.compat722.probe;
import android.app.Activity;
import android.os.Bundle;
import android.widget.*;
import java.io.File;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
public final class MainActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView sc = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(24,24,24,24);
        TextView out = new TextView(this);
        out.setTextIsSelectable(true);
        out.setText("Adreno 722 compatibility probe. No iOS firmware needed.");
        Button run = new Button(this);
        run.setText("Run GPU probe");
        layout.addView(run);
        layout.addView(out);
        sc.addView(layout);
        setContentView(sc);
        run.setOnClickListener(v -> {
            run.setEnabled(false);
            out.setText("Checking system Vulkan and bundled Turnip...");
            new Thread(() -> {
                String result;
                try {
                    Gpu.Probe p = Gpu.probe(this);
                    File log = new File(getFilesDir(), "gpu-probe.log");
                    result = p.name() + "\n\n" + (log.exists()
                        ? new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8)
                        : "No GPU log was produced.");
                } catch (Exception e) { result = e.toString(); }
                final String message = result;
                runOnUiThread(() -> { out.setText(message); run.setEnabled(true); });
            }).start();
        });
    }
}
JAVA
cat > "$O/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.compat722.probe">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="33"/>
    <application android:label="Adreno 722 Probe" android:extractNativeLibs="true" android:allowBackup="false">
        <activity android:name=".MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>
    </application>
</manifest>
XML
"$BT/aapt2" link -o "$O/base.apk" -I "$JAR" --manifest "$O/AndroidManifest.xml" --version-code 1 --version-name 0.1
javac --release 8 -cp "$JAR" -d "$O/classes" $(find "$O/src" -name '*.java')
"$BT/d8" --lib "$JAR" --min-api 26 --output "$O/dex" $(find "$O/classes" -name '*.class')
(cd "$O/dex" && zip -q -j ../base.apk classes.dex)
STRIP=$(find "$ANDROID_NDK/toolchains/llvm/prebuilt" -path '*/bin/llvm-strip' | head -1)
"$STRIP" -o "$O/lib/arm64-v8a/libgpuhost.so" build/gpu/host/bin/gpu-host
"$STRIP" -o "$O/lib/arm64-v8a/libreims_vgpu.so" build/gpu/host/lib/libreims_vgpu.so
"$STRIP" -o "$O/lib/arm64-v8a/libreims_vgpu_compile.so" build/gpu/host/bin/reims-vgpu-compile
cp build/gpu/driver/*.so "$O/lib/arm64-v8a/"
mkdir -p "$O/assets"
cp LICENSE "$O/assets/LICENSE"
cp build/gpu/driver/LICENSES.txt "$O/assets/DRIVER-LICENSES.txt"
(cd "$O" && zip -q -r base.apk lib assets)
"$BT/zipalign" -f 4 "$O/base.apk" "$O/aligned.apk"
keytool -genkeypair -keystore "$O/probe.keystore" -storepass android -keypass android -alias probe -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Adreno compatibility probe"
"$BT/apksigner" sign --ks "$O/probe.keystore" --ks-pass pass:android --key-pass pass:android --out "$O/adreno722-probe.apk" "$O/aligned.apk"
"$BT/apksigner" verify "$O/adreno722-probe.apk"
