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
package com.skydoves.compose.hotswan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Issue #69 (Issue 3): a reload sent to a module without HotSwan failed with Gradle's "task 'hotReloadDebug'
 * not found in project ':core_test'" and nothing else. The reporter then set "App Module Path", which does not choose
 * the reload module. The failure reason must name the setting that does ('Gradle module path') and the module to set.
 *
 * Driven through [resolveReloadFailureReason], the one production entry point every failure surface reads.
 */
class MissingReloadTaskRemedyTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun write(rel: String, content: String): File {
    val f = File(tmp.root, rel)
    f.parentFile.mkdirs()
    f.writeText(content)
    return f
  }

  /** The reporter's modules: HotSwan on `:app`, a helper app `:core_test` without it. */
  private fun reporterProject() {
    write("settings.gradle.kts", "include(\":app\")\ninclude(\":core_test\")\ninclude(\":feature:home\")")
    write("app/build.gradle.kts", "plugins {\n  id(\"com.example.convention.application.compose\")\n  alias(libs.plugins.hotswan.compiler)\n}")
    write("core_test/build.gradle.kts", "plugins {\n  alias(libs.plugins.android.application)\n}")
    write("feature/home/build.gradle.kts", "plugins { id(\"com.example.convention.library\") }")
  }

  /** Gradle's failure block as the reporter's tool window showed it. */
  private fun failure(whatWentWrong: String) =
    "FAILURE: Build failed with an exception.\n\n* What went wrong:\n$whatWentWrong\n\n* Try:\n> Run with --stacktrace.\n\nBUILD FAILED in 4s\n"

  private val reporterFailure = failure(
    "Selection failed\n  Cannot locate tasks that match ':core_test:hotReloadDebug' as task 'hotReloadDebug' not found in project ':core_test'.",
  )

  @Test fun `a reload task missing from the chosen module names the setting that chooses it, and the module to set`() {
    reporterProject()
    val why = resolveReloadFailureReason(reporterFailure, 1, tmp.root.path)
    assertTrue("Gradle's own text is kept: $why", why.contains("not found in project ':core_test'"))
    assertTrue("names the setting that chooses the module: $why", why.contains("'Gradle module path'"))
    assertTrue("names the module that applies HotSwan: $why", why.contains("HotSwan is applied in the build script of `:app`)"))
    assertTrue("says App Module Path is not that setting: $why", why.contains("'App Module Path' does not choose"))
    // The iOS-aware resolver falls through to the same reason for a failure with no `hotswan-ios:` line.
    assertTrue(resolveReloadFailureReason(reporterFailure, 1, tmp.root.path, iosInvolved = true).contains("'Gradle module path'"))
  }

  @Test fun `a module whose build script applies HotSwan is missing a variant, not HotSwan`() {
    reporterProject()
    // A remembered flavor that was renamed, or a Build Variant setting naming none: the module is right, so the module
    // path is not the remedy, and saying HotSwan is missing there would be false.
    val variantGone = failure(
      "Cannot locate tasks that match ':app:hotReloadDemoDebug' as task 'hotReloadDemoDebug' not found in project ':app'.",
    )
    val why = resolveReloadFailureReason(variantGone, 1, tmp.root.path)
    assertFalse(why, why.contains("'Gradle module path'"))
  }

  @Test fun `with no module visibly applying HotSwan the remedy still names the setting and the usual module`() {
    val why = resolveReloadFailureReason(reporterFailure, 1, tmp.root.path)
    assertTrue(why, why.contains("'Gradle module path'"))
    assertTrue(why, why.contains("for example `:app`"))
  }

  /**
   * Issue #106: a Build variant the build script does not show goes to Gradle as written. Gradle lists candidates
   * only for a name close to one (measured on 9.9.1: `hotReloadDebg` lists `hotReloadDebug`, `hotReloadQaStaging`
   * lists nothing), so the failure must name the setting the task came from.
   */
  @Test fun `a Build variant naming no variant names that setting`() {
    reporterProject()
    val far = failure("Cannot locate tasks that match ':app:hotReloadQaStaging' as task 'hotReloadQaStaging' not found in project ':app'.")
    val why = resolveReloadFailureReason(far, 1, tmp.root.path, buildVariant = "qaStaging")
    assertTrue(why, why.contains("'Build variant' setting (`qaStaging`) names none of its variants"))
    assertFalse("the module applies HotSwan in its build script: $why", why.contains("'Gradle module path'"))
    assertTrue(resolveReloadFailureReason(far, 1, tmp.root.path, iosInvolved = true, buildVariant = "qaStaging").contains("'Build variant'"))

    val near = failure(
      "Cannot locate tasks that match ':app:hotReloadDevDebg' as task 'hotReloadDevDebg' not found in project ':app'. Some candidates are: 'hotReloadDevDebug'.",
    )
    val nearWhy = resolveReloadFailureReason(near, 1, tmp.root.path, buildVariant = "devDebg")
    assertTrue("Gradle's candidates are kept: $nearWhy", nearWhy.contains("'hotReloadDevDebug'"))
    assertTrue(nearWhy, nearWhy.contains("'Build variant' setting (`devDebg`) names none of `:app`'s variants"))
  }

  @Test fun `a Build variant on a module whose script does not show HotSwan names both settings, the variant first`() {
    // The #106 reporter's app: HotSwan through a convention plugin the build script names by alias only.
    write("settings.gradle.kts", "include(\":app\")")
    write("app/build.gradle.kts", "plugins {\n  alias(libs.plugins.myorg.android.application.compose)\n}")
    val output = failure(
      "Cannot locate tasks that match ':app:hotReloadBrandUsGoogleProdDebug' as task 'hotReloadBrandUsGoogleProdDebug' not found in project ':app'.",
    )
    val why = resolveReloadFailureReason(output, 1, tmp.root.path, buildVariant = "BrandUsGoogleProdDebug")
    val variant = why.indexOf("'Build variant' setting (`BrandUsGoogleProdDebug`)")
    val module = why.indexOf("'Gradle module path'")
    assertTrue(why, variant >= 0 && module > variant)
    assertFalse("no example that is the module itself: $why", why.contains("for example `:app`"))
  }

  @Test fun `the reload passes its Build variant setting to the failure reason`() {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, "plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").takeIf { it.isFile }
      dir = dir.parentFile
    }
    val text = requireNotNull(source).readText()
    assertTrue(text.contains("resolveReloadFailureReason(output, exit, basePath, iosInvolved, settings.buildVariant)"))
  }

  @Test fun `failures that are not a missing reload task get no module remedy`() {
    reporterProject()
    val others = listOf(
      // Gradle lists the module's other reload tasks: it has HotSwan (here by propagation, which its script does not
      // show); only the variant name is wrong.
      failure("Cannot locate tasks that match ':feature:home:hotReloadDebug' as task 'hotReloadDebug' not found in project ':feature:home'. Some candidates are: 'hotReloadDemoDebug'."),
      failure("Cannot locate tasks that match ':app:hotReloadDebug' as task 'hotReloadDebug' is ambiguous in project ':app'. Candidates are: 'hotReloadDemoDebug', 'hotReloadProdDebug'."),
      failure("Cannot locate tasks that match ':shared:hotswanReloadJvmMain' as task 'hotswanReloadJvmMain' not found in project ':shared'."),
      failure("Execution failed for task ':app:compileDebugKotlin'.\n> Compilation error. See log for more details"),
    )
    for (output in others) {
      val why = resolveReloadFailureReason(output, 1, tmp.root.path)
      assertFalse("no module remedy for:\n$output\ngot: $why", why.contains("'Gradle module path'"))
    }
  }
}
