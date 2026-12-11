#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Reuse only the unchanged, open-source guest binaries from the upstream v0.3 APK.
# Do not copy the original APK, Android binaries, signing key, or Apple firmware.
set -euo pipefail
cd "$(dirname "$0")/.."
UPSTREAM=ae57c0a5fd41204ea7eabccea0b860c854cfd328
BASE=32bd1195dbabce74724660eef25a9bdbed6e68bc
git fetch --no-tags --depth=1 https://github.com/tiann/iDroid.git "$UPSTREAM"
git diff --exit-code "$UPSTREAM" "$BASE" -- guest gpu/bundle/compat gpu/patches/reims-vgpu.patch scripts/build-audio.sh scripts/build-dns.sh scripts/build-installer.sh
for name in reims-vgpu metal2vulkan; do
  old=$(git show "$UPSTREAM:scripts/gpu-sources.sh" | grep -oE "$name https://[^ ]+ [a-f0-9]{40}")
  new=$(grep -oE "$name https://[^ ]+ [a-f0-9]{40}" scripts/gpu-sources.sh)
  test "$old" = "$new"
done
diff -u <(git show "$UPSTREAM:scripts/build-gpu.sh" | sed -n '/^build_bundle() {/,/^build_host() {/p') <(sed -n '/^build_bundle() {/,/^build_host() {/p' scripts/build-gpu.sh)
mkdir -p build/upstream-guest
# Pin the exact digest verified in the successful RC2 build (run 48815803107).
# An authenticated metadata request avoids the anonymous API's shared rate limit.
EXPECTED_SHA=e8e0abcc40bfe0822dad0cde993fae8ec86a0676eb906d167b61eb92451100e8
APK=build/upstream-guest/official.apk
if ! printf '%s  %s\n' "$EXPECTED_SHA" "$APK" | sha256sum --check --status; then
  rm -f "$APK"
  headers=(-H "Accept: application/vnd.github+json" -H "X-GitHub-Api-Version: 2022-11-28")
  if [[ -n "${GH_TOKEN:-}" ]]; then headers+=(-H "Authorization: Bearer $GH_TOKEN"); fi
  curl -fsSL --retry 4 --retry-all-errors --retry-max-time 90 --connect-timeout 15 --max-time 60 "${headers[@]}" https://api.github.com/repos/tiann/iDroid/releases/tags/v0.3 > build/upstream-guest/release.json
  python3 - <<'PY'
import json, pathlib, re, subprocess, hashlib
from urllib.parse import urlparse
root = pathlib.Path("build/upstream-guest")
release = json.loads((root/"release.json").read_text())
assert release["tag_name"] == "v0.3"
assets = [a for a in release["assets"] if a["name"].lower().endswith(".apk")]
assert len(assets) == 1, "Expected exactly one official v0.3 APK"
asset = assets[0]
url = asset["browser_download_url"]
assert urlparse(url).netloc == "github.com" and urlparse(url).path.startswith("/tiann/iDroid/releases/download/v0.3/")
digest = asset.get("digest")
assert digest == "sha256:e8e0abcc40bfe0822dad0cde993fae8ec86a0676eb906d167b61eb92451100e8", "Official digest changed"
apk = root/"official.apk"
subprocess.run(["curl","-fL","--retry","4","--retry-all-errors","--retry-max-time","120","--connect-timeout","15","--max-time","90",url,"-o",str(apk)],check=True)
assert "sha256:"+hashlib.sha256(apk.read_bytes()).hexdigest() == digest
print("Verified official release digest:",digest)
PY
else
  echo "Using digest-verified cached upstream APK"
fi
printf '%s  %s\n' "$EXPECTED_SHA" "$APK" | sha256sum --check
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify build/upstream-guest/official.apk
python3 - <<'PY'
import pathlib, zipfile, re
root = pathlib.Path(".")
header = root/"work/src/reims-vgpu/crates/reims-vgpu-graphics/include/reims_graphics_wire.h"
wire = re.search(r"^#define RGFX_VERSION (\d+)$",header.read_text(),re.M).group(1)
prefixes = {
    "assets/gpu/reims-graphics.bundle/": "build/gpu/bundle/reims-graphics.bundle",
    "assets/audio/iDroidAudio.driver/": "build/guest-audio/iDroidAudio.driver",
}
exact = {
    "assets/daemons/idroid-installd": "build/guest-installer/idroid-installd",
    "assets/daemons/idroid-dns": "build/guest-dns/idroid-dns",
}
with zipfile.ZipFile("build/upstream-guest/official.apk") as z:
    files = set(z.namelist())
    base = "assets/gpu/reims-graphics.bundle/"
    assert base+"wire-version-"+wire in files, "GPU wire version mismatch"
    for prefix, dest in prefixes.items():
        for info in z.infolist():
            if info.is_dir() or not info.filename.startswith(prefix):
                continue
            rel = pathlib.PurePosixPath(info.filename[len(prefix):])
            assert not rel.is_absolute() and ".." not in rel.parts
            target = pathlib.Path(dest).joinpath(*rel.parts)
            target.parent.mkdir(parents=True,exist_ok=True)
            target.write_bytes(z.read(info))
    for src, dest in exact.items():
        target = pathlib.Path(dest)
        target.parent.mkdir(parents=True,exist_ok=True)
        target.write_bytes(z.read(src))
for filename in ["build/gpu/bundle/reims-graphics.bundle/reims-graphics",
                 "build/gpu/bundle/reims-graphics.bundle/Info.plist",
                 "build/guest-audio/iDroidAudio.driver/iDroidAudio",
                 "build/guest-installer/idroid-installd","build/guest-dns/idroid-dns"]:
    assert pathlib.Path(filename).stat().st_size > 0, filename
print("Guest binaries staged; GPU wire version",wire)
PY
