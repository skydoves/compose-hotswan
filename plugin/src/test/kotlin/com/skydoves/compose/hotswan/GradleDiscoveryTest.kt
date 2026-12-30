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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Issue #37: the IDE routes an edit by scanning build scripts, and a convention plugin it does not follow (an app
 * module applied through a precompiled script plugin, HotSwan applied by one) left a propagated library with no route
 * ("no hot-reload-enabled Gradle module") and an AGP-KMP library on a `hotReloadDebug` it does not have. Where the scan
 * has no answer, Gradle is asked, with the CLI's own discovery.
 */
class GradleDiscoveryTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  @Test fun `the IDE asks Gradle with the CLI's own discovery script`() {
    assertEquals(
      "the two copies describe a build alike only while they are the same script",
      repoFile("cli/src/main/resources/hotswan-cli/discovery.init.gradle").readText(),
      repoFile("plugin/src/main/resources/hotswan/discovery.init.gradle").readText(),
    )
    assertTrue(GradleDiscovery::class.java.getResource(GradleDiscovery.INIT_SCRIPT_RESOURCE) != null)
  }

  /** The reporter's layout: an app, a library applying HotSwan, a feature HotSwan reaches by propagation only. */
  private fun reporterBuild(root: File): List<DiscoveredModule> {
    fun dir(path: String) = File(root, path).apply { mkdirs() }
    val json = """
      {"schema":1,"gradleVersion":"9.3","rootDir":"${root.path}","projects":[
        {"path":":","dir":"${root.path}","plugins":[],"tasks":[]},
        {"path":":androidApp","dir":"${dir("androidApp").path}","plugins":["com.android.application","com.github.skydoves.compose.hotswan.compiler"],"tasks":["hotReloadDebug","installDebug"]},
        {"path":":ui:core","dir":"${dir("ui/core").path}","plugins":["com.android.kotlin.multiplatform.library","com.github.skydoves.compose.hotswan.compiler"],"tasks":[]},
        {"path":":feature:start","dir":"${dir("feature/start").path}","plugins":["com.android.kotlin.multiplatform.library","com.github.skydoves.compose.hotswan.compiler"],"tasks":[]},
        {"path":":core:model","dir":"${dir("core/model").path}","plugins":["org.jetbrains.kotlin.jvm"],"tasks":[]}
      ]}
    """.trimIndent()
    return GradleDiscovery.parse(json)
  }

  @Test fun `an Android edit anywhere routes to the one app module with a reload task`() {
    val root = tmp.newFolder("build")
    val modules = reporterBuild(root)
    assertEquals(5, modules.size)
    fun route(file: String, owning: Boolean = false) = GradleDiscovery.route(modules, File(root, file).path, owning)
    assertEquals("a propagated-only feature", ":androidApp", route("feature/start/src/commonMain/kotlin/StartScreen.kt"))
    assertEquals("an AGP-KMP library, never its own hotReloadDebug", ":androidApp", route("ui/core/src/commonMain/kotlin/AppLogo.kt"))
    assertEquals("the app itself", ":androidApp", route("androidApp/src/main/kotlin/Main.kt"))
    assertEquals("a module HotSwan never reached still recompiles through the app", ":androidApp", route("core/model/src/main/kotlin/M.kt"))
  }

  @Test fun `Desktop and iOS reload the file's own module, only where HotSwan is applied`() {
    val root = tmp.newFolder("build")
    val modules = reporterBuild(root)
    fun route(file: String) = GradleDiscovery.route(modules, File(root, file).path, preferOwningModule = true)
    assertEquals(":ui:core", route("ui/core/src/commonMain/kotlin/AppLogo.kt"))
    assertEquals("the deepest module wins over its parent directories", ":feature:start", route("feature/start/src/x/A.kt"))
    assertNull("no HotSwan there", route("core/model/src/main/kotlin/M.kt"))
  }

  @Test fun `two application modules leave the choice to the user`() {
    val root = tmp.newFolder("build")
    val second = DiscoveredModule(":wearApp", File(root, "wearApp"), listOf("com.android.application"), listOf("hotReloadDebug"))
    val modules = reporterBuild(root) + second
    assertNull(GradleDiscovery.route(modules, File(root, "ui/core/A.kt").path, preferOwningModule = false))
    assertEquals("an edit in an app module is that app's", ":wearApp", GradleDiscovery.route(modules, File(root, "wearApp/A.kt").path, false))
  }

  @Test fun `a build file change or an isolation switch makes the description stale`() {
    val root = tmp.newFolder("build")
    val modules = reporterBuild(root)
    val script = File(root, "feature/start/build.gradle.kts").apply { writeText("plugins { }") }
    val before = GradleDiscovery.fingerprint(root, modules, isolatedProjects = false)
    assertEquals(before, GradleDiscovery.fingerprint(root, modules, isolatedProjects = false))
    assertNotEquals(before, GradleDiscovery.fingerprint(root, modules, isolatedProjects = true))
    script.writeText("plugins { id(\"x\") }")
    script.setLastModified(script.lastModified() + 2_000)
    assertNotEquals(before, GradleDiscovery.fingerprint(root, modules, isolatedProjects = false))
  }

  @Test fun `the Tooling API launch reads exactly one task, help`() {
    // Every token without a leading `-` is a task there; an init script passed as two tokens made its path a task
    // and left `--init-script` without a value, which Gradle refused.
    val invocation = com.skydoves.compose.hotswan.device.toolingInvocationOf(
      listOf("gradlew") + GradleDiscovery.gradleArgs(File("/tmp/i.gradle"), File("/tmp/o.json"), isolatedProjects = true),
    )
    assertEquals(listOf("help"), invocation?.tasks)
    assertTrue(invocation!!.arguments.any { it.startsWith("--init-script=") })
  }

  @Test fun `the root project is never a target`() {
    val root = tmp.newFolder("single")
    val modules = listOf(DiscoveredModule(":", root, listOf("com.android.application"), listOf("hotReloadDebug")))
    assertNull(GradleDiscovery.route(modules, File(root, "src/main/kotlin/A.kt").path, preferOwningModule = false))
    assertNull(GradleDiscovery.route(modules, File(root, "src/main/kotlin/A.kt").path, preferOwningModule = true))
  }

  @Test fun `a convention build's outputs are not part of the state, its sources and script plugins are`() {
    val root = tmp.newFolder("outputs")
    val home = tmp.newFolder("outputs-home")
    File(root, "settings.gradle.kts").writeText("pluginManagement { includeBuild(\"build-logic\") }\ninclude(\":app\")")
    File(root, "build-logic/settings.gradle.kts").apply { parentFile.mkdirs(); writeText("include(\":convention\")") }
    File(root, "build-logic/convention/build.gradle.kts").apply { parentFile.mkdirs(); writeText("plugins { `kotlin-dsl` }") }
    // Discovery's own run rewrites these: were they state, the state it records would be stale from the start.
    val output = File(root, "build-logic/convention/build/classes/AppConvention.class").apply { parentFile.mkdirs(); writeText("a") }
    val fingerprint = { GradleDiscovery.fingerprint(root, emptyList(), isolatedProjects = false, userHome = home) }
    val before = fingerprint()
    output.writeText("ab")
    assertEquals("a subproject's build output", before, fingerprint())
    File(root, "gradle/literal.gradle").apply { parentFile.mkdirs(); writeText("a") }
    val withScript = fingerprint()
    assertNotEquals("a script plugin under gradle/", before, withScript)
    File(home, "gradle.properties").writeText("hotswan.literalPatching=false")
    assertNotEquals("the user's gradle.properties", withScript, fingerprint())
    // `buildSrc` builds with no script of its own, and its output is still its `build` directory.
    File(root, "buildSrc/src/main/kotlin/Versions.kt").apply { parentFile.mkdirs(); writeText("a") }
    val buildSrcOutput = File(root, "buildSrc/build/classes/Versions.class").apply { parentFile.mkdirs(); writeText("a") }
    val withBuildSrc = fingerprint()
    buildSrcOutput.writeText("ab")
    assertEquals("buildSrc's output", withBuildSrc, fingerprint())
  }

  @Test fun `a convention plugin in an included build is part of the state`() {
    val root = tmp.newFolder("build")
    File(root, "settings.gradle.kts").writeText("pluginManagement { includeBuild(\"convention\") }\ninclude(\":app\")")
    val plugin = File(root, "convention/src/main/kotlin/com/x/build/AppConvention.kt").apply { parentFile.mkdirs(); writeText("a") }
    val before = GradleDiscovery.fingerprint(root, emptyList(), isolatedProjects = false)
    plugin.writeText("ab")
    assertNotEquals("a source package named `build` is source, not output", before, GradleDiscovery.fingerprint(root, emptyList(), isolatedProjects = false))
  }

  /**
   * Issue #107: a build that applies HotSwan only behind `-Pmyorg.hotReload`, set through HotSwan's Environment
   * Variables as `ORG_GRADLE_PROJECT_myorg.hotReload=true`. This is Gradle 9.9.1's description of a fixture of the
   * reporter's shape (convention plugins in `gradle/build-logic`, isolated projects on) read without that variable: the
   * app has no reload task, so no module carries the edit.
   */
  private fun withoutTheProperty(root: File): List<DiscoveredModule> = listOf(
    DiscoveredModule(":", root, emptyList(), emptyList()),
    DiscoveredModule(
      ":app",
      File(root, "app"),
      listOf("com.android.application", "org.jetbrains.kotlin.plugin.compose"),
      listOf("installDebug", "installDebugAndroidTest"),
    ),
    DiscoveredModule(
      ":feature:browse:ui",
      File(root, "feature/browse/ui"),
      listOf("com.android.library", "org.jetbrains.kotlin.plugin.compose", "com.github.skydoves.compose.hotswan.compiler"),
      listOf("hotReloadDebug", "installDebugAndroidTest"),
    ),
  )

  @Test fun `HotSwan's environment variables are part of the state`() {
    val root = tmp.newFolder("build")
    val modules = reporterBuild(root)
    val none = GradleDiscovery.fingerprint(root, modules, isolatedProjects = false)
    val set = GradleDiscovery.fingerprint(root, modules, false, mapOf("ORG_GRADLE_PROJECT_myorg.hotReload" to "true"))
    assertNotEquals("a variable set after the first read reads the build again", none, set)
    assertNotEquals(set, GradleDiscovery.fingerprint(root, modules, false, mapOf("ORG_GRADLE_PROJECT_myorg.hotReload" to "false")))
    assertEquals(
      "order is not state",
      GradleDiscovery.fingerprint(root, modules, false, linkedMapOf("A" to "1", "B" to "2")),
      GradleDiscovery.fingerprint(root, modules, false, linkedMapOf("B" to "2", "A" to "1")),
    )
  }

  @Test fun `every description the service keeps is keyed by HotSwan's environment variables`() {
    val src = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").readText()
    // Each call's own argument list, up to its matching parenthesis.
    val calls = Regex("""GradleDiscovery\.fingerprint\(""").findAll(src).map { match ->
      var depth = 1
      var end = match.range.last + 1
      while (depth > 0) {
        when (src[end]) { '(' -> depth++; ')' -> depth-- }
        end++
      }
      src.substring(match.range.last + 1, end - 1)
    }.toList()
    assertTrue("the service computes the key: $calls", calls.size >= 3)
    assertTrue("a key without the variables: $calls", calls.all { it.trim().endsWith("environment") })
  }

  @Test fun `an app without HotSwan's reload task is named, with the route for a property`() {
    val root = tmp.newFolder("build")
    val modules = withoutTheProperty(root)
    assertNull(GradleDiscovery.route(modules, File(root, "feature/browse/ui/src/main/kotlin/Browse.kt").path, false))
    val reason = GradleDiscovery.noAndroidRouteReason(modules)!!
    assertTrue(reason, reason.contains("`:app` without a HotSwan reload task"))
    assertTrue(reason, reason.contains("ORG_GRADLE_PROJECT_"))
    assertTrue(reason, reason.contains("Environment Variables"))
    val message = noReloadModuleMessage(desktopOnly = false, gradleReason = reason)
    assertTrue(message, message.endsWith(reason))
    assertFalse("not the generic remedy as well: $message", message.contains("1-line apply"))
  }

  @Test fun `several apps with a reload task ask for the module path`() {
    val root = tmp.newFolder("build")
    val second = DiscoveredModule(":wearApp", File(root, "wearApp"), listOf("com.android.application"), listOf("hotReloadDebug"))
    val reason = GradleDiscovery.noAndroidRouteReason(reporterBuild(root) + second)!!
    assertTrue(reason, reason.contains("2 application modules"))
    assertTrue(reason, reason.contains("`:androidApp`") && reason.contains("`:wearApp`"))
    assertTrue(reason, reason.contains("Gradle module path"))
  }

  @Test fun `Gradle's description gives no reason where it routes or lists no app`() {
    val root = tmp.newFolder("build")
    assertNull("one app with a reload task routes", GradleDiscovery.noAndroidRouteReason(reporterBuild(root)))
    assertNull(GradleDiscovery.noAndroidRouteReason(reporterBuild(root).filterNot { it.isAndroidApp }))
    assertTrue(noReloadModuleMessage(desktopOnly = false, gradleReason = null).contains("apply the"))
  }

  @Test fun `an app with HotSwan applied but no reload task is not told to apply it`() {
    val root = tmp.newFolder("build")
    val modules = withoutTheProperty(root).map {
      if (it.path == ":app") it.copy(plugins = it.plugins + GradleDiscovery.HOTSWAN_PLUGIN_ID) else it
    }
    val reason = GradleDiscovery.noAndroidRouteReason(modules)!!
    assertTrue(reason, reason.contains("`:app` with HotSwan applied but no HotSwan reload task"))
    assertFalse(reason, reason.contains("not applied"))
  }

  @Test fun `more than four apps are counted, not dropped`() {
    val root = tmp.newFolder("build")
    val apps = (1..6).map { DiscoveredModule(":app$it", File(root, "app$it"), listOf("com.android.application"), listOf("hotReloadDebug")) }
    val reason = GradleDiscovery.noAndroidRouteReason(apps)!!
    assertTrue(reason, reason.contains("6 application modules"))
    assertTrue(reason, reason.contains("`:app4` and 2 more"))
  }

  @Test fun `the reason comes from the read that routed, or says the read gave no answer`() {
    val root = tmp.newFolder("build")
    assertNull("Gradle not asked", ChangedFilesRoute(emptySet()).noAndroidModuleReason())
    val routedRead = ChangedFilesRoute(emptySet(), gradle = withoutTheProperty(root)).noAndroidModuleReason()!!
    assertTrue(routedRead, routedRead.contains("`:app` without a HotSwan reload task"))
    val unanswered = ChangedFilesRoute(emptySet(), gradleUnanswered = true).noAndroidModuleReason()!!
    assertTrue(unanswered, unanswered.contains("asking Gradle gave no answer"))
    assertTrue(unanswered, unanswered.contains("'Gradle module path'"))
  }

  @Test fun `a reload with no module says what the routing's read of Gradle said`() {
    val service = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").readText()
    val body = service.substringAfter("fun runForFiles(").substringBefore("lastRefusedEdits = null")
    assertTrue(body, body.contains("noReloadModuleMessage(desktopOnly, route.noAndroidModuleReason())"))
    val routing = service.substringAfter("private fun routeChangedFiles(").substringBefore("@Volatile private var discovery")
    assertTrue(routing, routing.contains("gradleUnanswered = true") && routing.contains("gradle = discovered"))
    val action = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadAction.kt").readText()
    assertTrue("the manual reload too", action.contains("notifyNoModule(project, route.noAndroidModuleReason())"))
  }

  /**
   * Gradle's own answer, measured with its "Isolated Projects is an incubating feature" notice on 9.5.1, 9.6.1, 9.7.1,
   * 9.8.1, 9.9.1 and 9.9.3 (#107). Each row: wrapper version, project properties, user properties.
   */
  @Test fun `isolated projects is read as Gradle reads it`() {
    fun build(gradle: String?, project: String, user: String = ""): Boolean {
      val root = tmp.newFolder()
      File(root, "gradle.properties").writeText(project)
      gradle?.let {
        File(root, "gradle/wrapper").mkdirs()
        File(root, "gradle/wrapper/gradle-wrapper.properties")
          .writeText("distributionUrl=https\\://services.gradle.org/distributions/gradle-$it-bin.zip\n")
      }
      val home = tmp.newFolder().also { File(it, "gradle.properties").writeText(user) }
      return GradleDiscovery.usesIsolatedProjects(root, userHome = home)
    }
    val unsafeOn = "org.gradle.unsafe.isolated-projects=true\n"
    val newOn = "org.gradle.isolated-projects=true\n"
    assertTrue(build("9.5.1", unsafeOn))
    assertFalse("9.6.1 ignores the new name", build("9.6.1", newOn))
    assertTrue("9.7.1 reads it", build("9.7.1", newOn))
    assertTrue(build("9.9.3", newOn))
    assertTrue("9.6.1 ignores a false under the new name", build("9.6.1", unsafeOn + "org.gradle.isolated-projects=false\n"))
    assertFalse("from 9.7 a false under either name wins", build("9.9.3", unsafeOn + "org.gradle.isolated-projects=false\n"))
    assertFalse(build("9.9.3", newOn + "org.gradle.unsafe.isolated-projects=false\n"))
    assertFalse(build("9.9.3", newOn, user = "org.gradle.unsafe.isolated-projects=false\n"))
    assertFalse(build("9.7.1", unsafeOn, user = "org.gradle.isolated-projects=false\n"))
    assertFalse("the user's properties win per name", build("9.5.1", unsafeOn, user = "org.gradle.unsafe.isolated-projects=false\n"))
    assertFalse(build("9.9.3", "org.gradle.caching=true\n"))
    // Not measured: a wrapper HotSwan cannot read is taken to be a current Gradle.
    assertTrue(build(null, newOn))
  }

  @Test fun `the run turns isolation off for itself and tells HotSwan when the build is isolated`() {
    val args = GradleDiscovery.gradleArgs(File("i.gradle"), File("o.json"), isolatedProjects = true)
    assertTrue(args.contains("-Dorg.gradle.unsafe.isolated-projects=false"))
    assertTrue(args.contains("-Photswan.cli.isolatedProjects=true"))
    assertEquals("help", args.last())
    assertFalse(GradleDiscovery.gradleArgs(File("i.gradle"), File("o.json"), isolatedProjects = false).any { "isolatedProjects=true" in it })
  }

  @Test fun `a Desktop-only miss never offers the setting that leg ignores`() {
    assertFalse(noReloadModuleMessage(desktopOnly = true).contains("Gradle module path"))
    assertTrue(noReloadModuleMessage(desktopOnly = false).contains("Gradle module path"))
  }

  @Test fun `every leg routes through the scan with Gradle's answer behind it`() {
    val src = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/HotReloadService.kt").readText()
    val body = src.substringAfter("fun runForFiles(").substringBefore("val result = run(modules, desktopModules, iosModules")
    assertEquals(
      "the Android, Desktop and iOS legs: $body",
      3,
      Regex("""routeChangedFiles\(changedFiles, preferOwningModule = """).findAll(body).count(),
    )
    assertFalse("no leg may call the scan alone: $body", body.contains("hotReloadModuleGradlePathForFile("))
  }
}
