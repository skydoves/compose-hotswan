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

import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * An app on Compose Multiplatform 1.13 keeps its Xcode build and its reload delta tier (#94).
 *
 * CMP 1.13 renamed `ui-uikit-cinterop-utils` to `ui-uikit-cinterop-objcUtils`. The HotSwan iOS runtime, built against
 * 1.11, still names the old klib in its manifest `depends`, which records every library it was compiled against, while
 * importing nothing from it. The closure check read that name as a requirement and turned the tier off, leaving no cache
 * root, and the packaging step that finalizes `embedAndSignAppleFrameworkForXcode` declared that root a required
 * `@InputDirectory`, so Gradle's validation failed the Xcode build before the step could take its own tier-off path.
 */
class IosCmp113ClosureTest {

  @get:Rule val tmp = TemporaryFolder()

  // ── The packaging step under Gradle's own validation ───────────────────────────────────────────────

  /**
   * A real nested build, because the defect was Gradle's input validation, which a task action called directly never
   * meets. On main this build failed with "property 'cacheRoot' specifies directory ... which doesn't exist".
   */
  @Test fun `a missing cache root takes the named tier-off in a real build instead of failing validation`() {
    val dir = tmp.newFolder("xcode-build")
    val products = File(dir, "products").apply { mkdirs() }
    File(products, "Demo.app").mkdirs()
    val classpath = pluginClasspath().joinToString(", ") { "'${it.invariantSeparatorsPath}'" }
    File(dir, "settings.gradle").writeText("rootProject.name = 'cmp113'\n")
    File(dir, "build.gradle").writeText(
      """
      buildscript { dependencies { classpath files($classpath) } }
      tasks.register('pkg', com.skydoves.compose.hotswan.interpreter.compiler.gradle.HotSwanIosDynamicCachePackageTask) {
        cacheRoot.set(layout.buildDirectory.dir('hotswan-ios-dyncache/iosSimulatorArm64'))
        frameworkDirectory.set(layout.buildDirectory.dir('bin/iosSimulatorArm64/debugFramework/Shared.framework'))
        buildEnvironment.put('BUILT_PRODUCTS_DIR', '${products.invariantSeparatorsPath}')
        buildEnvironment.put('WRAPPER_NAME', 'Demo.app')
        buildEnvironment.put('PLATFORM_NAME', 'iphonesimulator')
        buildEnvironment.put('SDK_NAME', 'iphonesimulator26.0')
        buildEnvironment.put('CONFIGURATION', 'Debug')
      }
      """.trimIndent(),
    )
    val result = GradleRunner.create().withProjectDir(dir).withArguments("pkg", "--stacktrace").forwardOutput().build()
    assertEquals(TaskOutcome.SUCCESS, result.task(":pkg")?.outcome)
    assertTrue(result.output, "the reload delta tier is OFF for this build — no dynamic cache dylibs" in result.output)
    assertFalse(result.output, "doesn't exist" in result.output)
  }

  @Test fun `a missing cache root or framework is a named tier-off, and a failure only when the task was asked for`() {
    val withCaches = tmp.newFolder("cache")
    File(withCaches, "deps/lib/bin/liblib.dylib").apply { parentFile.mkdirs() }.writeBytes(ByteArray(16))
    val bundle = File(tmp.newFolder("products"), "Demo.app").apply { mkdirs() }
    fun task(byName: Boolean, cacheRoot: File) = ProjectBuilder.builder().withProjectDir(tmp.newFolder()).build()
      .tasks.register("pkg", HotSwanIosDynamicCachePackageTask::class.java).get().apply {
        this.cacheRoot.set(cacheRoot)
        frameworkDirectory.set(File(tmp.root, "never-linked/Shared.framework"))
        requestedByName.set(byName)
        buildEnvironment.set(
          mapOf("WRAPPER_NAME" to "Demo.app", "BUILT_PRODUCTS_DIR" to bundle.parentFile.path, "PLATFORM_NAME" to "iphonesimulator", "CONFIGURATION" to "Debug"),
        )
      }
    for ((cacheRoot, why) in listOf(File(tmp.root, "never-built") to "the closure was not built", withCaches to "was not linked in this build")) {
      assertNull("$why: a finalizer skips", runCatching { task(byName = false, cacheRoot).packageBundle() }.exceptionOrNull())
      val thrown = runCatching { task(byName = true, cacheRoot).packageBundle() }.exceptionOrNull()
      assertTrue("$why: asked by name, it fails and says why: $thrown", thrown is GradleException && why in thrown.message.orEmpty())
    }
  }

  // ── The closure: a recorded name is not a used library ───────────────────────────────────────────────

  @Test fun `a dependency the library only records is no longer a refusal`() {
    val f = cmp113Closure(runtimeImports = listOf("androidx.compose.ui.uikit/LocalUIView|{}LocalUIView[0]") + BUILTIN_IMPORTS)
    // Before #94 this threw IosDynamicCacheUnavailable naming `ui-uikit-cinterop-utils`.
    val logged = mutableListOf<String>()
    f.driver(info = { logged += it })
    assertTrue(logged.toString(), logged.any { "$RUNTIME names $OLD_CINTEROP" in it && "imports nothing from" in it })
  }

  @Test fun `a dependency the library really uses is still refused, and named`() {
    val f = cmp113Closure(
      runtimeImports = listOf("kotlinx.serialization.json/Json|null[0]") + BUILTIN_IMPORTS,
      extraRuntimeDepends = listOf(SERIALIZATION_JSON),
    )
    val reason = refusal { f.driver() }
    assertTrue(reason, "$RUNTIME needs" in reason && SERIALIZATION_JSON in reason)
    assertTrue("a leaf module's wording outside the app module: $reason", "expected outside the app module" in reason)
    val inApp = refusal { f.driver(linksFramework = true) }
    assertFalse("the module that links the framework is not a leaf: $inApp", "expected outside the app module" in inApp)
    assertTrue(inApp, "links the iOS framework" in inApp && "Add the library that provides those packages to this module's iOS dependencies" in inApp)
    assertTrue("the refusal names what nothing provides: $inApp", "imports from kotlinx.serialization.json, which nothing it depends on declares" in inApp)
    assertTrue(inApp, "full reload" in inApp && "ordinary build is unaffected" in inApp)
  }

  /**
   * Only the packages of the library's own dependencies count, the `-l` set konanc caches it with: not its own, and not
   * those of a library elsewhere in the closure that it does not depend on.
   */
  @Test fun `a package declared only by the library itself or by a library it does not depend on is not provided`() {
    val own = cmp113Closure(runtimeImports = listOf("com.skydoves.compose.hotswan.ios/Shared|null[0]") + BUILTIN_IMPORTS)
    assertTrue(refusal { own.driver() }.contains("imports from com.skydoves.compose.hotswan.ios"))
    val unrelated = cmp113Closure(
      runtimeImports = listOf("demo.unrelated/Thing|null[0]") + BUILTIN_IMPORTS,
      unrelatedPackage = "demo.unrelated",
    )
    assertTrue(refusal { unrelated.driver() }.contains("imports from demo.unrelated"))
  }

  @Test fun `an unreadable import list keeps the refusal`() {
    val f = cmp113Closure(runtimeImports = null)
    assertTrue(OLD_CINTEROP in refusal { f.driver() })
  }

  @Test fun `the dump is read only when its count matches, in both command names`() {
    val dump = "// Declared signatures: 1\nx/A|null[0]\n\n// Imported signatures: 3\nkotlin/Any|null[0]\n/Root|null[0]\nandroidx.compose.runtime/Composer|null[0]\n"
    assertEquals(setOf("kotlin", "", "androidx.compose.runtime"), IosKlibImports.parseImportedPackages(dump))
    assertNull("a count that does not match is a shape this reader does not know", IosKlibImports.parseImportedPackages(dump.replace(": 3", ": 4")))
    assertNull(IosKlibImports.parseImportedPackages("error: Unknown command: dump-signatures"))
    // Kotlin 2.5 renamed the command; the reader tries the new name, then the old one.
    val home = tmp.newFolder("konan-home")
    File(home, "bin/klib").apply { parentFile.mkdirs() }.apply {
      writeText("#!/bin/sh\n")
      setExecutable(true)
    }
    val asked = mutableListOf<String>()
    val packages = IosKlibImports.importedPackages(home, tmp.newFile("lib.klib")) { command ->
      asked += command[1]
      if (command[1] == "dump-ir-signatures") ToolResult(0, dump) else ToolResult(1, "error: Unknown command: ${command[1]}")
    }
    assertEquals(listOf("dump-signatures", "dump-ir-signatures"), asked)
    assertEquals(setOf("kotlin", "", "androidx.compose.runtime"), packages)
    assertNull("no tool, no answer", IosKlibImports.importedPackages(tmp.newFolder("no-tool"), tmp.newFile("other.klib")))
  }

  @Test fun `a klib's declared packages are its linkdata package directories, in both shapes`() {
    // The root package's directory is `root_package`, as Kotlin's `KlibMetadataComponentLayout` names it.
    val zip = zipKlib("zip.klib", "a:zip", emptyList(), listOf("androidx.compose.ui.uikit.utils", ""))
    val dir = File(tmp.root, "dir-klib").apply { File(this, "default/linkdata/package_platform.UIKit").mkdirs() }
    assertEquals(setOf("androidx.compose.ui.uikit.utils", ""), IosKlibClosure.declaredPackagesOf(zip))
    assertEquals(setOf("platform.UIKit"), IosKlibClosure.declaredPackagesOf(dir))
  }

  // ── Fixtures ───────────────────────────────────────────────────────────────────────────────────────────

  private class Fixture(val app: File, val libraries: Set<File>, val konanHome: File, val tmp: TemporaryFolder) {
    fun driver(linksFramework: Boolean = false, info: (String) -> Unit = {}) = iosDynamicCacheDriver(
      appKlibFiles = setOf(app),
      klibFiles = libraries,
      cacheRoot = tmp.newFolder(),
      targetName = "iosSimulatorArm64",
      stubFrameworkDir = null,
      konanHome = konanHome,
      backendThreads = null,
      archiveExtractRoot = tmp.newFolder(),
      info = info,
      log = {},
      linksFramework = linksFramework,
    )
  }

  /**
   * The CMP 1.13 shape: the app depends on the runtime and on `ui-uikit`, whose cinterop klib now has the new name and
   * the same package; the runtime's manifest still names the old one. A stand-in `klib` tool prints [runtimeImports]
   * as the runtime's imported signatures, or fails when it is `null`.
   */
  private fun cmp113Closure(
    runtimeImports: List<String>?,
    extraRuntimeDepends: List<String> = emptyList(),
    unrelatedPackage: String? = null,
  ): Fixture {
    val cinterop = zipKlib("objcUtils.klib", NEW_CINTEROP, listOf("stdlib"), listOf("androidx.compose.ui.uikit.utils"))
    val uikit = zipKlib("ui-uikit.klib", UIKIT, listOf("stdlib", NEW_CINTEROP), listOf("androidx.compose.ui.uikit"))
    val stdlib = zipKlib("stdlib.klib", "stdlib", emptyList(), listOf("kotlin"))
    val runtime = zipKlib("runtime.klib", RUNTIME, listOf("stdlib", UIKIT, OLD_CINTEROP) + extraRuntimeDepends, listOf("com.skydoves.compose.hotswan.ios"))
    // A library the app has and the runtime does not depend on.
    val unrelated = zipKlib("unrelated.klib", "demo:unrelated", listOf("stdlib"), listOfNotNull(unrelatedPackage))
    val app = zipKlib("app.klib", "demo:app", listOf("stdlib", RUNTIME, UIKIT, "demo:unrelated"), listOf("demo.app"))
    val home = tmp.newFolder()
    val dump = File(home, "runtime-dump.txt")
    if (runtimeImports != null) {
      dump.writeText("// Declared signatures: 0\n\n// Imported signatures: ${runtimeImports.size}\n" + runtimeImports.joinToString("\n") + "\n")
    }
    File(home, "bin/klib").apply { parentFile.mkdirs() }.writeText(
      "#!/bin/sh\n[ \"$1\" = dump-signatures ] || exit 1\ncase \"$2\" in *runtime.klib) cat '${dump.path}' ;; *) exit 1 ;; esac\n",
    )
    File(home, "bin/klib").setExecutable(true)
    return Fixture(app, setOf(stdlib, cinterop, uikit, runtime, unrelated), home, tmp)
  }

  private fun refusal(block: () -> Unit): String {
    val thrown = runCatching(block).exceptionOrNull()
    assertTrue("expected the skippable refusal, got $thrown", thrown is IosDynamicCacheUnavailable)
    return (thrown as IosDynamicCacheUnavailable).reason
  }

  private fun zipKlib(name: String, uniqueName: String, depends: List<String>, packages: List<String>): File {
    val file = File(tmp.root, name)
    ZipOutputStream(file.outputStream()).use { zip ->
      zip.putNextEntry(ZipEntry("default/manifest"))
      zip.write(("unique_name=${uniqueName.replace(":", "\\:")}\ndepends=" + depends.joinToString(" ") { it.replace(":", "\\:") } + "\n").toByteArray())
      zip.closeEntry()
      for (p in packages) {
        zip.putNextEntry(ZipEntry(if (p.isEmpty()) "default/linkdata/root_package/" else "default/linkdata/package_$p/"))
        zip.closeEntry()
      }
    }
    return file
  }

  /** The plugin's own runtime classpath, as `java-gradle-plugin` hands it to TestKit. */
  private fun pluginClasspath(): List<File> {
    val metadata = javaClass.classLoader.getResourceAsStream("plugin-under-test-metadata.properties")
      ?: error("plugin-under-test-metadata.properties is not on the test classpath")
    val cp = metadata.use { Properties().apply { load(it) } }.getProperty("implementation-classpath")
    return cp.split(File.pathSeparator).filter { it.isNotBlank() }.map(::File)
  }

  private companion object {
    const val RUNTIME = "com.github.skydoves.compose.hotswan:interpreter-runtime-ios"
    const val UIKIT = "org.jetbrains.compose.ui:ui-uikit"
    const val OLD_CINTEROP = "org.jetbrains.compose.ui:ui-uikit-cinterop-utils"
    const val NEW_CINTEROP = "org.jetbrains.compose.ui:ui-uikit-cinterop-objcUtils"
    const val SERIALIZATION_JSON = "org.jetbrains.kotlinx:kotlinx-serialization-json"

    /** What every Kotlin/Native library imports from packages no klib declares. */
    val BUILTIN_IMPORTS = listOf("kotlin/Any|null[0]", "kotlin.internal.ir/EQEQ|EQEQ(kotlin.Any?;kotlin.Any?){}[0]", "cnames.structs/__sFILE|null[0]")
  }
}
