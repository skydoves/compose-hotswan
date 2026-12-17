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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.followApplier
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosDecisionOf
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosDisabledTaskRefusal
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosEnabled
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.iosEnabledChangedAfterDecisionWarning
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.requestedIosTaskWhileDisabled
import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Issue #90: `iosEnabled = false` leaves a module's iOS targets as they are without HotSwan while its Android target is
 * still instrumented. Every iOS hook is registered by one gate, [InterpreterCompilerGradlePlugin.settleIos], which reads
 * the option once it is final. These tests pin the option's plumbing (default, Gradle property, the value a module
 * follows, its own override), the gate's timing, and the refusal a disabled module gives an iOS task asked for by path.
 *
 * What the gate registers needs the Kotlin Multiplatform plugin, which this JVM does not have (KGP is `compileOnly`), so
 * that a disabled module's native compile, framework link and Xcode build carry nothing of HotSwan is checked on a real
 * build (`scripts/isolated-projects-check.sh`, and the framework links of #90).
 */
class IosEnabledTest {

  @get:Rule val tmp = TemporaryFolder()

  private fun root(gradleProperties: String? = null): Project {
    val dir = tmp.newFolder()
    gradleProperties?.let { File(dir, "gradle.properties").writeText(it) }
    return ProjectBuilder.builder().withProjectDir(dir).withName("root").build()
  }

  private fun Project.child(name: String): Project =
    ProjectBuilder.builder().withParent(this).withName(name).withProjectDir(File(projectDir, name).apply { mkdirs() }).build()

  private fun Project.applyHotSwan(): InterpreterCompilerGradlePlugin = InterpreterCompilerGradlePlugin().also { it.apply(this) }

  private val Project.hotSwan: InterpreterExtension
    get() = extensions.getByType(InterpreterExtension::class.java)

  private fun Project.evaluate() = (this as ProjectInternal).evaluate()

  // ── the option ────────────────────────────────────────────────────────────────────────────────────

  @Test
  fun `iOS is on by default`() {
    val lib = root().child("lib")
    lib.applyHotSwan()
    assertEquals(true, lib.hotSwan.iosEnabled.get())
  }

  @Test
  fun `the hotswan_iosEnabled property sets it, for every module`() {
    val root = root("hotswan.iosEnabled=false\n")
    val app = root.child("app")
    val lib = root.child("lib")
    app.applyHotSwan()
    lib.applyHotSwan()
    assertEquals(false, app.hotSwan.iosEnabled.get())
    assertEquals("a module nothing propagated to reads it too, as under isolated projects", false, lib.hotSwan.iosEnabled.get())
  }

  @Test
  fun `the property is read strictly, so a trailing space keeps iOS on and a typo fails loudly`() {
    val spaced = root("hotswan.iosEnabled=true \n").child("lib")
    spaced.applyHotSwan()
    assertEquals("gradle.properties keeps the trailing space; toBoolean() read it as false", true, spaced.hotSwan.iosEnabled.get())
    val upper = root("hotswan.iosEnabled=FALSE\n").child("lib")
    upper.applyHotSwan()
    assertEquals(false, upper.hotSwan.iosEnabled.get())
    val typo = root("hotswan.iosEnabled=flase\n").child("lib")
    typo.applyHotSwan()
    val e = runCatching { typo.hotSwan.iosEnabled.get() }.exceptionOrNull()
    assertTrue("a typo must not silently turn iOS off, got $e", generateSequence(e) { it.cause }.any { it.message?.contains("hotswan.iosEnabled must be true or false, got 'flase'") == true })
  }

  @Test
  fun `a library propagation reached follows the app's block, set after it got there`() {
    val root = root()
    val app = root.child("app")
    val lib = root.child("lib")
    app.applyHotSwan()
    lib.applyHotSwan()
    followApplier(lib, app.hotSwan)
    // `app/build.gradle.kts`, after its `plugins { }` block, so after propagation reached the library.
    app.hotSwan.iosEnabled.set(false)
    assertEquals(false, lib.hotSwan.iosEnabled.get())
  }

  @Test
  fun `a module's own value wins over the app's`() {
    val root = root("hotswan.iosEnabled=false\n")
    val app = root.child("app")
    val lib = root.child("lib")
    app.applyHotSwan()
    lib.applyHotSwan()
    followApplier(lib, app.hotSwan)
    lib.hotSwan.iosEnabled.set(true)
    assertEquals(false, app.hotSwan.iosEnabled.get())
    assertEquals(true, lib.hotSwan.iosEnabled.get())
  }

  // ── the gate ──────────────────────────────────────────────────────────────────────────────────────

  @Test
  fun `the decision is taken after the build script, so a block below kotlin { } counts`() {
    val lib = root().child("lib")
    lib.applyHotSwan()
    assertNull("nothing may be decided inside apply(), before the module's own block ran", iosDecisionOf(lib))
    lib.hotSwan.iosEnabled.set(false)
    lib.evaluate()
    assertEquals(false, iosDecisionOf(lib))
  }

  @Test
  fun `with the default, the module's iOS targets are wired`() {
    val lib = root().child("lib")
    lib.applyHotSwan()
    lib.evaluate()
    assertEquals(true, iosDecisionOf(lib))
  }

  /**
   * Propagation reaching a module Gradle configured first: the module's `apply()` runs after its build script, so its
   * `whenEvaluated` runs at once, while the app's own block has not run yet. The decision must wait for the app.
   */
  @Test
  fun `a module propagation reached before the app ran its block waits for that block`() {
    val root = root()
    val app = root.child("app")
    val lib = root.child("lib")
    app.applyHotSwan()
    lib.evaluate()
    lib.extensions.extraProperties.set(PROPAGATED_MARKER, true)
    val plugin = lib.applyHotSwan()
    assertNull("still waiting for the app's block", iosDecisionOf(lib))
    followApplier(lib, app.hotSwan)
    app.hotSwan.iosEnabled.set(false)
    // What `propagateToSubprojects` runs once the app's build script ran.
    plugin.settleIos(lib)
    assertEquals(false, iosDecisionOf(lib))
  }

  /**
   * A module that got HotSwan some other way (here its own build file) and that Gradle configured before the app cannot
   * wait for the app's block. What it decided and what it follows then disagree, and the task-graph check
   * ([InterpreterCompilerGradlePlugin.iosEnabledChangedAfterDecisionWarning]) names it; the same check sees a value set in
   * an `afterEvaluate`.
   */
  @Test
  fun `a module that decided before the app ran its block is named, with the line that fixes it`() {
    val root = root()
    val app = root.child("app")
    val lib = root.child("lib")
    app.applyHotSwan()
    lib.applyHotSwan()
    lib.evaluate()
    assertEquals("decided on its own value: nothing told it to wait", true, iosDecisionOf(lib))
    followApplier(lib, app.hotSwan)
    app.hotSwan.iosEnabled.set(false)

    val w = iosEnabledChangedAfterDecisionWarning(lib.path, iosDecisionOf(lib)!!, iosEnabled(lib))
    assertNotNull(w)
    assertTrue(w!!, w.contains(":lib wired its iOS targets, then its `iosEnabled` became `false`"))
    assertTrue(w, w.contains("The change has no effect"))
    assertTrue(w, w.contains("`hotswan.iosEnabled=false`"))
    assertFalse(w, w.contains("\u2014"))
    assertNull("an unchanged value says nothing", iosEnabledChangedAfterDecisionWarning(":lib", decided = false, now = false))
  }

  @Test
  fun `the gate checks the value once the task graph is ready, when every afterEvaluate has run`() {
    val settle = body(pluginSource(), "internal fun settleIos(project: Project)")
    val record = settle.indexOf("extras.set(IOS_DECISION_KEY, enabled)")
    val check = settle.indexOf("project.gradle.taskGraph.whenReady {")
    val disabled = settle.indexOf("if (!enabled) {")
    assertTrue("recorded, then checked for both outcomes, before the disabled branch returns: $settle", record in 0 until check && check < disabled)
    assertTrue(settle.contains("iosEnabledChangedAfterDecisionWarning(project.path, enabled, iosEnabled(project))"))
  }

  @Test
  fun `the decision is taken once`() {
    val lib = root().child("lib")
    val plugin = lib.applyHotSwan()
    lib.evaluate()
    lib.hotSwan.iosEnabled.set(false)
    plugin.settleIos(lib)
    assertEquals("a second call must not re-decide, or two hooks could see two values", true, iosDecisionOf(lib))
  }

  // ── asking a disabled module for an iOS task ──────────────────────────────────────────────────────

  @Test
  fun `an iOS task asked for by path in a disabled module is refused with the option's name`() {
    val root = root()
    val lib = root.child("lib")
    lib.gradle.startParameter.setTaskNames(listOf(":app:hotReloadDebug", ":lib:hotswanReloadIosSimulatorArm64Fast", "--continue"))
    lib.applyHotSwan()
    lib.hotSwan.iosEnabled.set(false)
    try {
      lib.evaluate()
      fail("a disabled module must refuse its iOS reload task")
    } catch (e: Exception) {
      val messages = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
      assertTrue(messages, messages.contains("`:lib:hotswanReloadIosSimulatorArm64Fast` cannot run"))
      assertTrue(messages, messages.contains("iosEnabled"))
    }
  }

  @Test
  fun `an enabled module does not refuse its iOS tasks`() {
    val lib = root().child("lib")
    lib.gradle.startParameter.setTaskNames(listOf(":lib:hotswanReloadIosSimulatorArm64Fast"))
    lib.applyHotSwan()
    lib.evaluate()
    assertEquals(true, iosDecisionOf(lib))
  }

  @Test
  fun `only this module's HotSwan iOS tasks named by path are refused`() {
    for ((requested, expected) in listOf(
      listOf(":lib:hotswanReloadIosSimulatorArm64Fast") to ":lib:hotswanReloadIosSimulatorArm64Fast",
      listOf("lib:hotswanReloadIosSimulatorArm64") to "lib:hotswanReloadIosSimulatorArm64",
      listOf("--dry-run", ":lib:hotswanIosResidentWarmupIosSimulatorArm64") to ":lib:hotswanIosResidentWarmupIosSimulatorArm64",
      listOf(":lib:hotswanIosDeviceProbe") to ":lib:hotswanIosDeviceProbe",
      listOf(":lib:hotswanGenerateIosStubsIosSimulatorArm64") to ":lib:hotswanGenerateIosStubsIosSimulatorArm64",
      // A bare name selects the task in every module that has it, an enabled one included.
      listOf("hotswanReloadIosSimulatorArm64Fast") to null,
      listOf(":other:hotswanReloadIosSimulatorArm64Fast") to null,
      listOf(":lib:sub:hotswanReloadIosSimulatorArm64Fast") to null,
      listOf(":lib:hotswanReloadJvmMain", ":lib:hotReloadMain") to null,
      listOf(":lib:linkDebugFrameworkIosSimulatorArm64") to null,
      // The value of a task option is not a task (Gradle keeps task options in the requested names).
      listOf(":lib:allTests", "--tests", ":lib:hotswanReloadIosSimulatorArm64Fast") to null,
    )) {
      assertEquals("$requested", expected, requestedIosTaskWhileDisabled(":lib", requested))
    }
    assertEquals(":hotswanReloadIosSimulatorArm64", requestedIosTaskWhileDisabled(":", listOf(":hotswanReloadIosSimulatorArm64")))
  }

  @Test
  fun `the refusal says how to get iOS reload back and how to stop asking for it`() {
    val m = iosDisabledTaskRefusal(":shared", ":shared:hotswanReloadIosSimulatorArm64Fast")
    assertTrue(m, m.contains("`hotswan.iosEnabled`"))
    assertTrue(m, m.contains("set `iosEnabled` back to `true`"))
    assertTrue(m, m.contains("deselect the simulator"))
    assertFalse(m, m.contains("—"))
    // scripts/isolated-projects-check.sh greps this phrase.
    assertTrue(m, m.contains("cannot run: HotSwan leaves :shared's iOS targets"))
    // The IDE's token (`iosDisabledModulesInOutput` in the plugin): it leaves :shared out of its iOS leg on this alone.
    assertTrue(m, m.endsWith(" [hotswan-ios-disabled :shared]"))
    assertTrue(iosDisabledTaskRefusal(":", ":hotswanReloadIosSimulatorArm64").endsWith(" [hotswan-ios-disabled :]"))
  }

  // ── one gate ──────────────────────────────────────────────────────────────────────────────────────

  /**
   * Every module-level iOS hook is called once in the whole plugin, from the enabled part of
   * [InterpreterCompilerGradlePlugin.settleIos]: a hook called anywhere else, or above the disabled branch's `return`,
   * would keep running with iOS off. Set equality against the declared hooks, so a hook added later fails here until it
   * goes behind the gate.
   */
  @Test
  fun `every iOS hook is behind the gate, and nothing else calls one`() {
    val code = pluginSource()
    val hooks = Regex("""private fun (register(?:Ios\w*|M0ProloguePass))\(project: Project\)""")
      .findAll(code).map { it.groupValues[1] }.toSet()
    assertTrue("the hooks must still be found, or this test checks nothing: $hooks", hooks.size >= 9)
    val settle = body(code, "internal fun settleIos(project: Project)")
    val disabledBranch = Regex("""\n {4}if \(!enabled\) \{.*?\n {6}return\n {4}}\n""", RegexOption.DOT_MATCHES_ALL).find(settle)
    assertNotNull("the disabled branch must end in a return: $settle", disabledBranch)
    val enabledPart = settle.substring(disabledBranch!!.range.last)
    assertEquals(hooks, hooks.filterTo(sortedSetOf()) { Regex("""\b$it\(project\)""").containsMatchIn(enabledPart) }.toSet())
    val callsElsewhere = hooks.associateWith { hook -> Regex("""(?<!fun )\b$hook\(""").findAll(code).count() }.filterValues { it != 1 }
    assertEquals("each hook is called once, from the gate", emptyMap<String, Int>(), callsElsewhere)
    val apply = body(code, "override fun apply(target: Project)")
    assertTrue("apply() reaches them only through the gate", apply.contains("target.whenEvaluated { settleIos(this) }"))
  }

  /**
   * The plugin order flags go on every Kotlin compile from `apply()`, except a Kotlin/Native one, which gets them from the
   * gate's enabled part only: without the skip, a disabled module's native compile would still carry HotSwan's arguments.
   */
  @Test
  fun `Kotlin Native compiles get the plugin order only through the gate`() {
    val code = pluginSource()
    val apply = body(code, "override fun apply(target: Project)")
    val skip = apply.indexOf("if (task is org.jetbrains.kotlin.gradle.tasks.KotlinNativeCompile) return@configureEach")
    val add = apply.indexOf("task.compilerOptions.freeCompilerArgs.addAll(COMPILER_PLUGIN_ORDER_ARGS)")
    assertTrue("the skip must precede the add in apply(): $apply", skip in 0 until add)
    val settle = body(code, "internal fun settleIos(project: Project)")
    assertTrue(
      settle.contains(
        "project.tasks.withType(org.jetbrains.kotlin.gradle.tasks.KotlinNativeCompile::class.java).configureEach { task ->",
      ) && settle.contains("task.compilerOptions.freeCompilerArgs.addAll(COMPILER_PLUGIN_ORDER_ARGS)"),
    )
  }

  /**
   * The waiting module's decision is taken by propagation once the applying module's build script ran. Without that call
   * a library Gradle configured first would never wire iOS, with no message; `scripts/isolated-projects-check.sh` builds
   * that shape too.
   */
  @Test
  fun `propagation takes the decision a waiting module left open`() {
    val propagate = body(pluginSource(), "private fun propagateToSubprojects(appProject: Project)").lines()
      .filterNot { it.trimStart().startsWith("//") }.joinToString(" ").replace(Regex("""\s+"""), " ")
    assertTrue(
      "right after the module follows: $propagate",
      propagate.contains(
        "followApplier(sub, appExtension) if (sub.extensions.extraProperties.has(IOS_PENDING_KEY)) appProject.whenEvaluated { settleIos(sub) }",
      ),
    )
  }

  private fun pluginSource(): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      listOf(File(dir, PLUGIN_SOURCE_REL), File(dir, "interpreter-compiler-gradle/$PLUGIN_SOURCE_REL"))
        .firstOrNull { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("plugin source not found")
  }

  /** [signature]'s body, up to the next member declared at the same indentation. */
  private fun body(code: String, signature: String): String {
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |override |fun |val |var |companion |/\*\*)""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to)
  }

  private companion object {
    const val PLUGIN_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/InterpreterCompilerGradlePlugin.kt"

    /** The plugin's own marker for a module propagation applied HotSwan to (`PROPAGATED_MARKER`). */
    const val PROPAGATED_MARKER = "com.skydoves.compose.hotswan.propagated"
  }
}
