// SPDX-License-Identifier: GPL-3.0-or-later

// CoreSpotlight opens an index directory, sets a thread-local working
// directory, then opens files relative to it while other threads run.
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <unistd.h>

extern int pthread_chdir_np(const char*);
extern int pthread_fchdir_np(int);

static void* check_process_cwd(void* unused) {
  assert(access("usr/lib", F_OK) == 0);
  assert(pthread_fchdir_np(-1) == -1 && errno == EBADF);
  assert(pthread_chdir_np("System") == 0);
  assert(access("Library", F_OK) == 0);
  assert(pthread_fchdir_np(-1) == 0);
  assert(access("usr/lib", F_OK) == 0);
  return NULL;
}

int main(void) {
  assert(chdir("/") == 0);
  int dir = open("/usr", O_RDONLY | O_DIRECTORY);
  assert(dir >= 0 && pthread_fchdir_np(dir) == 0);
  close(dir);
  assert(access("lib", F_OK) == 0);
  assert(access("usr/lib", F_OK) == -1);
  assert(pthread_fchdir_np(dir) == -1 && errno == EBADF);
  pthread_t t;
  assert(pthread_create(&t, NULL, check_process_cwd, NULL) == 0);
  assert(pthread_join(t, NULL) == 0);
  assert(access("lib", F_OK) == 0);
  assert(chdir("/System") == 0);
  assert(access("lib", F_OK) == 0);
  assert(pthread_fchdir_np(-1) == 0);
  assert(access("Library", F_OK) == 0);
  puts("done");
  return 0;
}
