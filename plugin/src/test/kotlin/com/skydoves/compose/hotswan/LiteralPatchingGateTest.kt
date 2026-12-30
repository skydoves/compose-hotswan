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

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The literal fast path's gate ([literalPatchingKnownIn]) for a build whose scripts never name HotSwan: a
 * `build-logic` convention plugin applies it, so neither the app's nor the library's script says so, and the gate
 * stayed closed although the compiler wrapped the library's literals. Gradle's own answer ([GradleDiscovery]) opens it
 * there, and closes it for an opt-out no script shows.
 *
 * `null` is "only Gradle can tell": the IDE asks it then, and only for a literal-only edit.
 */
class LiteralPatchingGateTest {

  @get:Rule val tmp = TemporaryFolder()

  private lateinit var root: File
  private lateinit var userHome: File
  private var projects = 0

  /** The issue's layout: HotSwan comes from `build-logic`, `:feature:browse:ui` is a Compose library. */
  private fun project(libraryScript: String = "plugins {\n  alias(libs.plugins.myorg.android.library)\n}\n"): File {
    root = tmp.newFolder("project${projects}")
    userHome = tmp.newFolder("gradle-home${projects++}")
    File(root, "settings.gradle.kts").writeText("pluginManagement { includeBuild(\"build-logic\") }\ninclude(\":app\", \":feature:browse:ui\")\n")
    File(root, "app").mkdirs()
    File(root, "app/build.gradle.kts").writeText("plugins {\n  alias(libs.plugins.myorg.android.application)\n}\n")
    File(root, "build-logic/convention/src/main/kotlin").mkdirs()
    File(root, "build-logic/convention/src/main/kotlin/AndroidLibraryConventionPlugin.kt")
      .writeText("class AndroidLibraryConventionPlugin : Plugin<Project> {\n  override fun apply(target: Project) {\n    target.pluginManager.apply(\"com.github.skydoves.compose.hotswan.compiler\")\n  }\n}\n")
    val lib = File(root, "feature/browse/ui").apply { mkdirs() }
    File(lib, "build.gradle.kts").writeText(libraryScript)
    val src = File(lib, "src/main/kotlin/demo").apply { mkdirs() }
    return File(src, "BrowseScreen.kt").apply { writeText("@Composable\nfun BrowseScreen() { Box(Modifier.padding(12.dp)) }\n") }
  }

  private val named = "plugins {\n  id(\"com.github.skydoves.compose.hotswan.compiler\")\n}\n"

  /**
   * What `discovery.init.gradle` reports for the layout, with the library's HotSwan, `literalPatching` and reload tasks
   * (`hotReloadDebug` where a debug compile is instrumented) as given.
   */
  private fun gradleSays(
    hotswan: Boolean = true,
    literalPatching: Boolean? = true,
    libraryListed: Boolean = true,
    error: String? = null,
    libraryTasks: List<String> = listOf("hotReloadDebug"),
    libraryPlugins: List<String> = listOf("com.android.library"),
    dir: File = root,
  ): List<DiscoveredModule> {
    fun quoted(values: List<String>) = values.joinToString(",") { "\"$it\"" }
    fun module(path: String, dir: String, plugins: List<String>, tasks: List<String>, literal: Boolean?) =
      """{"path":"$path","dir":"$dir","plugins":[${quoted(plugins)}],"tasks":[${quoted(tasks)}]""" +
        (if (literal == null) "" else ""","literalPatching":$literal""") +
        (if (error == null || literal != null) "" else ""","literalPatchingError":"$error"""") + "}"
    val hotswanId = GradleDiscovery.HOTSWAN_PLUGIN_ID
    val projects = listOfNotNull(
      """{"path":":","dir":"${dir.path}","plugins":[],"tasks":[]}""",
      module(":app", File(dir, "app").path, listOf("com.android.application", hotswanId), listOf("hotReloadDebug"), true),
      module(
        ":feature:browse:ui",
        File(dir, "feature/browse/ui").path,
        libraryPlugins + (if (hotswan) listOf(hotswanId) else emptyList()),
        if (hotswan) libraryTasks else emptyList(),
        literalPatching.takeIf { hotswan },
      ).takeIf { libraryListed },
    )
    return GradleDiscovery.parse("""{"schema":1,"projects":[${projects.joinToString(",")}]}""")
  }

