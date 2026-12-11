// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.Log;
import android.view.Display;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Hardware rendering (gpu/README.md): the GPU's host, a process of this app beside iOS's.
 * The package carries it as three native libraries, the one place an app may execute a
 * file from: libgpuhost.so (gpu-host), libreims_vgpu.so (the library it holds the device
 * of) and libreims_vgpu_compile.so (the library's shader compile helper). iOS's side, the
 * Metal bundle, is among the package's assets and goes into the root at every boot, so
 * the two ends are always of one build.
 */
final class Gpu {
    private static final String TAG = "iDroid";
    /** The host's socket, in the abstract namespace: this app's processes alone may connect. */
    private static final String SOCKET = "@dev.idroid.panel.gpu";
    private static final String BUNDLE = "assets/gpu/reims-graphics.bundle/";
    /** The GPU's host, as the package carries it. */
    static final String HOST = "libgpuhost.so";
    static final String[] PROGRAMS = {HOST, "libreims_vgpu_compile.so", "libidroidrelay.so"};

    private Gpu() { }

    // Stability profiles are applied only at the next iOS boot. Keep a working
    // driver as fallback; never relax Vulkan's resource alignment requirements.
    static final String[] PROFILE_LABELS = {
        "Stable (Qualcomm, 60 Hz)",
        "Qualcomm baseline (60 Hz)",
        "Qualcomm safe surfaces (copied, 60 Hz)",
        "Performance (Qualcomm, maximum refresh)",
        "Turnip (experimental, 60 Hz)",
        "Qualcomm compute blur (experimental, 60 Hz)",
        "Qualcomm backdrop compute (experimental, 60 Hz)",
        "Qualcomm balanced (45 Hz)",
        "Qualcomm low load (30 Hz)"
    };
    static int profile(Context c) {
        return Math.max(0, Math.min(PROFILE_LABELS.length - 1,
                c.getSharedPreferences("gpu-stability", 0).getInt("profile", 0)));
    }
    static final String[] WEB_LABELS = {
        "Normal GPU rendering",
        "Video compatibility (no GPU for videocodecd)",
        "WebKit compatibility (no GPU for WebKit.GPU)",
        "Combined compatibility (experimental)",
        "Native H.264 Baseline bridge (experimental)"
    };
    static int webMode(Context c) {
        return Math.max(0, Math.min(WEB_LABELS.length - 1,
                c.getSharedPreferences("gpu-stability", 0).getInt("web-mode", 1)));
    }
    static void setWebMode(Context c, int mode) {
        c.getSharedPreferences("gpu-stability", 0).edit().putInt("web-mode", mode).apply();
    }
    static boolean tracing(Context c) {
        return c.getSharedPreferences("gpu-stability", 0).getBoolean("trace", false);
    }
    static int refresh(Context c, int requested) {
        int mode = profile(c);
        if (mode == 7) return Math.min(45, requested);
        if (mode == 8) return Math.min(30, requested);
        return mode == 3 ? requested : Math.min(60, requested);
    }
    static void setProfile(Context c, int value) {
        c.getSharedPreferences("gpu-stability", 0).edit().putInt("profile", value).apply();
    }
    static void setTracing(Context c, boolean enabled) {
        c.getSharedPreferences("gpu-stability", 0).edit().putBoolean("trace", enabled).apply();
    }
    static String report(Context c) {
        List<String> selected = Kernel.lines(new File(Kernel.home(c), DRIVER));
        return "Requested profile: " + PROFILE_LABELS[profile(c)] + "\n"
                + "Web and video mode (next boot): " + WEB_LABELS[webMode(c)] + "\n"
                + "Compute blur workaround: " + (profile(c) != 5) + "\n"
                + "Backdrop compute workaround: " + (profile(c) != 6) + "\n"
                + "Last successful driver: " + (selected.isEmpty() ? "unknown" : selected.get(0)) + "\n"
                + "Real image requirements (next boot, Qualcomm): " + (profile(c) != 1) + "\n"
                + "GPU timing and error logging: always enabled; per-draw detail: " + tracing(c) + "\n";
    }
    private static void logAttempt(File log, Context c, boolean turnip) throws IOException {
        try (FileOutputStream out = new FileOutputStream(log, true)) {
            String line = "compat722: trying " + (turnip ? "Turnip" : "system Vulkan")
                    + "; " + PROFILE_LABELS[profile(c)] + "\n";
            out.write(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    /**
     * Mesa's Turnip and what loads it (scripts/build-gpu.sh driver; gpu/README.md), where the
     * package carries them: the driver the host takes, through libidroid_vulkan.so and
     * libadrenotools (gpu-host --driver), where the device's own is below metal2vulkan's floor,
     * as Qualcomm's for the Adreno 740 is (no shaderInt64).
     */
    static final String TURNIP = "libvulkan_freedreno.so";
    private static final String SHIM = "libidroid_vulkan.so";
    /** Beside the root: the driver the last host that took a device had, "turnip" or "system". */
    private static final String DRIVER = "gpu-driver";

    /**
     * Starts the host and returns ikernel's options for a boot that draws with it; none
     * where there is no host to start (a package built without it, a file `no-gpu` beside
     * the root, a GPU the library does not take): iOS then draws on the CPU. The driver the
     * last boot's host had is tried first, then the other, where the package carries Turnip.
     */
    static List<String> start(Context c, File home) {
        String libs = c.getApplicationInfo().nativeLibraryDir;
        File host = new File(libs, HOST);
        if (!host.exists() || new File(home, "no-gpu").exists()) return Collections.emptyList();
        File dir = new File(home, "gpu"), log = new File(home, "gpu-host.log");
        new File(dir, "tmp").mkdirs();
        try {
            installBundle(c, new File(home, "root/System/Library/Extensions/reims-graphics.bundle"));
            archivePrevious(log);
            for (boolean turnip : drivers(c, home)) {
                // The frames go to this app's window through the relay the package carries for a
                // host of another user (the development boot's): for this one it only connects.
                // For debugging, a file gpu-host.args beside the root, one argument a line: the
                // host's options in place of -v (--trace: a line for each command buffer), after
                // the driver's, so that they can change them.
                List<String> cmd = new ArrayList<>();
                cmd.add(host.getPath());
                cmd.addAll(driver(c, turnip));
                if (webMode(c) == 4) Collections.addAll(cmd, "--env", "IDROID_ENABLE_BASELINE_VT=1");
                List<String> flags = Kernel.lines(new File(home, "gpu-host.args"));
                if (flags.isEmpty()) {
                    cmd.add(tracing(c) ? "--trace-draws" : "--trace-timing");
                    if (profile(c) == 2) Collections.addAll(cmd, "--surface-ram", "0");
                } else cmd.addAll(flags);
                Collections.addAll(cmd, "--display", libs + "/libidroidrelay.so", SOCKET);
                logAttempt(log, c, turnip);
                long from = log.length();
                Process p = launch(cmd, dir, log);
                // It listens once it has its device: a moment where there is one.
                if (listens(p, log, from, SOCKET)) {
                    Log.i(TAG, "the GPU's host is up (" + (turnip ? "Turnip" : "the device's driver") + ")");
                    remember(c, home, turnip);
                    return options(c);
                }
                boolean ended = end(p);
                Log.w(TAG, "the GPU's host did not start with " + (turnip ? "Turnip" : "the device's driver"));
                // One that has not ended may still hold the socket: no other is tried.
                if (!ended) break;
            }
            Log.w(TAG, "no GPU's host (files/gpu-host.log): drawing on the CPU");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "no GPU's host: drawing on the CPU", e);
        }
        return Collections.emptyList();
    }

    enum Probe { YES, NO_HOST, REFUSED }

    /**
     * Can this device's GPU draw for iOS? The host is started as a boot starts it (without
     * the display, on a socket of its own) and asked nothing: it listens once the library
     * has taken the device. With the device's driver, then with Turnip where the package
     * carries it. A few seconds; not on the main thread.
     */
    static Probe probe(Context c) {
        File host = new File(c.getApplicationInfo().nativeLibraryDir, HOST);
        if (!host.exists()) return Probe.NO_HOST;
        File home = Kernel.home(c);
        File dir = new File(home, "gpu"), log = new File(home, "gpu-probe.log");
        new File(dir, "tmp").mkdirs();
        archivePrevious(log);
        try {
            for (boolean turnip : drivers(c, null)) {
                List<String> cmd = new ArrayList<>();
                cmd.add(host.getPath());
                cmd.addAll(driver(c, turnip));
                Collections.addAll(cmd, "--trace", SOCKET + "-probe");
                logAttempt(log, c, turnip);
                long from = log.length();
                Process p = launch(cmd, dir, log);
                boolean up = listens(p, log, from, SOCKET + "-probe");
                boolean ended = end(p);
                if (up) {
                    remember(c, home, turnip);
                    return Probe.YES;
                }
                if (!ended) break;
            }
            Log.w(TAG, "the GPU's host did not start (files/gpu-probe.log)");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "the GPU's host did not start", e);
        }
        return Probe.REFUSED;
    }

    /**
     * The drivers to try, in order: false for the device's own, true for Turnip. Turnip only
     * where the package carries it; first where the last host that took a device had it, with
     * this package and this system (`home`'s record, stamped: an update of either can change
     * which driver takes the device, the device's own first again then; none given: the device's
     * own first).
     */
    private static List<Boolean> drivers(Context c, File home) {
        File libs = new File(c.getApplicationInfo().nativeLibraryDir);
        boolean carried = new File(libs, TURNIP).exists() && new File(libs, SHIM).exists();
        // Honor 600 produced corrupt scanlines with Turnip. Never silently select it.
        int profile = profile(c);
        List<Boolean> order = new ArrayList<>();
        if (profile == 4 && carried) order.add(true);
        order.add(false);
        return order;
    }

    /**
     * The host's options for a driver: none for the device's own; for Turnip, --driver, and
     * Turnip's buffers uncompressed (TU_DEBUG=noubwc). What Turnip writes UBWC-compressed the
     * system's driver reads right only where both set TP_UBWC_FLAG_HINT alike, which the app
     * cannot read: where they differ (Mesa leaves it off for the Adreno 740, the system drivers of
     * recent firmware set it) SurfaceFlinger shows diamond-shaped black dots, worst while it
     * composites another app's window over this one on the GPU. Uncompressed, nothing depends on
     * the hint. gpu-host.args, after these, can turn compression back on where the firmware's
     * hint is known (docs/gpu/adreno-740-turnip.md).
     */
    private static List<String> driver(Context c, boolean turnip) {
        List<String> o = new ArrayList<>();
        if (!turnip) {
            if (profile(c) != 1) Collections.addAll(o, "--env", "M2V_REAL_HEAP_REQUIREMENTS=1");
            return o;
        }
        Collections.addAll(o, "--env", "TU_DEBUG=noubwc", "--driver", c.getApplicationInfo().nativeLibraryDir);
        return o;
    }

    /** Records the driver that took the device, with this package's and this system's stamp. */
    private static void remember(Context c, File home, boolean turnip) {
        if (home == null) return;
        String record = (turnip ? "turnip" : "system") + "\n" + stamp(c) + "\n";
        try (OutputStream out = new FileOutputStream(new File(home, DRIVER))) {
            out.write(record.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot record the GPU's driver", e);
        }
    }

    /** This package's install (its last update) and this system's build, the drivers' both. */
    private static String stamp(Context c) {
        long installed = 0;
        try {
            installed = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            Log.w(TAG, "no package info", e);
        }
        return installed + " " + android.os.Build.FINGERPRINT;
    }

    /**
     * Ends a host that did not take the device, and waits for it, so that its socket is free for
     * the next: SIGTERM first, which ends a host that has not started at once (gpu-host.cpp,
     * exit_on_sigterm), then SIGKILL after 3 s, waited for 3 s more. False where it has not ended
     * then (inside a call to the GPU's driver, which a SIGKILL waits for): its socket may still be
     * taken, and the caller tries no other host, so that iOS boots on the CPU without waiting.
     */
    private static boolean end(Process p) throws InterruptedException {
        p.destroy();
        if (p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) return true;
        p.destroyForcibly();
        return p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
    }

    /** The host started in `dir`, its output added to `log`, its caches (compiled pipelines) under HOME. */
    private static Process launch(List<String> cmd, File dir, File log) throws IOException {
        ProcessBuilder b = new ProcessBuilder(cmd)
                .directory(dir)
                .redirectErrorStream(true);
        b.environment().put("HOME", dir.getPath());
        b.environment().put("TMPDIR", new File(dir, "tmp").getPath());
        Process process = b.start();
        Thread writer = new Thread(() -> pumpLog(process, log), "gpu-log-writer");
        writer.setDaemon(true);
        writer.start();
        return process;
    }

    // Keep recent complete output across rotations; no log upload without Share logs.
    private static final long LOG_SEGMENT = 32L << 20;
    private static void archivePrevious(File log) {
        File previous = new File(log.getPath() + ".1");
        File older = new File(log.getPath() + ".2");
        if (log.exists()) { older.delete(); if (previous.exists()) previous.renameTo(older); log.renameTo(previous); }
    }
    private static void pumpLog(Process process, File log) {
        try (InputStream in = process.getInputStream()) {
            FileOutputStream out = new FileOutputStream(log, true);
            long bytes = log.length();
            try {
                byte[] buf = new byte[32768];
                for (int count; (count = in.read(buf)) != -1; ) {
                    if (bytes + count > LOG_SEGMENT) {
                        out.close();
                        File older = new File(log.getPath() + ".2");
                        File previous = new File(log.getPath() + ".1");
                        older.delete();
                        if (previous.exists()) previous.renameTo(older);
                        if (!log.renameTo(previous)) {
                            android.util.Log.w(TAG, "GPU log rotation failed");
                        }
                        out = new FileOutputStream(log, false);
                        bytes = 0;
                    }
                    out.write(buf, 0, count);
                    bytes += count;
                }
            } finally { out.close(); }
        } catch (IOException e) {
            android.util.Log.w(TAG, "GPU log capture stopped", e);
            // Drain the pipe so logging failures cannot stall the GPU host.
            try (InputStream in = process.getInputStream()) {
                byte[] discard = new byte[32768];
                while (in.read(discard) != -1) { }
            } catch (IOException ignored) { }
        }
    }

    /**
     * Whether the host listens on `socket` within 15 s, once it has its device, and is still
     * running then. A host that ends, even after saying it listens, or a driver the library
     * refuses (which it says, and then ends), is no. `from`: the log's length before the host
     * started, so that only its own output counts, however fast it comes.
     */
    private static boolean listens(Process p, File log, long from, String socket)
            throws InterruptedException {
        String ready = "gpu-host: listening on " + socket + "\n";
        for (int i = 0; i < 150; i++) {
            // Its line first, then whether it runs: a host that ends after the line is no.
            boolean said = says(log, from, ready);
            if (!p.isAlive()) return false;
            if (said) return true;
            Thread.sleep(100);
        }
        return false;
    }

    /** What scripts/boot-gpu.sh gives ikernel, and why, is said there. */
    private static List<String> options(Context c) {
        List<String> o = new ArrayList<>();
        Collections.addAll(o, "--gpu", SOCKET, "--gpu-not", "cameracaptured",
                "--guest-env", "CA_DISABLE_PRECOMPILED_PIPELINES=1",
                "--guest-env", "CA_DISABLE_COMPRESSED_CG_IMAGES=1",
                "--guest-env", "RB_DISABLE_GPU=1");
        // Isolate only the failing executable. This requests software/no-device
        // paths where iOS provides them; it does not implement a missing codec.
        int web = webMode(c);
        if (web == 1 || web == 3) Collections.addAll(o, "--gpu-not", "videocodecd");
        if (web == 2 || web == 3) Collections.addAll(o, "--gpu-not", "com.apple.WebKit.GPU");
        android.util.Log.i(TAG, "Web/video boot mode: " + WEB_LABELS[web]);
        // Separate A/B tests: remove only one upstream workaround at a time.
        // Stable and baseline retain both workarounds.
        if (profile(c) != 5) Collections.addAll(o, "--guest-env", "CA_DISABLE_COMPUTE_BLUR=1");
        if (profile(c) != 6) Collections.addAll(o, "--guest-env", "CA_DISABLE_BACKDROP_COMPUTE=1");
        // iOS draws as often as this screen refreshes at its fastest.
        float fastest = 0;
        Display d = c.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (d != null) for (Display.Mode m : d.getSupportedModes()) fastest = Math.max(fastest, m.getRefreshRate());
        int hz = refresh(c, Math.max(60, Math.round(fastest)));
        Collections.addAll(o, "--refresh", String.valueOf(hz));
        return o;
    }

    /** The bundle's files out of the package into `to`, where they differ. */
    private static void installBundle(Context c, File to) throws IOException {
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(BUNDLE)) continue;
                File f = new File(to, e.getName().substring(BUNDLE.length()));
                if (!f.getCanonicalPath().startsWith(to.getCanonicalPath() + File.separator)) continue;
                f.getParentFile().mkdirs();
                try (InputStream in = apk.getInputStream(e)) {
                    byte[] bytes = readAll(in);
                    if (f.exists() && f.length() == bytes.length && java.util.Arrays.equals(bytes, readAll(f))) continue;
                    // A new file, not the old one written over: a process that has it mapped keeps its own.
                    File fresh = new File(f.getPath() + ".new");
                    try (OutputStream out = new FileOutputStream(fresh)) {
                        out.write(bytes);
                    }
                    if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
                }
            }
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new java.io.FileInputStream(f)) {
            return readAll(in);
        }
    }

    /** Whether `log`, from byte `from` on (its first 64 KiB of that), says `what`. */
    private static boolean says(File log, long from, String what) {
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            r.seek(Math.min(from, r.length()));
            byte[] b = new byte[(int) Math.min(r.length() - r.getFilePointer(), 65536)];
            r.readFully(b);
            return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what);
        } catch (IOException e) {
            return false;
        }
    }
}
