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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Issue #90 in the IDE. With `iosEnabled = false` a module has no HotSwan iOS task, and the Gradle plugin
 * refuses one asked for by path while configuring the module, which fails the whole invocation, the Android leg in it
 * included. The IDE reads that refusal ([iosDisabledModulesInOutput]) and leaves the module out of its iOS leg from
 * then on.
 *
 * The refusal here is the Gradle plugin's own text, rendered from its source
 * (`InterpreterCompilerGradlePlugin.iosDisabledTaskRefusal`), so a reworded refusal that drops the token fails this
 * test instead of every save.
 */
class IosDisabledRefusalTest {

  private val fastTask = ":shared:hotswanReloadIosSimulatorArm64Fast"
  private val androidTask = ":androidApp:hotReloadDebug"

  @Test fun `the Gradle plugin's refusal names the module the IDE leaves out`() {
    val message = refusal(":shared", fastTask)
    // The render worked, or every assertion below would be about an empty string.
    assertTrue(message, message.startsWith("hotswan: `$fastTask` cannot run: HotSwan leaves :shared's iOS targets"))
    assertEquals(setOf(":shared"), iosDisabledModulesInOutput(configurationFailure(":shared", message), listOf(androidTask, fastTask)))
  }

  @Test fun `the framing Gradle puts around it does not matter`() {
    // Gradle 8 can report an `afterEvaluate` failure one level down, indented.
    val nested = """
      |FAILURE: Build failed with an exception.
      |
      |* What went wrong:
      |A problem occurred configuring project ':shared'.
      |> Failed to notify project evaluation listener.
      |   > ${refusal(":shared", fastTask)}
      |
      |BUILD FAILED in 2s
    """.trimMargin()
    assertEquals(setOf(":shared"), iosDisabledModulesInOutput(nested, listOf(androidTask, fastTask)))
    // As the IDE's failure reason carries it, without Gradle's framing.
    assertEquals(setOf(":shared"), iosDisabledModulesInOutput(refusal(":shared", fastTask), listOf(fastTask)))
  }

  @Test fun `every iOS task the IDE asks for is recognised, the resident and full ones too`() {
    for (task in listOf(
      ":shared:hotswanReloadIosSimulatorArm64",
      ":shared:hotswanReloadIosSimulatorArm64Resident",
      ":feature:home:hotswanReloadIosSimulatorArm64Fast",
    )) {
      val module = task.substringBeforeLast(':')
      assertEquals(task, setOf(module), iosDisabledModulesInOutput(configurationFailure(module, refusal(module, task)), listOf(task)))
    }
  }

  @Test fun `only a module this invocation asked an iOS task of is switched off`() {
    val other = configurationFailure(":other", refusal(":other", ":other:hotswanReloadIosSimulatorArm64Fast"))
    assertEquals(emptySet<String>(), iosDisabledModulesInOutput(other, listOf(androidTask, fastTask)))
    // A module whose path extends the requested one is another module.
    val longer = configurationFailure(":shared2", refusal(":shared2", ":shared2:hotswanReloadIosSimulatorArm64Fast"))
    assertEquals(emptySet<String>(), iosDisabledModulesInOutput(longer, listOf(fastTask)))
  }

  @Test fun `two refusals in one output name both modules`() {
    val featureTask = ":feature:hotswanReloadIosSimulatorArm64Fast"
    val output = configurationFailure(":shared", refusal(":shared", fastTask)) + "\n" +
      configurationFailure(":feature", refusal(":feature", featureTask))
    assertEquals(setOf(":shared", ":feature"), iosDisabledModulesInOutput(output, listOf(androidTask, fastTask, featureTask)))
  }

