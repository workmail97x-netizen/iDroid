// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <sys/uio.h>
#include <unistd.h>

namespace idroid::guest_zero {
// Copyout, not direct guest pointer dereference. Caller validates guest range
// and prepares logically writable CoW mappings first. A concurrent unmap or
// permission change yields an error rather than killing the host.
inline int range(uint64_t lo, uint64_t length, uint64_t* completed) {
  *completed = 0;
  if (length > UINT64_MAX - lo) return EINVAL;
  static const uint8_t zeros[64 * 1024] = {};
  while (*completed < length) {
    size_t count = static_cast<size_t>(std::min<uint64_t>(length - *completed, sizeof zeros));
    iovec local{const_cast<uint8_t*>(zeros), count};
    iovec remote{reinterpret_cast<void*>(lo + *completed), count};
    ssize_t wrote;
    do {
      wrote = process_vm_writev(getpid(), &local, 1, &remote, 1, 0);
    } while (wrote < 0 && errno == EINTR);
    if (wrote <= 0) return wrote == 0 ? EFAULT : errno;
    *completed += static_cast<uint64_t>(wrote);
  }
  return 0;
}
}