  private fun gate(
    file: File,
    known: List<DiscoveredModule>? = null,
    appPropagation: Boolean = false,
    environment: Map<String, String> = emptyMap(),
  ): Boolean? = literalPatchingKnownIn(root, file.path, appPropagation, known, environment, userHome)

  /** What the IDE's deferred ask answers for [file] once Gradle reported [asked]. */
  private fun asked(file: File, asked: List<DiscoveredModule>?): Boolean = closedByGradle(asked, listOf(file.path)) == null

  @Test fun `discovery reads the literal patching value Gradle reported`() {
    project()
    val modules = gradleSays()
    assertEquals(true, modules.single { it.path == ":app" }.literalPatching)
    assertEquals("absent without HotSwan", null, modules.single { it.path == ":" }.literalPatching)
    assertEquals(false, gradleSays(literalPatching = false).single { it.path == ":feature:browse:ui" }.literalPatching)
  }

  @Test fun `a convention plugin's HotSwan leaves the gate to Gradle, which opens it`() {
    val screen = project()
    assertEquals("the issue: the scripts cannot tell", null, gate(screen))
    assertEquals(true, asked(screen, gradleSays()))
    assertEquals("a current answer decides at once", true, gate(screen, known = gradleSays()))
  }

  @Test fun `an opt-out only Gradle sees closes it`() {
    val screen = project()
    assertEquals(false, asked(screen, gradleSays(literalPatching = false)))
    assertEquals(false, gate(screen, known = gradleSays(literalPatching = false)))
  }

  @Test fun `a module Gradle lists without HotSwan, or whose value it could not read, stays closed`() {
    val screen = project()
    assertEquals(false, gate(screen, known = gradleSays(hotswan = false)))
    assertEquals("unread is left to the script, which cannot tell", null, gate(screen, known = gradleSays(literalPatching = null)))
    assertEquals(false, asked(screen, gradleSays(literalPatching = null)))
    assertEquals(false, asked(screen, null))
  }

  @Test fun `a module where HotSwan instruments no compile stays closed`() {
    // `desktopEnabled.set(false)` on a JVM module, or no debug variant: HotSwan is applied, its flag on, yet no
    // compile is instrumented, and no reload task is registered.
    val screen = project()
    assertEquals(false, gate(screen, known = gradleSays(libraryTasks = emptyList(), libraryPlugins = listOf("org.jetbrains.kotlin.jvm"))))
    assertEquals(false, gate(screen, known = gradleSays(libraryTasks = emptyList())))
    assertEquals(true, gate(screen, known = gradleSays(libraryTasks = listOf("hotswanReloadMain"), libraryPlugins = listOf("org.jetbrains.kotlin.jvm"))))
    // Multiplatform, as 2.4.3 reports it: `jvm()` with `desktopEnabled` off, or an iOS simulator target with
    // `iosEnabled` off, has no task; an instrumented simulator target registers its fast reload task.
    val kmp = listOf("org.jetbrains.kotlin.multiplatform")
    assertEquals(false, gate(screen, known = gradleSays(libraryTasks = emptyList(), libraryPlugins = kmp)))
    val ios = listOf("hotswanReloadIosSimulatorArm64Fast", "hotswanReloadIosSimulatorArm64Resident")
    assertEquals(true, gate(screen, known = gradleSays(libraryTasks = ios, libraryPlugins = kmp)))
  }

  @Test fun `a value Gradle could not read is named with its error, a module without HotSwan is not`() {
    val screen = project()
    val unread = gradleSays(literalPatching = null, error = "ClassNotFoundException: InterpreterExtension")
    val module = GradleDiscovery.unreadLiteralPatching(unread, screen.path)
    assertEquals(":feature:browse:ui", module?.path)
    assertEquals("ClassNotFoundException: InterpreterExtension", module?.literalPatchingError)
    assertEquals(null, GradleDiscovery.unreadLiteralPatching(gradleSays(hotswan = false), screen.path))
    assertEquals(null, GradleDiscovery.unreadLiteralPatching(gradleSays(literalPatching = false), screen.path))
  }

  @Test fun `a file Gradle places in no module falls back to the script`() {
    val screen = project()
    assertEquals(null, gate(screen, known = gradleSays(libraryListed = false)))
    assertEquals(false, asked(screen, gradleSays(libraryListed = false)))
    val namedScreen = project(named)
    assertEquals(true, gate(namedScreen, known = gradleSays(libraryListed = false)))
  }