  @Test fun `it is the token that counts, not the prose or another failure`() {
    // The refusal without its token (the text before this change) is not recognised: the token is the contract.
    val untokened = refusal(":shared", fastTask).substringBeforeLast(" [hotswan-ios-disabled")
    assertEquals(emptySet<String>(), iosDisabledModulesInOutput(configurationFailure(":shared", untokened), listOf(fastTask)))
    val notFound = "* What went wrong:\nCannot locate tasks that match '$fastTask' as task " +
      "'hotswanReloadIosSimulatorArm64Fast' not found in project ':shared'."
    assertEquals(emptySet<String>(), iosDisabledModulesInOutput(notFound, listOf(fastTask)))
    assertEquals(emptySet<String>(), iosDisabledModulesInOutput("", listOf(fastTask)))
  }

  @Test fun `a refused invocation reads as failed in every leg shape, with the refusal as its reason`() {
    // The re-run is gated on `!ok`, so the refusal must never parse as a success; and phase 2's merged result shows it.
    val output = configurationFailure(":shared", refusal(":shared", fastTask))
    val why = resolveReloadFailureReason(output, 1, null, iosInvolved = true)
    assertTrue(why, why.contains("cannot run: HotSwan leaves :shared's iOS targets") && why.contains("[hotswan-ios-disabled :shared]"))
    for ((android, desktop) in listOf(true to false, false to false, false to true, true to true)) {
      val r = composeReloadResult(output, 1, why, multiLeg = android || desktop, iosInvolved = true, androidInvolved = android, desktopInvolved = desktop)
      assertFalse("android=$android desktop=$desktop: $r", r.ok)
    }
  }

  @Test fun `what the user is told names the module, the option and the way back`() {
    val notice = iosDisabledNotice(":shared")
    val onlyTarget = iosDisabledOnlyTargetReason(listOf(":shared"))
    for (text in listOf(notice, onlyTarget)) {
      assertTrue(text, text.contains("iOS reload is off for :shared"))
      assertTrue(text, text.contains("set `iosEnabled` back to `true`"))
      assertTrue(text, text.contains("`hotswan.iosEnabled`"))
      assertFalse(text, text.contains("—"))
    }
    assertTrue(notice, notice.contains("any Android or Desktop reload still runs"))
    assertTrue(notice, notice.contains("asks Gradle again once a build file changes"))
    assertTrue(onlyTarget, onlyTarget.contains("select an Android device or Desktop"))
  }

  @Test fun `a full leg whose entry module has iOS reload off says so, not that it has no target`() {
    val routing = IosFullLegRouting(listOf(":shared"), refusal = null, note = null)
    val off = iosFullLegCannotRunReason(routing, instantTried = true, iosOff = listOf(":shared"))
    assertTrue(off, off.startsWith("the iOS instant reload did not apply, and the full reload cannot run: iOS reload is off for :shared"))
    assertFalse(off, off.contains("names no iOS-simulator target"))
    // Without that answer the reason is unchanged.
    assertEquals(iosFullLegCannotRunReason(routing, instantTried = true), iosFullLegCannotRunReason(routing, instantTried = true, iosOff = listOf(":other")))
  }

