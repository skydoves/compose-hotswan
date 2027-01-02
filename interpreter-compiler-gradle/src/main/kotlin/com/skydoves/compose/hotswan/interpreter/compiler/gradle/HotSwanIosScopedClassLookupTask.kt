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

import org.gradle.api.DefaultTask
import org.gradle.api.Task
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Compiles `hotswan_scoped_class_lookup.c` for one iOS simulator target, for the reload framework's link only.
 *
 * The reload framework is a second Kotlin world carrying its own copy of every ObjC class its klibs ship as
 * code. The ObjC runtime answers a by-name lookup with the app's copy, and Kotlin/Native resolves a Kotlin
 * subclass's ObjC superclass by name, so on Compose Multiplatform 1.12+ a warm restart crashed with "must be a
 * kind of CMPContainerView". The object defines hidden `objc_getClass` / `objc_lookUpClass` that answer this
 * image's own lookups with its own copy (the source says how, and how to turn it off at runtime).
 *
 * The link reads the object through [FILELIST_NAME], which this task always writes: one line on success, empty
 * when the object could not be built. An empty file list links the framework as before, so a missing toolchain
 * costs the fix, never the build.
 */
@DisableCachingByDefault(because = "Compiles with the host Xcode toolchain (clang, xcrun), which is not a tracked input")
internal abstract class HotSwanIosScopedClassLookupTask : DefaultTask() {

  /** The iOS simulator target name (e.g. `iosSimulatorArm64`); selects the clang `-target` triple. */
  @get:Input
  abstract val targetName: Property<String>

  /** The C source; an input so a plugin update that changes it recompiles. */
  @get:Input
  abstract val source: Property<String>

  /** Holds the object and the [FILELIST_NAME] the link reads. */
  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty

  init {
    group = HOTSWAN_IOS_TASK_GROUP
    description = "Compiles the scoped ObjC class lookup linked into the iOS hot-reload framework (iOS simulator)."
    // A named class, not a lambda: this Spec is serialized into the configuration cache entry.
    outputs.upToDateWhen(NotDegradedLastTime())
  }

  @TaskAction
  internal fun compile() {
    val outDir = outputDir.get().asFile.apply { mkdirs() }
    val obj = File(outDir, OBJECT_NAME).apply { delete() }
    val fileList = File(outDir, FILELIST_NAME)
    val degraded = build(obj)
    if (degraded == null) {
      fileList.writeText(obj.absolutePath + "\n")
      return
    }
    fileList.writeText("")
    // One line: the IDE echoes only build output lines that carry "HotSwan".
    logger.lifecycle(
      "HotSwan iOS: the reload framework links without its scoped ObjC class lookup (${degraded.reason}). Your " +
        "app is unaffected and reloads still run, but a full reload of an app on Compose Multiplatform 1.12 or " +
        "newer can crash with \"must be a kind of CMPContainerView\". ${degraded.remedy} HotSwan re-runs this " +
        "step until it succeeds.",
    )
  }

  private class Degraded(val reason: String, val remedy: String)

  /** Returns `null` once [obj] is built, or why it could not be and what fixes that. */
  private fun build(obj: File): Degraded? {
    if (source.get().isBlank()) {
      return Degraded(
        "its source is missing from the HotSwan Gradle plugin jar",
        "Refresh the plugin (`--refresh-dependencies`) and report this if it persists.",
      )
    }
    val sdkPath = runProcess(listOf("xcrun", "--sdk", "iphonesimulator", "--show-sdk-path"), timeoutSec = 30)
      .takeIf { it.exit == 0 }?.out?.trim()?.takeIf { it.isNotEmpty() }
      ?: return Degraded(
        "xcrun found no iOS simulator SDK",
        "Select a full Xcode with the iOS simulator platform (`sudo xcode-select -s /Applications/Xcode.app`); " +
          "the Command Line Tools alone have no simulator SDK.",
      )
    val src = File(temporaryDir, SOURCE_NAME).apply { writeText(source.get()) }
    // Through xcrun, so the compiler comes from the same selected Xcode as the SDK, not from whatever clang is on PATH.
    val result = runProcess(
      listOf(
        "xcrun", "clang", "-x", "c", "-c", "-O2",
        "-target", simulatorTargetTriple(targetName.get()),
        "-isysroot", sdkPath,
        "-o", obj.absolutePath,
        src.absolutePath,
      ),
      timeoutSec = 120,
    )
    if (result.exit == 0 && obj.isFile) return null
    obj.delete()
    val output = (result.out + " " + result.err).replace(Regex("\\s+"), " ").trim().takeLast(400)
    return Degraded(
      "clang exit ${result.exit}: $output",
      "Check that `xcrun clang` runs in this shell with a full Xcode selected, and report this message if it does.",
    )
  }

  /**
   * Forces a re-run after a degraded run: the remedy (installing the toolchain) changes no declared input,
   * so Gradle alone would keep answering UP-TO-DATE with the empty file list.
   */
  internal class NotDegradedLastTime : Spec<Task> {
    override fun isSatisfiedBy(task: Task): Boolean {
      val outDir = (task as HotSwanIosScopedClassLookupTask).outputDir.get().asFile
      return File(outDir, OBJECT_NAME).isFile && File(outDir, FILELIST_NAME).readTextOrEmpty().isNotBlank()
    }
  }

  internal companion object {
    const val SOURCE_NAME: String = "hotswan_scoped_class_lookup.c"
    const val OBJECT_NAME: String = "hotswan_scoped_class_lookup.o"
    const val FILELIST_NAME: String = "objects.filelist"

    /** The C source shipped in this plugin's jar, empty if it is missing (the task then says so). */
    fun bundledSource(): String =
      HotSwanIosScopedClassLookupTask::class.java.getResource(SOURCE_NAME)?.readText().orEmpty()

    /** The linker options that read the task's file list from [outputDir]. */
    fun linkerOpts(outputDir: File): List<String> = listOf("-filelist", File(outputDir, FILELIST_NAME).absolutePath)

    private fun File.readTextOrEmpty(): String = if (isFile) readText() else ""
  }
}
