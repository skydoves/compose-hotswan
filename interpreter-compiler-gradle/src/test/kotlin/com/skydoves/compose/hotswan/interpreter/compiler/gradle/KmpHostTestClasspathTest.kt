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

import org.gradle.api.Project
import org.gradle.api.artifacts.Dependency
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #80: with HotSwan applied to the app module, every Compose library on
 * `com.android.kotlin.multiplatform.library` lost its `commonMain` dependencies from the host-test compile classpath,
 * and `compileAndroidHostTest` failed ("Unresolved reference", or "The Compose Compiler requires the Compose Runtime to
 * be on the class path").
 *
 * AGP-KMP fills that classpath from the main compilation lazily (`addAllLater`), and Gradle keeps what the provider
 * returns the first time anything reads the set. HotSwan read every configuration's dependencies at the library's
 * `afterEvaluate`, before the Kotlin plugin links `androidMain` to `commonMain`, so the copy was taken while the main
 * compilation had no dependency yet.
 *
 * AGP and the Kotlin plugin are not on this test's classpath, so the configurations are the ones AGP 9.1.1 and Kotlin
 * 2.4.10 create, wired the way they wire them. A real host-test compile is run by `scripts/isolated-projects-check.sh`.
 */
class KmpHostTestClasspathTest {

  private class Library(val project: Project, val hostTestDependencies: List<String>)

  /** An AGP-KMP library through its evaluation and the Kotlin plugin's late `commonMain` link, with or without HotSwan. */
  private fun library(hotswan: Boolean, tasks: List<String>, declare: (Project) -> Unit = {}): Library {
    val dir = kotlin.io.path.createTempDirectory("kmp-host-test").toFile().apply { deleteOnExit() }
    val lib = ProjectBuilder.builder().withName("lib").withProjectDir(dir).build()
    lib.gradle.startParameter.setTaskNames(tasks)
    lib.pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
    // Buckets are neither resolvable nor consumable, as the Kotlin plugin and AGP create them.
    fun bucket(name: String) = lib.configurations.create(name) {
      it.isCanBeResolved = false
      it.isCanBeConsumed = false
    }
    val commonMain = bucket("commonMainImplementation")
    val androidMain = bucket("androidMainImplementation")
    // The main compilation's `implementation`: it extends `androidMainImplementation` from the start, and
    // `commonMainImplementation` only once the Kotlin plugin finalises the source-set hierarchy, after `afterEvaluate`.
    val mainImplementation = bucket("androidCompilationImplementation").apply { extendsFrom(androidMain) }
    // A bucket nothing below reads, so a dependency declared on it is realized only by whoever reads it.
    bucket("debugImplementation")
    // AGP-KMP's association of `hostTest` with `main` (`KotlinMultiplatformAndroidCompilationFactory`): the module's
    // own main classes, declared at once, and the main compilation's dependencies, added lazily. With the set empty
    // but for the lazy part, a read of it stops at `isEmpty()` and realizes nothing, which is not the real build.
    val hostTest = lib.configurations.create("androidHostTestCompileClasspath")
    lib.dependencies.add(hostTest.name, lib)
    hostTest.dependencies.addAllLater(
      lib.objects.listProperty(Dependency::class.java).apply {
        set(lib.provider { mainImplementation.allDependencies.toList() })
      },
    )
    lib.dependencies.add(commonMain.name, "org.jetbrains.compose.runtime:runtime:1.11.1")
    declare(lib)
    lib.pluginManager.apply("com.android.kotlin.multiplatform.library")
    // `apply` stops at the AGP-typed callback (AGP is compileOnly here); the runtime decision runs at evaluation.
    if (hotswan) runCatching { InterpreterCompilerGradlePlugin().apply(lib) }
    runCatching { (lib as ProjectInternal).evaluate() }
    mainImplementation.extendsFrom(commonMain)
    return Library(lib, hostTest.dependencies.map { "${it.group}:${it.name}" })
  }

  private fun reachedRuntimeDecision(lib: Project): Boolean =
    (
      InterpreterCompilerGradlePlugin.recordedKmpLibraries(lib, InterpreterCompilerGradlePlugin.KMP_LIBRARIES_PLAIN_KEY) +
        InterpreterCompilerGradlePlugin.recordedKmpLibraries(lib, InterpreterCompilerGradlePlugin.KMP_LIBRARIES_INSTRUMENTED_KEY)
      ).isNotEmpty()

  @Test
  fun `the host tests keep the main compilation's dependencies`() {
    // The library is plain in a host-test build and instrumented in a debug one; neither may change the copy.
    for (tasks in listOf(listOf(":lib:compileAndroidHostTest"), listOf(":androidApp:assembleDebug"))) {
      val lib = library(hotswan = true, tasks = tasks)
      assertTrue("HotSwan never reached its runtime decision for $tasks, so nothing was checked", reachedRuntimeDecision(lib.project))
      assertTrue(
        "$tasks: the host-test classpath lost commonMain's dependencies: ${lib.hostTestDependencies}",
        "org.jetbrains.compose.runtime:runtime" in lib.hostTestDependencies,
      )
    }
  }

  /** The control: without HotSwan the configurations above give the host tests `commonMain`'s dependencies. */
  @Test
  fun `without HotSwan the modelled association copies commonMain's dependencies`() {
    val lib = library(hotswan = false, tasks = listOf(":lib:compileAndroidHostTest"))
    assertTrue("${lib.hostTestDependencies}", "org.jetbrains.compose.runtime:runtime" in lib.hostTestDependencies)
    assertEquals("the module itself and commonMain's dependency: ${lib.hostTestDependencies}", 2, lib.hostTestDependencies.size)
  }

  /** Reading without realizing must still see a runtime the module declares itself, or HotSwan adds a second one. */
  @Test
  fun `a runtime the module declares itself is still seen`() {
    /** Every `interpreter-runtime` declared on a bucket, as `<configuration> <version>`. */
    fun runtimes(declare: (Project) -> Unit): List<String> {
      val lib = library(hotswan = true, tasks = listOf(":androidApp:assembleDebug"), declare = declare)
      assertTrue("HotSwan never reached its runtime decision", reachedRuntimeDecision(lib.project))
      return lib.project.configurations.filter { !it.isCanBeResolved }.flatMap { config ->
        config.dependencies.filter { it.name == "interpreter-runtime" }.map { "${config.name} ${it.version}" }
      }
    }
    // The control: with nothing declared, this build adds HotSwan's runtime, so the rows below can tell a skip.
    assertEquals(listOf("androidMainImplementation"), runtimes {}.map { it.substringBefore(' ') })
    val coordinates = "com.github.skydoves.compose.hotswan:interpreter-runtime:0.0.1-own"
    val own = runtimes { it.dependencies.add("androidMainImplementation", coordinates) }
    assertEquals("HotSwan added its runtime beside the module's own", listOf("androidMainImplementation 0.0.1-own"), own)
    // A version-catalog accessor (`debugImplementation(libs.…)`) is a provider, which Gradle adds lazily (`addLater`).
    val catalog = runtimes { it.dependencies.add("debugImplementation", it.provider { coordinates }) }
    assertEquals("HotSwan added its runtime beside one declared from a catalog", listOf("debugImplementation 0.0.1-own"), catalog)
  }
}
