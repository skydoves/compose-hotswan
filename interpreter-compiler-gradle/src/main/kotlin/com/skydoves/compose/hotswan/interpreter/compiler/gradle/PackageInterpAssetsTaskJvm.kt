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

import com.skydoves.compose.hotswan.protocol.BaselineFileName
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Desktop counterpart of [PackageInterpAssetsTask]: packages the interpreter baseline for a KMP `jvm()`
 * compilation.
 *
 * Same inputs and the same flattened layout ([CLASSES_DIR]`/<dotted-fqn>.bytes`), but written into a
 * `processResources` input dir instead of an AGP asset dir, so the baseline ships as classpath resources
 * that [ClasspathBytesSource][com.skydoves.compose.hotswan.interpreter.runtime.ClasspathBytesSource] reads
 * with `getResourceAsStream`.
 *
 * It also writes a plain-text [INDEX_RESOURCE_PATH] index (one JVM internal name per line): a classpath
 * resource inside a jar cannot be listed, so the desktop loader enumerates the baseline from it. An empty
 * baseline still writes an empty index.
 *
 * The path constants are duplicated from `BaselineClassNaming` because the Gradle plugin must not depend
 * on the runtime; `PackageInterpAssetsTaskJvmTest` pins them to match.
 */
@CacheableTask
public abstract class PackageInterpAssetsTaskJvm : DefaultTask() {

  /** [BytecodeExtractorTask]'s output dir for this compilation (the `_INTERP` baseline). */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val interpClassDir: DirectoryProperty

  /** [SuspendLambdaShimRewriteTask.originalsOutputDir] for this compilation. */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val interpCoroutineDir: DirectoryProperty

  /**
   * [BytecodeExtractorTask.extraUserClassesOutputDir] for this compilation: the verbatim classes a reload pushes beside
   * the baseline. Only digested, and only under [compiledUntilEdited]; see [INSTALLED_DIGESTS_RESOURCE].
   */
  @get:InputFiles
  @get:Optional
  @get:PathSensitive(PathSensitivity.RELATIVE)
  public abstract val userClassesDir: DirectoryProperty

  /** Generated resources root, added to the jvm compilation's `processResources` srcDirs. */
  @get:OutputDirectory
  public abstract val outputDir: DirectoryProperty

  /**
   * The `compiledUntilEdited` option (#91) the runtime reads from [RUNTIME_OPTIONS_PATH] at launch.
   * Written only when on: off or unset (an Android library, whose app packages the choice) writes nothing, which the
   * runtime reads as off, so a build that leaves the option alone packages what it did before the option existed. Still
   * an input, so turning it off re-runs this task, which clears its output first.
   */
  @get:Input
  @get:Optional
  public abstract val compiledUntilEdited: Property<Boolean>

  @TaskAction
  internal fun pack() {
    val out = outputDir.get().asFile
    // Clean prior contents so a class that stopped being rewritten doesn't linger.
    out.listFiles()?.forEach { it.deleteRecursively() }
    val classesDir = out.resolve(CLASSES_DIR).apply { mkdirs() }

    // Sorted, so the index is deterministic and the task stays cacheable.
    val internalNames = sortedSetOf<String>()
    for (root in listOfNotNull(interpClassDir.orNull?.asFile, interpCoroutineDir.orNull?.asFile)) {
      if (!root.isDirectory) continue
      root.walkTopDown()
        .filter { it.isFile && it.name.endsWith(".class") }
        .sortedBy { it.invariantSeparatorsPath }
        .forEach { classFile ->
          val relative = classFile.relativeTo(root).invariantSeparatorsPath // e.g. com/skydoves/Foo$1.class
          // `.bytes`, not `.class`: AGP java-res merges strip `.class` resources and relocators mangle
          // them. Shortened with a hash when too long for a file system; see BaselineFileName.
          classesDir.resolve(BaselineFileName.of(relative.removeSuffix(".class"))).writeBytes(classFile.readBytes())
          internalNames.add(relative.removeSuffix(".class"))
        }
    }
    // Always written: an empty baseline yields an empty index, never a stale one.
    out.resolve(INDEX_RESOURCE_PATH).writeText(internalNames.joinToString("\n"))
    if (compiledUntilEdited.orNull == true) {
      out.resolve(RUNTIME_OPTIONS_PATH).writeText(PackageInterpAssetsTask.runtimeOptionsText(true))
      userClassesDir.orNull?.asFile?.takeIf { it.isDirectory }?.let { root ->
        PackageInterpAssetsTask.writeInstalledDigests(
          root,
          out.resolve(INSTALLED_DIGESTS_RESOURCE),
          out.resolve(INSTALLED_CODE_DIGESTS_RESOURCE),
        )
      }
    }

    logger.lifecycle(
      "[HotSwan v2] Desktop: packaged ${internalNames.size} interpreter baseline class(es) → " +
        "${classesDir.absolutePath} (+ $INDEX_RESOURCE_PATH).",
    )
  }

  internal companion object {
    /** Must match `BaselineClassNaming.CLASSES_DIR` in `:interpreter-runtime-core`. */
    const val CLASSES_DIR: String = "hotswan-v2/classes"

    /** Must match `BaselineClassNaming.INDEX_RESOURCE_PATH` in `:interpreter-runtime-core`. */
    const val INDEX_RESOURCE_PATH: String = "hotswan-v2/classes.index"

    /** Must match `CompiledUntilEdited.OPTIONS_PATH` in `:interpreter-runtime-core`. */
    const val RUNTIME_OPTIONS_PATH: String = PackageInterpAssetsTask.RUNTIME_OPTIONS_PATH

    /**
     * The install-time digests of [userClassesDir]'s classes, one fixed name per module's resources, which the desktop
     * runtime reads from every module on the classpath (`DesktopInstalledDigests`). Without them the first reload,
     * which carries the whole module, cannot tell a verbatim class it did not change from an edited one, and under
     * `compiledUntilEdited` every class would then run interpreted (#91). Must match
     * `DesktopInstalledDigests.DIGESTS_RESOURCE` in `:interpreter-runtime-core`.
     */
    const val INSTALLED_DIGESTS_RESOURCE: String =
      "${PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR}/classpath${PackageInterpAssetsTask.INSTALLED_DIGESTS_SUFFIX}"

    /** The code digests beside [INSTALLED_DIGESTS_RESOURCE]; must match `DesktopInstalledDigests.CODE_DIGESTS_RESOURCE`. */
    const val INSTALLED_CODE_DIGESTS_RESOURCE: String =
      "${PackageInterpAssetsTask.INSTALLED_DIGESTS_DIR}/classpath${PackageInterpAssetsTask.INSTALLED_CODE_DIGESTS_SUFFIX}"
  }
}