  @Test fun `a script that names HotSwan answers without Gradle`() {
    assertEquals(true, gate(project(named)))
    val block = project("plugins {\n  alias(libs.plugins.myorg.android.library)\n}\nhotSwanCompiler {\n  literalPatching.set(false)\n}\n")
    assertEquals("its own opt-out", false, gate(block))
    assertEquals("an app module's propagation", true, gate(project(), appPropagation = true))
  }

  @Test fun `the script answer reads the property as Gradle does`() {
    // Measured on Gradle 9.5.1: the plugin's `gradleProperty` sees an `ORG_GRADLE_PROJECT_` variable, and it wins over
    // the project's `gradle.properties`.
    val screen = project(named)
    File(root, "gradle.properties").writeText("hotswan.literalPatching=false\n")
    assertEquals("the project's gradle.properties", false, gate(screen))
    File(userHome, "gradle.properties").writeText("hotswan.literalPatching=true\n")
    assertEquals("the user's over the project's", true, gate(screen))
    val env = mapOf("ORG_GRADLE_PROJECT_hotswan.literalPatching" to "false")
    assertEquals("an environment variable over both", false, gate(screen, environment = env))
    val explicit = project("$named\nhotSwanCompiler {\n  literalPatching.set(true)\n}\n")
    File(root, "gradle.properties").writeText("hotswan.literalPatching=false\n")
    assertEquals("the script's own set() over the property", true, gate(explicit))
    // Measured: Gradle reports `false` for `true ` (a properties file keeps the trailing space; `toBoolean` is exact).
    val spaced = project(named)
    File(root, "gradle.properties").writeText("hotswan.literalPatching=true \n")
    assertEquals(false, gate(spaced))
    assertEquals(false, gate(spaced, environment = mapOf("ORG_GRADLE_PROJECT_hotswan.literalPatching" to "true ")))
  }

  @Test fun `a current Gradle answer outranks the script`() {
    // `-Photswan.literalPatching=false` turns it off where the script still names HotSwan.
    val namedScreen = project(named)
    assertEquals(false, gate(namedScreen, known = gradleSays(literalPatching = false)))
  }

  @Test fun `Gradle is asked only for the files no other answer covers, once, and only on resolve`() {
    val asks = mutableListOf<List<String>>()
    fun gateOf(vararg answers: Pair<String, Boolean?>, gradle: Boolean = true) =
      literalGateOf(answers.toList()) { asks += it; gradle }
    assertEquals("no file", false, gateOf().open)
    assertEquals("one known-closed file closes the save", false, gateOf("a" to true, "b" to false, "c" to null).open)
    assertEquals(true, gateOf("a" to true, "b" to true).open)
    val pending = gateOf("a" to true, "b" to null, "c" to null)
    assertEquals("left to Gradle", null, pending.open)
    assertEquals("not asked before resolve", 0, asks.size)
    assertEquals(true, pending.resolve())
    assertEquals(true, pending.resolve())
    assertEquals("asked once, about the unknown files only", listOf(listOf("b", "c")), asks)
    assertEquals(false, gateOf("a" to null, gradle = false).resolve())
    assertEquals(false, gateOf("a" to false).resolve())
    assertEquals("a known gate never asks", 2, asks.size)
  }

  @Test fun `Gradle's report closes the save at its first file it does not open`() {
    val screen = project()
    val other = File(root, "app/src/main/kotlin/App.kt").apply { parentFile.mkdirs(); writeText("") }
    assertEquals(null, closedByGradle(gradleSays(), listOf(other.path, screen.path)))
    assertEquals(screen.path, closedByGradle(gradleSays(literalPatching = false), listOf(other.path, screen.path)))
    assertEquals(other.path, closedByGradle(null, listOf(other.path, screen.path)))
  }

  @Test fun `a file named through a link reaches the module Gradle reports by its real directory`() {
    val screen = project()
    val link = File(tmp.root, "link${projects}")
    java.nio.file.Files.createSymbolicLink(link.toPath(), root.toPath())
    val viaLink = File(link, screen.relativeTo(root).path)
    assertEquals(true, gate(viaLink, known = gradleSays(dir = root.canonicalFile)))
    assertEquals("and the other way round", true, gate(screen, known = gradleSays(dir = link)))
  }
}
