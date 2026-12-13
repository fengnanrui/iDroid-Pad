// SPDX-License-Identifier: GPL-3.0-or-later

// Spotlight expands a private index with vm_copy and then writes independent
// fields on the same page from several queues at once.
#include <assert.h>
#include <mach/mach.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/mman.h>

extern kern_return_t mach_vm_copy(vm_map_t, mach_vm_address_t, mach_vm_size_t, mach_vm_address_t);

enum { kWriters = 6, kRounds = 32, kSize = 96 * 1024 };
static atomic_int ready, round_number, finished;
static volatile unsigned char* dst;

static void* write_field(void* arg) {
  size_t offset = kSize - 1024 + (uintptr_t)arg;
  for (int round = 1; round <= kRounds; ++round) {
    atomic_fetch_add(&ready, 1);
    while (atomic_load(&round_number) < round) sched_yield();
    dst[offset] = round;
    atomic_fetch_add(&finished, 1);
  }
  return NULL;
}

int main(void) {
  unsigned char* src = mmap(NULL, kSize, PROT_READ | PROT_WRITE, MAP_ANON | MAP_PRIVATE, -1, 0);
  dst = mmap(NULL, kSize, PROT_READ | PROT_WRITE, MAP_ANON | MAP_PRIVATE, -1, 0);
  assert(src != MAP_FAILED && dst != MAP_FAILED);
  pthread_t writers[kWriters];
  for (uintptr_t i = 0; i < kWriters; ++i)
    assert(pthread_create(&writers[i], NULL, write_field, (void*)i) == 0);
  for (int round = 1; round <= kRounds; ++round) {
    while (atomic_load(&ready) != kWriters * round) sched_yield();
    assert(mach_vm_copy(mach_task_self(), (mach_vm_address_t)src, kSize, (mach_vm_address_t)dst) == 0);
    atomic_store(&round_number, round);
    while (atomic_load(&finished) != kWriters * round) sched_yield();
    for (int i = 0; i < kWriters; ++i) {
      assert(dst[kSize - 1024 + i] == round);
      assert(src[kSize - 1024 + i] == 0);
    }
  }
  for (int i = 0; i < kWriters; ++i) assert(pthread_join(writers[i], NULL) == 0);
  puts("done");
  return 0;
}
