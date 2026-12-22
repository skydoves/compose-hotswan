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

import com.skydoves.compose.hotswan.interpreter.runtime.CompiledUntilEdited
import com.skydoves.compose.hotswan.interpreter.runtime.InternalHotSwanApi
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The `compiledUntilEdited` option (#91) reaches the runtime through a file the build packages: the Android
 * app's assets and each desktop module's resources, at the path the runtime reads (`CompiledUntilEdited.OPTIONS_PATH`).
 */
class CompiledUntilEditedPackagingTest {

  @get:Rule val tmp = TemporaryFolder()

  // Must stay what `CompiledUntilEdited.packagedValue` reads; `CompiledUntilEditedTest` pins that side.
  private val expectedOn = "# Written by HotSwan's Gradle plugin; read once when the app starts.\n" +
    "compiledUntilEdited=true\n"

  @Test fun `the app's packaging writes the option where the runtime reads it`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("app")).build()
    val out = tmp.newFolder("out")
    val task = project.tasks.register("packageDebugInterpAssets", PackageInterpAssetsTask::class.java).get()
    task.outputDir.set(out)
    task.compiledUntilEdited.set(true)
    task.pack()
    assertEquals("hotswan-v2/runtime-options.properties", PackageInterpAssetsTask.RUNTIME_OPTIONS_PATH)
    assertEquals(expectedOn, out.resolve(PackageInterpAssetsTask.RUNTIME_OPTIONS_PATH).readText())

    // Off writes nothing, so a build that leaves the option alone packages what it did before the option existed; a
    // flip back clears what the last run wrote.
    task.compiledUntilEdited.set(false)
    task.pack()
    assertFalse(out.resolve(PackageInterpAssetsTask.RUNTIME_OPTIONS_PATH).exists())
  }

  @OptIn(InternalHotSwanApi::class)
  @Test
  fun `the runtime reads a missing file as off`() {
    assertEquals(null, CompiledUntilEdited.packagedValue(""))
  }

  /** Both sides of the file in one place: the path the runtime opens and the text it parses. */
  @OptIn(InternalHotSwanApi::class)
  @Test
  fun `the runtime reads the file at the path and in the form the plugin writes it`() {
    assertEquals(CompiledUntilEdited.OPTIONS_PATH, PackageInterpAssetsTask.RUNTIME_OPTIONS_PATH)
    assertEquals(true, CompiledUntilEdited.packagedValue(PackageInterpAssetsTask.runtimeOptionsText(true)))
    assertEquals(false, CompiledUntilEdited.packagedValue(PackageInterpAssetsTask.runtimeOptionsText(false)))
  }

  @Test fun `a library's packaging, which leaves it unset, writes nothing`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("lib")).build()
    val out = tmp.newFolder("out")
    val task = project.tasks.register("packageDebugInterpAssets", PackageInterpAssetsTask::class.java).get()
    task.outputDir.set(out)
    task.pack()
    assertFalse(out.resolve(PackageInterpAssetsTask.RUNTIME_OPTIONS_PATH).exists())
  }

  @Test fun `a desktop module's packaging writes it into its resources`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("desktop")).build()
    val out = tmp.newFolder("out")
    val task = project.tasks.register("packageJvmMainInterpAssets", PackageInterpAssetsTaskJvm::class.java).get()
    task.outputDir.set(out)
    task.compiledUntilEdited.set(true)
    task.pack()
    assertEquals(PackageInterpAssetsTask.RUNTIME_OPTIONS_PATH, PackageInterpAssetsTaskJvm.RUNTIME_OPTIONS_PATH)
    assertEquals(expectedOn, out.resolve(PackageInterpAssetsTaskJvm.RUNTIME_OPTIONS_PATH).readText())

    task.compiledUntilEdited.set(false)
    task.pack()
    assertFalse(out.resolve(PackageInterpAssetsTaskJvm.RUNTIME_OPTIONS_PATH).exists())
  }

  /**
   * A desktop build has no APK digest index, so with the option on each module also packages its verbatim classes'
   * install-time digests, at the path `DesktopInstalledDigestsTest` reads them from. Off, it packages none.
   */
  @Test fun `a desktop module's packaging writes its verbatim classes' digests only when the option is on`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("desktop-digests")).build()
    val internalName = CompiledUntilEditedPackagingTest::class.java.name.replace('.', '/')
    val bytes = requireNotNull(javaClass.getResourceAsStream("/$internalName.class")).use { it.readBytes() }
    val user = tmp.newFolder("user").apply { resolve("$internalName.class").apply { parentFile.mkdirs() }.writeBytes(bytes) }
    val out = tmp.newFolder("out")
    val task = project.tasks.register("packageJvmMainInterpAssets", PackageInterpAssetsTaskJvm::class.java).get()
    task.outputDir.set(out)
    task.userClassesDir.set(user)
    task.compiledUntilEdited.set(true)
    task.pack()
    assertEquals("hotswan-v2/installed-digests/classpath.sha256", PackageInterpAssetsTaskJvm.INSTALLED_DIGESTS_RESOURCE)
    assertEquals("hotswan-v2/installed-digests/classpath.code", PackageInterpAssetsTaskJvm.INSTALLED_CODE_DIGESTS_RESOURCE)
    val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    assertEquals("$internalName $sha", out.resolve(PackageInterpAssetsTaskJvm.INSTALLED_DIGESTS_RESOURCE).readText())
    assertEquals(
      "$internalName ${com.skydoves.compose.hotswan.protocol.ClassCodeDigest.of(bytes)}",
      out.resolve(PackageInterpAssetsTaskJvm.INSTALLED_CODE_DIGESTS_RESOURCE).readText(),
    )

    task.compiledUntilEdited.set(false)
    task.pack()
    assertFalse(out.resolve(PackageInterpAssetsTaskJvm.INSTALLED_DIGESTS_RESOURCE).exists())
    assertFalse(out.resolve(PackageInterpAssetsTaskJvm.INSTALLED_CODE_DIGESTS_RESOURCE).exists())
  }

  /** The option is an input of both tasks, so turning it off re-runs them instead of keeping the last run's file. */
  @Test fun `the option is a task input on both platforms`() {
    val project = ProjectBuilder.builder().withProjectDir(tmp.newFolder("inputs")).build()
    val android = project.tasks.register("packageDebugInterpAssets", PackageInterpAssetsTask::class.java).get()
    val desktop = project.tasks.register("packageJvmMainInterpAssets", PackageInterpAssetsTaskJvm::class.java).get()
    for ((task, option) in listOf(android to android.compiledUntilEdited, desktop to desktop.compiledUntilEdited)) {
      option.set(false)
      assertEquals(false, task.inputs.properties["compiledUntilEdited"])
      option.set(true)
      assertEquals(true, task.inputs.properties["compiledUntilEdited"])
    }
  }

  @Test fun `the option is off unless the build or the Gradle property turns it on`() {
    val plain = ProjectBuilder.builder().withProjectDir(tmp.newFolder("plain")).build()
    InterpreterCompilerGradlePlugin().apply(plain)
    assertEquals(false, plain.extensions.getByType(InterpreterExtension::class.java).compiledUntilEdited.get())

    val dir = tmp.newFolder("opted")
    dir.resolve("gradle.properties").writeText("hotswan.compiledUntilEdited=true\n")
    val opted = ProjectBuilder.builder().withProjectDir(dir).build()
    InterpreterCompilerGradlePlugin().apply(opted)
    assertEquals(true, opted.extensions.getByType(InterpreterExtension::class.java).compiledUntilEdited.get())
  }
}
