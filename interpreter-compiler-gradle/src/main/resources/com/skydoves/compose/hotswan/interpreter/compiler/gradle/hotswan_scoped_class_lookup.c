/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
// Linked into HotSwan's reload framework only, never into a framework the app ships.
//
// The reload framework is a second Kotlin world with its own copy of every ObjC class its klibs ship as
// code (Compose Multiplatform's libCMPUIKitUtils.a, for one). The ObjC runtime keeps the first-registered
// class of a name, the app's, so a by-name lookup from this world gets the app's copy, while this image's
// own ObjC code and super calls are bound at link time to its own. Kotlin/Native resolves a Kotlin
// subclass's ObjC superclass by name, so a ComposeContainerView ends up a subclass of the app's
// CMPContainerView while this image's CMPViewController checks it against its own, and the check fails.
//
// These definitions are hidden, so only this image's own references bind to them: a by-name lookup from
// this world answers with the class this image defines under that name, and anything else gets libobjc's
// answer. They never change whether a lookup finds a class, only which copy it finds. Only these two are
// scoped, the two Kotlin/Native calls: NSClassFromString, objc_getMetaClass and the class lists still answer
// with the first-registered copy. HOTSWAN_SCOPED_CLASS_LOOKUP=0 in the app's environment turns this off.
#include <dlfcn.h>
#include <mach-o/getsect.h>
#include <os/log.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

typedef struct objc_class *Class;
typedef struct objc_selector *SEL;
extern const char *class_getName(Class cls);
extern Class class_getSuperclass(Class cls);
extern void *class_getInstanceMethod(Class cls, SEL sel);
extern SEL sel_registerName(const char *name);
extern Class objc_allocateClassPair(Class superclass, const char *name, size_t extraBytes);

typedef Class (*hotswan_lookup_fn)(const char *);

typedef struct {
  const char *name;
  Class cls;
} hotswan_named_class;

static hotswan_named_class *hotswan_index;
static size_t hotswan_index_count;
static pthread_once_t hotswan_index_once = PTHREAD_ONCE_INIT;
static int hotswan_enabled;

static int hotswan_compare(const void *a, const void *b) {
  return strcmp(((const hotswan_named_class *)a)->name, ((const hotswan_named_class *)b)->name);
}

// This image's own classes by name, built once. The image is never unloaded (dlclose is a no-op on iOS).
static void hotswan_build_index(void) {
  const char *flag = getenv("HOTSWAN_SCOPED_CLASS_LOOKUP");
  hotswan_enabled = !(flag != NULL && strcmp(flag, "0") == 0);
  if (!hotswan_enabled) {
    os_log(OS_LOG_DEFAULT, "HOTSWAN scoped class lookup OFF (HOTSWAN_SCOPED_CLASS_LOOKUP=0)");
    return;
  }
  Dl_info info;
  Class *classes = NULL;
  unsigned long size = 0;
  if (dladdr((const void *)&hotswan_build_index, &info) && info.dli_fbase != NULL) {
    const struct mach_header_64 *header = (const struct mach_header_64 *)info.dli_fbase;
    classes = (Class *)getsectiondata(header, "__DATA_CONST", "__objc_classlist", &size);
    if (classes == NULL) classes = (Class *)getsectiondata(header, "__DATA", "__objc_classlist", &size);
    if (classes == NULL) classes = (Class *)getsectiondata(header, "__DATA_DIRTY", "__objc_classlist", &size);
  }
  size_t count = classes ? size / sizeof(Class) : 0;
  hotswan_index = count ? malloc(count * sizeof(hotswan_named_class)) : NULL;
  for (size_t i = 0; hotswan_index != NULL && i < count; i++) {
    // libobjc rejects a class whose weakly linked superclass is missing and clears its superclass. This image
    // defines no root class, so a missing superclass marks a rejected copy, which must keep libobjc's answer.
    if (class_getSuperclass(classes[i]) == NULL) continue;
    const char *name = class_getName(classes[i]);
    if (name != NULL) hotswan_index[hotswan_index_count++] = (hotswan_named_class){name, classes[i]};
  }
  if (hotswan_index_count > 0) {
    qsort(hotswan_index, hotswan_index_count, sizeof(hotswan_named_class), hotswan_compare);
  }
  // Zero here means the scan saw nothing, not that nothing needed scoping.
  os_log(OS_LOG_DEFAULT, "HOTSWAN scoped class lookup armed over %zu of %zu class(es) in this reload framework",
         hotswan_index_count, count);
}

static Class hotswan_own_class_named(const char *name) {
  pthread_once(&hotswan_index_once, hotswan_build_index);
  if (!hotswan_enabled || hotswan_index_count == 0) return NULL;
  hotswan_named_class key = {name, NULL};
  hotswan_named_class *hit =
      bsearch(&key, hotswan_index, hotswan_index_count, sizeof(hotswan_named_class), hotswan_compare);
  return hit ? hit->cls : NULL;
}

// libobjc's own definition, found through a function this file does not define. The global search is only a
// fallback; it cannot return the definitions below, which are hidden.
static hotswan_lookup_fn hotswan_real(const char *symbol) {
  Dl_info info;
  void *libobjc = NULL;
  if (dladdr((const void *)&objc_allocateClassPair, &info) && info.dli_fname != NULL) {
    libobjc = dlopen(info.dli_fname, RTLD_LAZY | RTLD_NOLOAD);
  }
  hotswan_lookup_fn fn = libobjc ? (hotswan_lookup_fn)dlsym(libobjc, symbol) : NULL;
  return fn ? fn : (hotswan_lookup_fn)dlsym(RTLD_DEFAULT, symbol);
}

// Logs the first substitutions only, one line per class. A racing duplicate line is harmless.
static void hotswan_note(Class cls, const char *name) {
  static _Atomic(Class) seen[64];
  for (int i = 0; i < 64; i++) {
    Class expected = NULL;
    if (atomic_load(&seen[i]) == cls) return;
    if (atomic_compare_exchange_strong(&seen[i], &expected, cls)) {
      os_log(OS_LOG_DEFAULT, "HOTSWAN scoped class lookup: %{public}s answered with this reload framework's copy",
             name);
      return;
    }
  }
}

static Class hotswan_scoped(const char *name, const char *symbol, _Atomic(hotswan_lookup_fn) *real) {
  hotswan_lookup_fn fn = atomic_load(real);
  if (fn == NULL) {
    fn = hotswan_real(symbol);
    atomic_store(real, fn);
  }
  Class shared = fn ? fn(name) : NULL;
  if (shared == NULL || name == NULL) return shared;
  Class own = hotswan_own_class_named(name);
  if (own == NULL || own == shared) return shared;
  // libobjc realizes the class it returns. On iOS 18 objc_allocateClassPair refuses a superclass that is
  // not realized (iOS 26 realizes it itself), so a method lookup realizes this copy without running +initialize.
  class_getInstanceMethod(own, sel_registerName("self"));
  hotswan_note(own, name);
  return own;
}

__attribute__((visibility("hidden"))) Class objc_getClass(const char *name) {
  static _Atomic(hotswan_lookup_fn) real;
  return hotswan_scoped(name, "objc_getClass", &real);
}

__attribute__((visibility("hidden"))) Class objc_lookUpClass(const char *name) {
  static _Atomic(hotswan_lookup_fn) real;
  return hotswan_scoped(name, "objc_lookUpClass", &real);
}
