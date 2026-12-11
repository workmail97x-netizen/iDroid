// SPDX-License-Identifier: GPL-3.0-or-later
#include "../../kernel/guest_zero.h"
#include <cassert>
#include <cstdio>
#include <cstring>
#include <sys/mman.h>

int main() {
  size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
  auto p = static_cast<unsigned char*>(mmap(nullptr, page * 3, PROT_READ | PROT_WRITE,
                                           MAP_SHARED | MAP_ANONYMOUS, -1, 0));
  assert(p != MAP_FAILED);
  memset(p, 0xa5, page * 3);
  uint64_t n = 0;
  assert(idroid::guest_zero::range(reinterpret_cast<uint64_t>(p+7), page+13, &n) == 0);
  assert(n == page+13);
  for (size_t i = 0; i < page*3; ++i)
    assert(p[i] == (i >= 7 && i < page+20 ? 0 : 0xa5));
  assert(mprotect(p+page, page, PROT_NONE) == 0);
  assert(idroid::guest_zero::range(reinterpret_cast<uint64_t>(p+page), page, &n) == EFAULT);
  assert(n == 0);
  assert(mprotect(p+page, page, PROT_READ) == 0);
  assert(idroid::guest_zero::range(reinterpret_cast<uint64_t>(p+page), page, &n) == EFAULT);
  assert(n == 0);
  assert(munmap(p+page, page) == 0);
  assert(idroid::guest_zero::range(reinterpret_cast<uint64_t>(p+page), page, &n) == EFAULT);
  assert(n == 0);
  assert(idroid::guest_zero::range(reinterpret_cast<uint64_t>(p), page*3, &n) == EFAULT);
  assert(n == page);
  assert(p[page*2] == 0xa5);
  assert(idroid::guest_zero::range(0, 0, &n) == 0 && n == 0);
  assert(idroid::guest_zero::range(UINT64_MAX, 2, &n) == EINVAL);
  munmap(p, page); munmap(p+page*2, page);
  puts("MADV_ZERO copyout regression PASS");
}
