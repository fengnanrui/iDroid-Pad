// SPDX-License-Identifier: GPL-3.0-or-later

// FileProvider checks both the data volume and the file revision fields.
#include <assert.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/attr.h>
#include <sys/stat.h>
#include <unistd.h>

struct info { uint32_t size, flags, gen, doc; };

static struct info revision(int fd) {
  struct attrlist a = {.bitmapcount = ATTR_BIT_MAP_COUNT,
                       .commonattr = ATTR_CMN_FLAGS | ATTR_CMN_GEN_COUNT | ATTR_CMN_DOCUMENT_ID};
  struct info r;
  assert(fgetattrlist(fd, &a, &r, sizeof r, FSOPT_ATTR_CMN_EXTENDED) == 0);
  assert(r.size == sizeof r);
  return r;
}

int main(void) {
  struct attrlist a = {.bitmapcount = ATTR_BIT_MAP_COUNT, .commonattr = ATTR_CMN_DEVID,
                       .volattr = ATTR_VOL_INFO | ATTR_VOL_CAPABILITIES};
  struct { uint32_t size, dev; vol_capabilities_attr_t caps; } v;
  assert(getattrlist("/private/var", &a, &v, sizeof v, FSOPT_ATTR_CMN_EXTENDED | FSOPT_NOFOLLOW) == 0);
  unsigned want = VOL_CAP_FMT_DOCUMENT_ID | VOL_CAP_FMT_WRITE_GENERATION_COUNT;
  assert(v.size == sizeof v && (v.caps.capabilities[VOL_CAPABILITIES_FORMAT] & want) == want);
  char src[] = "/tmp/revision.XXXXXX", dst[] = "/tmp/document.XXXXXX";
  int f = mkstemp(dst), g = mkstemp(src);
  assert(f >= 0 && g >= 0);
  struct info original = revision(f);
  assert(!original.doc && original.gen);
  assert(write(f, "a", 1) == 1);
  struct info changed = revision(f);
  assert(changed.gen != original.gen);
  assert(fchflags(f, UF_TRACKED) == 0);
  struct info tracked = revision(f);
  assert(tracked.doc && tracked.gen == changed.gen);
  assert(rename(src, dst) == 0);
  struct info replacement = revision(g);
  assert(replacement.doc == tracked.doc && (replacement.flags & UF_TRACKED));
  assert(!revision(f).doc);
  assert(rename(dst, src) == 0);
  assert(revision(g).doc == tracked.doc);
  close(f);
  close(g);
  assert(unlink(src) == 0);
  puts("done");
  return 0;
}
