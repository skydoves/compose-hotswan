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
package com.skydoves.compose.hotswan.interpreter.compiler.gradle

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The scoped ObjC class lookup linked into the iOS reload framework (#112).
 *
 * The behaviour test reproduces the crash's shape without Kotlin: two images define the same ObjC class, the
 * first-loaded one owns the name, and the second allocates a subclass over a by-name lookup the way
 * Kotlin/Native does for a Kotlin subclass of an ObjC class. Its oracle is class identity, read from the
 * second image's own link-time reference, so it does not depend on anything the lookup reports about itself.
 */
class IosScopedClassLookupTest {

  @get:Rule
  val tmp: TemporaryFolder = TemporaryFolder()

  private fun hasXcode(): Boolean =
    System.getProperty("os.name").startsWith("Mac") &&
      runProcess(listOf("xcrun", "--find", "clang"), timeoutSec = 30).exit == 0

  private fun sh(vararg cmd: String, env: Map<String, String> = emptyMap()): HotswanProcResult {
    val process = ProcessBuilder(*cmd).redirectErrorStream(true).apply { environment().putAll(env) }.start()
    val out = process.inputStream.bufferedReader().readText()
    return HotswanProcResult(process.waitFor(), out, "")
  }

  private fun clang(vararg args: String) {
    val result = sh("xcrun", "clang", *args)
    assertEquals("clang ${args.toList()}:\n${result.out}", 0, result.exit)
  }

  @Test
  fun `a by-name lookup from the second image answers with its own copy, and the switch turns that off`() {
    assumeTrue("needs macOS with the Xcode toolchain", hasXcode())
    val dir = tmp.newFolder("harness")
    val dup = File(dir, "dup.m").apply {
      writeText("#import <objc/NSObject.h>\n@interface Dup : NSObject @end\n@implementation Dup @end\n")
    }
    // The realization count is read before anything else touches this image's Dup: the host runtime realizes
    // an unrealized superclass inside objc_allocateClassPair, but iOS 18 refuses it (measured on an 18.2
    // simulator), so only the count can tell that the lookup itself realized the copy it returned.
    val world = File(dir, "world.m").apply {
      writeText(
        """
        #import <objc/runtime.h>
        #import <objc/NSObject.h>
        extern uintptr_t objc_debug_realized_class_generation_count;
        @interface Dup : NSObject @end
        int world_subclass(void) {
          objc_getClass("NSObject");
          uintptr_t before = objc_debug_realized_class_generation_count;
          Class byName = objc_getClass("Dup");
          int realized = objc_debug_realized_class_generation_count != before;
          Class sub = objc_allocateClassPair(byName, "DupSub", 0);
          if (sub == Nil) return 2;
          objc_registerClassPair(sub);
          if (class_getSuperclass(sub) != [Dup class]) return 1;
          return realized ? 0 : 3;
        }
        """.trimIndent(),
      )
    }
    val main = File(dir, "main.c").apply {
      writeText(
        """
        #include <dlfcn.h>
        #include <stdio.h>
        #include <objc/runtime.h>
        int main(int argc, char **argv) {
          if (!dlopen(argv[1], RTLD_NOW)) { printf("%s\n", dlerror()); return 9; }
          objc_getClass("Dup");
          void *w = dlopen(argv[2], RTLD_NOW);
          if (!w) { printf("%s\n", dlerror()); return 9; }
          return ((int (*)(void))dlsym(w, "world_subclass"))();
        }
        """.trimIndent(),
      )
    }
    val source = File(dir, HotSwanIosScopedClassLookupTask.SOURCE_NAME)
      .apply { writeText(HotSwanIosScopedClassLookupTask.bundledSource()) }
    val app = File(dir, "app.dylib").path
    val plain = File(dir, "plain.dylib").path
    val scoped = File(dir, "scoped.dylib").path
    val harness = File(dir, "harness").path
    clang("-dynamiclib", "-fobjc-arc", dup.path, "-framework", "Foundation", "-o", app)
    clang("-dynamiclib", "-fobjc-arc", dup.path, world.path, "-framework", "Foundation", "-o", plain)
    clang("-dynamiclib", "-fobjc-arc", dup.path, world.path, source.path, "-framework", "Foundation", "-o", scoped)
    clang(main.path, "-lobjc", "-o", harness)

    // 0: a subclass of this image's own copy; 1: of the app's copy; 2: the allocation was refused;
    // 3: the own copy, but the lookup returned it unrealized (the allocation is refused on iOS 18).
    assertEquals("control: without the lookup the subclass splits", 1, sh(harness, app, plain).exit)
    assertEquals(0, sh(harness, app, scoped).exit)
    assertEquals(
      "the switch must restore libobjc's answer on the same bytes",
      1,
      sh(harness, app, scoped, env = mapOf("HOTSWAN_SCOPED_CLASS_LOOKUP" to "0")).exit,
    )
    // Hidden, so nothing outside the image can bind to these definitions.
    val exported = sh("xcrun", "nm", "-gU", scoped).out
    assertTrue(exported, exported.contains("_world_subclass"))
    assertFalse(exported, exported.contains("_objc_getClass") || exported.contains("_objc_lookUpClass"))
  }

  /**
   * libobjc rejects a copy whose weakly linked superclass is missing at run time. Returning that copy instead of
   * the app's handed Kotlin/Native a class with no superclass, and allocating a subclass over it crashed.
   */
  @Test
  fun `a copy libobjc rejected for a missing weak superclass keeps libobjc's answer`() {
    assumeTrue("needs macOS with the Xcode toolchain", hasXcode())
    val dir = tmp.newFolder("weak")
    val dup = File(dir, "dup.m").apply {
      writeText("#import <objc/NSObject.h>\n@interface Dup : NSObject @end\n@implementation Dup @end\n")
    }
    val base = File(dir, "base.m").apply {
      writeText("#import <objc/NSObject.h>\n@interface Base : NSObject @end\n@implementation Base @end\n")
    }
    val world = File(dir, "world.m").apply {
      writeText(
        """
        #import <objc/runtime.h>
        #import <objc/NSObject.h>
        @interface Base : NSObject @end
        @interface Dup : Base @end
        @implementation Dup @end
        extern char own_dup __asm__("_OBJC_CLASS_${'$'}_Dup");
        int world_subclass(void) {
          Class byName = objc_getClass("Dup");
          return byName == (Class)(void *)&own_dup ? 0 : 1;
        }
        """.trimIndent(),
      )
    }
    val main = File(dir, "main.c").apply {
      writeText(
        """
        #include <dlfcn.h>
        #include <stdio.h>
        int main(int argc, char **argv) {
          if (!dlopen(argv[1], RTLD_NOW)) { printf("%s\n", dlerror()); return 9; }
          void *w = dlopen(argv[2], RTLD_NOW);
          if (!w) { printf("%s\n", dlerror()); return 9; }
          return ((int (*)(void))dlsym(w, "world_subclass"))();
        }
        """.trimIndent(),
      )
    }
    val source = File(dir, HotSwanIosScopedClassLookupTask.SOURCE_NAME)
      .apply { writeText(HotSwanIosScopedClassLookupTask.bundledSource()) }
    val libBase = File(dir, "libbase.dylib")
    val app = File(dir, "app.dylib").path
    val scoped = File(dir, "scoped.dylib").path
    val harness = File(dir, "harness").path
    clang(
      "-dynamiclib",
      base.path,
      "-framework",
      "Foundation",
      "-install_name",
      "@rpath/libbase.dylib",
      "-o",
      libBase.path,
    )
    clang("-dynamiclib", dup.path, "-framework", "Foundation", "-o", app)
    clang(
      "-dynamiclib", world.path, "-x", "c", source.path, "-L", dir.path, "-weak-lbase", "-Wl,-rpath,${dir.path}",
      "-framework", "Foundation", "-o", scoped,
    )
    clang(main.path, "-o", harness)

    // 0: the lookup answered with this image's copy; 1: with the app's.
    assertEquals("control: with its superclass present the copy is this image's", 0, sh(harness, app, scoped).exit)
    assertTrue(libBase.delete())
    assertEquals(1, sh(harness, app, scoped).exit)
  }

  private fun task(name: String): HotSwanIosScopedClassLookupTask {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
    return project.tasks.register(name, HotSwanIosScopedClassLookupTask::class.java).get().apply {
      targetName.set("iosSimulatorArm64")
      outputDir.set(tmp.newFolder("out-$name"))
    }
  }

  private fun HotSwanIosScopedClassLookupTask.fileList(): File =
    File(outputDir.get().asFile, HotSwanIosScopedClassLookupTask.FILELIST_NAME)

  @Test
  fun `the task builds a simulator object with hidden definitions and lists it for the link`() {
    assumeTrue("needs macOS with the Xcode toolchain", hasXcode())
    val task = task("scopedOk")
    task.source.set(HotSwanIosScopedClassLookupTask.bundledSource())

    task.compile()

    val obj = File(task.outputDir.get().asFile, HotSwanIosScopedClassLookupTask.OBJECT_NAME)
    assertEquals(obj.absolutePath, task.fileList().readText().trim())
    val symbols = sh("xcrun", "nm", "-m", obj.path).out
    assertTrue(symbols, symbols.contains("private external _objc_getClass"))
    assertTrue(symbols, symbols.contains("private external _objc_lookUpClass"))
    val build = sh("xcrun", "vtool", "-show-build", obj.path).out
    assertTrue(build, build.contains("IOSSIMULATOR"))
    assertTrue(HotSwanIosScopedClassLookupTask.NotDegradedLastTime().isSatisfiedBy(task))
  }

  /** A broken toolchain or source costs the fix, never the build, and the next build tries again. */
  @Test
  fun `an object that cannot be built leaves an empty file list and re-runs next time`() {
    val task = task("scopedBroken")
    task.source.set("#error this source does not compile\n")

    task.compile()

    assertEquals("", task.fileList().readText())
    assertFalse(File(task.outputDir.get().asFile, HotSwanIosScopedClassLookupTask.OBJECT_NAME).exists())
    assertFalse(HotSwanIosScopedClassLookupTask.NotDegradedLastTime().isSatisfiedBy(task))
  }

  @Test
  fun `a missing source degrades the same way`() {
    val task = task("scopedMissing")
    task.source.set("")

    task.compile()

    assertEquals("", task.fileList().readText())
    assertFalse(HotSwanIosScopedClassLookupTask.NotDegradedLastTime().isSatisfiedBy(task))
  }

  @Test
  fun `the link reads the task's file list`() {
    val dir = tmp.newFolder("scoped")
    assertEquals(
      listOf("-filelist", File(dir, HotSwanIosScopedClassLookupTask.FILELIST_NAME).absolutePath),
      HotSwanIosScopedClassLookupTask.linkerOpts(dir),
    )
  }

  /**
   * Pinned against the plugin source, since a `ProjectBuilder` project cannot carry a real K/N framework binary:
   * the reload framework's link must read the file list from the task's own directory and take the task's output
   * as an input, or the object never reaches the framework and every test above stays green.
   */
  @Test
  fun `the reload framework link is wired to the task`() {
    val code = pluginCode()
    val at = code.indexOf("fun registerIosReloadForTarget(")
    assertTrue("the reload framework registration must exist", at > 0)
    val body = code.substring(at, code.indexOf("\n  }\n", at))
    assertTrue(body.contains("task.outputDir.set(scopedDir)"))
    assertTrue(body.contains("binary.linkerOpts(HotSwanIosScopedClassLookupTask.linkerOpts(scopedDir))"))
    assertTrue(body.contains("it.inputs.files(scopedTask)"))
  }

  private fun pluginCode(): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
      "InterpreterCompilerGradlePlugin.kt"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      for (candidate in listOf(File(dir, rel), File(dir, "interpreter-compiler-gradle/$rel"))) {
        if (candidate.isFile) {
          // Comment lines dropped, so a comment quoting the wiring cannot satisfy the pin.
          return candidate.readLines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
        }
      }
      dir = dir.parentFile
    }
    error("InterpreterCompilerGradlePlugin.kt not found from user.dir=${System.getProperty("user.dir")}")
  }
}