  /**
   * `HotReloadService.run` needs a project and a Gradle, so its wiring is pinned from the source, as the full leg's is
   * ([IosFullLegTaskTest]).
   */
  @Test fun `the reload skips a recorded module, says it once, and re-runs the save without it`() {
    val src = normalize(serviceSource("HotReloadService.kt"))
    val fastLeg = src.substring(src.indexOf("val iosTasks: List<String> = if (plan.includeIos) {"))
      .let { it.take(it.indexOf("} else { emptyList() }")) }
    assertTrue("the fast leg skips a recorded module first", fastLeg.contains("iosModuleGradlePaths.mapNotNull { modulePath -> if (modulePath in iosDisabledModules) {"))
    val fullLeg = src.substring(src.indexOf("val iosFullLegTasks: List<IosFullLegTask> = iosFullRouting.modules.mapNotNull { modulePath ->"))
      .let { it.take(it.indexOf("iosFullLegTask(")) }
    assertTrue("and so does the full leg", fullLeg.contains("if (modulePath in iosDisabledModules) {"))
    assertTrue("once per module", src.contains("if (iosDisabledModules.add(module)) { added = true log(iosDisabledNotice(module)) }"))
    val rerun = "return run(moduleGradlePaths, desktopModuleGradlePaths, iosModuleGradlePaths, changedFiles, log)"
    val afterPhase1 = "if (residentResult == null && !firstResult.ok && recordIosDisabledModules(firstIosOutput, allTasks, log)) { $rerun }"
    assertTrue("phase 1 re-runs the save without the module", src.contains(afterPhase1))
    val recovery = src.indexOf("recoverFromAmbiguousVariant(")
    assertTrue("before the variant recovery reads the failure", recovery > 0 && src.indexOf(afterPhase1) < recovery)
    assertTrue("a resident attempt too", src.contains("if (!attempt.ok && recordIosDisabledModules(residentOutput, residentTasks, log)) { $rerun }"))
    assertTrue("phase 2 records it", src.contains("if (!iosFull.ok) recordIosDisabledModules(fullIosOutput, iosFullTasks, log)"))

    val session = normalize(serviceSource("HotSwanService.kt"))
    val onBuildConfig = session.substring(session.indexOf("private fun onBuildConfigChanged(files: List<String>) {")).take(400)
    assertTrue("a build file change asks Gradle again", onBuildConfig.contains("HotReloadService.getInstance(project).forgetIosDisabledModules()"))
    assertEquals("and so does every start", 2, Regex("""forgetIosDisabledModules\(\)""").findAll(session).count())
  }

  /** The Gradle plugin's refusal for [requested] in [module], rendered from its source. */
  private fun refusal(module: String, requested: String): String {
    val code = repoFile(GRADLE_PLUGIN_SOURCE).readText()
    val at = code.indexOf("internal fun iosDisabledTaskRefusal(projectPath: String, requested: String): String =")
    assertTrue("iosDisabledTaskRefusal must still exist in $GRADLE_PLUGIN_SOURCE", at >= 0)
    // The body is string literals joined with `+`, one per line, ending at the first line that does not continue.
    val body = buildList {
      for (line in code.substring(at).lines().drop(1)) {
        add(line)
        if (!line.trimEnd().endsWith("+")) break
      }
    }.joinToString("\n")
    val text = Regex(""""((?:[^"\\]|\\.)*)"""").findAll(body).joinToString("") { it.groupValues[1] }
    val rendered = text.replace("\$projectPath", module).replace("\$requested", requested)
    assertFalse("only the two parameters are interpolated: $rendered", '$' in rendered)
    return rendered
  }

  /** How Gradle prints an exception thrown while configuring [module]. */
  private fun configurationFailure(module: String, message: String): String = """
    |
    |FAILURE: Build failed with an exception.
    |
    |* What went wrong:
    |A problem occurred configuring project '$module'.
    |> $message
    |
    |* Try:
    |> Run with --stacktrace option to get the stack trace.
    |> Get more help at https://help.gradle.org.
    |
    |BUILD FAILED in 1s
  """.trimMargin()

  private fun normalize(code: String): String = code.lines()
    .filterNot { val t = it.trimStart(); t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") }
    .joinToString(" ")
    .replace(Regex("""\s+"""), " ")

  private fun serviceSource(name: String): String = repoFile("plugin/src/main/kotlin/com/skydoves/compose/hotswan/$name").readText()

  private fun repoFile(relative: String): File {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, relative).takeIf { it.isFile }?.let { return it }
      dir = dir.parentFile
    }
    fail("$relative not found from user.dir=${System.getProperty("user.dir")}")
    error("unreachable")
  }

  private companion object {
    const val GRADLE_PLUGIN_SOURCE =
      "interpreter-compiler-gradle/src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/" +
        "InterpreterCompilerGradlePlugin.kt"
  }
}
