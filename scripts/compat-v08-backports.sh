#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Apply reviewed, pinned upstream host-side fixes before the compatibility patches.
set -euo pipefail
cd "$(dirname "$0")/.."
for rev in \
  7f3a2b1e1222a259ed64d5e616b1dfe45001abe9 \
  6a9275136860eb8a8c514dbb50f58ce5b8c835b2 \
  4dd96533c61b5cf3253be516a9f3c5ae06c72180 \
  21965d8ca006f56cb6ae4bd155aa9d8a83fab731 \
  530e5e54fe5aff268a21fb55970b87a06907c4ea \
  a5770db81c388e170d26b765a65d1cc7eed0a37b \
  4842dccfa05d6615c8b00c409b4b65f0e3ee3c8d
do
  git fetch --no-tags --depth=2 https://github.com/tiann/iDroid.git "$rev"
  test "$(git rev-parse FETCH_HEAD)" = "$rev"
  patch="$(mktemp)"
  git diff --binary "$rev^1" "$rev" > "$patch"
  git apply --check "$patch"
  git apply "$patch"
  rm "$patch"
  echo "compat722: backported $rev"
done
# No changed guest sources, headers or build recipes are allowed when reusing the signed bundle.
git diff --exit-code HEAD -- guest gpu/bundle/compat scripts/build-audio.sh scripts/build-dns.sh scripts/build-installer.sh scripts/gpu-sources.sh scripts/build-gpu.sh
