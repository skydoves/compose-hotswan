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

import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.buildTypeOfCompilation
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.compilationBuildTypeVerdict
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.devBuildTypeRuntimeConfigurations
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.minifiedDebuggableBuildTypes
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.runtimeConfigurationsToAdd
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldFloorMinSdk
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldInstrumentPlatform
import com.skydoves.compose.hotswan.interpreter.compiler.gradle.InterpreterCompilerGradlePlugin.Companion.shouldWireVariant
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **One decision for "does HotSwan land in this Android variant".** Instrumentation (`isApplicable`), the variant
 * wiring (`transform<V>HotswanClasses` / `package<V>InterpAssets`), the runtime and the minSdk floor once used three
 * rules: a name containing `debug`, the build type's `debuggable` flag, and `debugImplementation` for the runtime. A
 * debuggable `staging` was wired but not instrumented, and `assembleStaging` failed on a missing
 * `rewriteStagingSuspendLambdaShims`; a debuggable `debugProd` was instrumented without a runtime, and
 * `compileDebugProdKotlin` failed on "Interpreter.dispatch not found" (#68). Instrumentation, the wiring
 * gate and the runtime now share one predicate: in an application module every debuggable build type but `release`, in
 * a library module `debug`. The minSdk floor contains it; in a library module it equals it, because a floored library
 * variant raises its consumers' `minSdk`.
 *
 * AGP cannot load in this JVM, so the AGP read ([AndroidVariantWiring.compilationBuildTypeVerdict]) is replaced by a
 * map of build type to `debuggable` flag (`null` for a library build type) and a set of minified build types; everything
 * after it is the production code.
 */
class DevBuildTypeScopeTest {

  // `debugProd` and `billing` are issue #68's: made debuggable on their own, not copied from `debug`.
  private val app = mapOf(
    "debug" to true,
    "release" to false,
    "staging" to true,
    "benchmark" to false,
    "debugProd" to true,
    "billing" to true,
  )
  private val library = mapOf<String, Boolean?>("debug" to null, "release" to null, "tv" to null, "debugProd" to null)

  // The minify flag, like the debuggable one, is read only in an application module (a known debuggable flag).
  private fun minifiedOf(buildTypes: Map<String, Boolean?>, minified: Set<String>): (String) -> Boolean? =
    { name -> buildTypes[name]?.let { name in minified } }

  private fun verdict(compilationName: String, buildTypes: Map<String, Boolean?>, minified: Set<String>): Boolean? =
    compilationBuildTypeVerdict(compilationName, buildTypes.keys, { buildTypes[it] }, minifiedOf(buildTypes, minified))

  private fun instruments(
    compilationName: String,
    buildTypes: Map<String, Boolean?>,
    minified: Set<String> = emptySet(),
    debugOnly: Boolean = true,
    profileable: Boolean = false,
  ): Boolean = shouldInstrumentPlatform(
    platformType = KotlinPlatformType.androidJvm,
    compilationName = compilationName.lowercase(),
    targetName = "android",
    debugOnly = debugOnly,
    instrumentsDesktop = true,
    hasKmpAndroidLibraryPlugin = false,
    onlyDebugWorkRequested = true,
    profileableBuild = profileable,
    buildTypeVerdict = verdict(compilationName, buildTypes, minified),
  )

  private class Row(
    val compilation: String,
    val buildTypes: Map<String, Boolean?>,
    val buildType: String?,
    val instrumented: Boolean,
    val minified: Set<String> = emptySet(),
  )

  private val rows = listOf(
    Row("debug", app, "debug", true),
    Row("freeDebug", app, "debug", true),
    // A flavor whose name holds "test" (`latest`): matched anywhere, it read as a test compilation and was skipped
    // while the wiring gate still wired it, so `assembleLatestDebug` failed on a missing task.
    Row("latestDebug", app, "debug", true),
    // Every debuggable application build type, however it became debuggable (issue #68).
    Row("staging", app, "staging", true),
    Row("debugProd", app, "debugProd", true),
    Row("freeDebugProd", app, "debugProd", true),
    Row("billing", app, "billing", true),
    // A debuggable `qa` copied from `release` and minified crashed at launch once instrumented: R8 removed the Compose
    // classes the runtime looks up. Unminified, the same `qa` is instrumented.
    Row("qa", app + ("qa" to true), "qa", false, minified = setOf("qa")),
    Row("qa", app + ("qa" to true), "qa", true),
    // A minified `debug` keeps the rule it always had.
    Row("debug", app, "debug", true, minified = setOf("debug")),
    Row("benchmark", app, "benchmark", false),
    Row("release", app, "release", false),
    // `release` never, even made debuggable: it is the build that ships.
    Row("release", app + ("release" to true), "release", false),
    // A flavor named `debugServer` on `release`: the old name rule instrumented it, a release-built variant.
    Row("debugServerRelease", app, "release", false),
    // `debug { isDebuggable = false }`: no debuggable process, so no runtime start.
    Row("debug", app + ("debug" to false), "debug", false),
    Row("debug", library, "debug", true),
    Row("tv", library, "tv", false),
    // A library keeps `debug` only: the app's `debugProd` takes the library's `debug` through `matchingFallbacks`, or,
    // when the library declares a `debugProd` itself, that one, which builds without HotSwan.
    Row("debugProd", library, "debugProd", false),
    Row("release", library, "release", false),
    // Flavor `de` on a non-debuggable build type `bug`: case-kept matching finds `bug`; lowercased, the debuggable
    // `debug` would match and read as instrumented.
    Row("deBug", app + ("bug" to false), "bug", false),
    // The longest match wins: the non-debuggable `superDebug` is its own build type, not `debug` behind a flavor.
    Row("freeSuperDebug", app + ("superDebug" to false), "superDebug", false),
    // Unresolvable names fall back to the old name rule.
    Row("main", app, null, false),
    Row("hotDebugish", app, null, true),
  )

  @Test
  fun `instrumentation truth table on resolved build types`() {
    val mismatches = rows.filter { instruments(it.compilation, it.buildTypes, it.minified) != it.instrumented }
      .map { "${it.compilation} ${it.buildTypes} minified=${it.minified} expected instrumented=${it.instrumented}" }
    assertEquals(emptyList<String>(), mismatches)
  }

  @Test
  fun `the resolver finds each row's build type`() {
    val mismatches = rows.filter { buildTypeOfCompilation(it.compilation, it.buildTypes.keys) != it.buildType }
      .map { "${it.compilation} ${it.buildTypes.keys} expected ${it.buildType}" }
    assertEquals(emptyList<String>(), mismatches)
  }

  /**
   * Every resolved row is wired exactly where it is instrumented. In an application module (a known flag) every wired
   * variant is floored; every debuggable build type now carries its own runtime but a minified one and a `release` made
   * debuggable, which keep the floor they always had. In a library module (no flag read) the floor equals the gate.
   */
  @Test
  fun `the wiring gate agrees with instrumentation and the minSdk floor contains it`() {
    val resolved = rows.filter { it.buildType != null }
    assertEquals(21, resolved.size)
    assertEquals(4, resolved.count { it.buildTypes.getValue(it.buildType!!) == null })
    val flooredOnly = mutableListOf<String>()
    for (row in resolved) {
      val buildType = row.buildType!!
      val isDebuggable = row.buildTypes.getValue(buildType)
      val isMinified = minifiedOf(row.buildTypes, row.minified)(buildType)
      val wired = shouldWireVariant(buildType, isDebuggable, isMinified, agnosticLibraryInstrumented = false)
      val floored = shouldFloorMinSdk(buildType, isDebuggable, agnosticLibraryInstrumented = false)
      val label = "${row.compilation} ${row.buildTypes} minified=${row.minified}"
      assertEquals("gate vs instrumentation: $label", wired, instruments(row.compilation, row.buildTypes, row.minified))
      if (isDebuggable == null) {
        assertEquals("library floor vs gate: $label", wired, floored)
      } else {
        assertTrue("wired but not floored: $label", !wired || floored)
        if (floored && !wired) flooredOnly += row.compilation
      }
    }
    assertEquals("floored though not wired", listOf("qa", "release"), flooredOnly)
  }

  private fun runtimeConfigurations(
    buildTypes: Map<String, Boolean?>,
    configurations: Set<String>,
    minified: Set<String> = emptySet(),
  ): Map<String, String?> =
    devBuildTypeRuntimeConfigurations(buildTypes.keys, { buildTypes[it] }, minifiedOf(buildTypes, minified)) { it in configurations }

  /**
   * Issue #68: the runtime went on `debugImplementation` alone, so an application's debuggable `debugProd` was
   * instrumented without it and `compileDebugProdKotlin` failed with "Interpreter.dispatch not found". It goes on the own
   * configuration of every build type HotSwan instruments, and never on `implementation`, which `release` reads too.
   */
  @Test
  fun `the runtime goes on the own configuration of every build type HotSwan instruments`() {
    // What AGP creates for these build types and a flavor `free`.
    val appConfigurations = setOf(
      "implementation", "debugImplementation", "releaseImplementation", "stagingImplementation",
      "benchmarkImplementation", "debugProdImplementation", "billingImplementation", "freeImplementation",
      "freeDebugProdImplementation",
    )
    // A flavored `freeDebugProd` reads `debugProdImplementation`, so its own configuration is not needed.
    val appExpected = mapOf(
      "billing" to "billingImplementation",
      "debug" to "debugImplementation",
      "debugProd" to "debugProdImplementation",
      "staging" to "stagingImplementation",
    )
    assertEquals(appExpected, runtimeConfigurations(app, appConfigurations))
    assertEquals("release never", appExpected, runtimeConfigurations(app + ("release" to true), appConfigurations))
    assertEquals(appExpected - "debug", runtimeConfigurations(app + ("debug" to false), appConfigurations))
    val withQa = app + ("qa" to true)
    assertEquals(appExpected + ("qa" to "qaImplementation"), runtimeConfigurations(withQa, appConfigurations + "qaImplementation"))
    assertEquals(
      "a minified debuggable `qa` gets none, a minified `debug` keeps it",
      appExpected,
      runtimeConfigurations(withQa, appConfigurations + "qaImplementation", minified = setOf("qa", "debug")),
    )
    assertEquals(
      "a library keeps `debug` only",
      mapOf("debug" to "debugImplementation"),
      runtimeConfigurations(library, setOf("implementation", "debugImplementation", "releaseImplementation", "tvImplementation", "debugProdImplementation")),
    )
    assertEquals(
      "a KMP `androidTarget()` source set's configuration when the build type's own is absent",
      mapOf("debug" to "androidDebugImplementation", "debugProd" to "androidDebugProdImplementation"),
      runtimeConfigurations(
        mapOf("debug" to true, "debugProd" to true, "release" to false),
        setOf("implementation", "androidDebugImplementation", "androidDebugProdImplementation", "androidReleaseImplementation"),
      ),
    )
    assertEquals(
      "a build type with no configuration is reported, not skipped",
      mapOf("billing" to null, "debug" to "debugImplementation"),
      runtimeConfigurations(mapOf("debug" to true, "billing" to true), setOf("debugImplementation")),
    )
    // The runtime lands exactly where a variant of that build type is instrumented.
    for ((buildTypes, minified) in listOf(app to emptySet(), app + ("debug" to false) to emptySet(), withQa to setOf("qa"), library to emptySet<String>())) {
      val withRuntime = runtimeConfigurations(buildTypes, buildTypes.keys.map { "${it}Implementation" }.toSet(), minified).keys
      assertEquals("$buildTypes", buildTypes.keys.filter { instruments(it, buildTypes, minified) }.toSet(), withRuntime)
    }
  }

  /**
   * A runtime the module declares itself is honoured per configuration. A declaration anywhere once skipped the whole
   * auto-add, so `debugImplementation(interpreter-runtime)` left `debugProd` instrumented without it, the issue #68
   * failure again. A configuration's hierarchy counts: here `implementation` extends `api`, as in `java-library`.
   */
  @Test
  fun `a runtime the module declares itself is honoured per configuration`() {
    val needed = mapOf(
      "billing" to "billingImplementation",
      "debug" to "debugImplementation",
      "debugProd" to "debugProdImplementation",
    )
    val hierarchy = mapOf("implementation" to setOf("implementation", "api"))
    fun toAdd(vararg declaring: String) =
      runtimeConfigurationsToAdd(needed, declaring.toSet()) { hierarchy[it] ?: setOf(it) }.toSet()
    val rows = listOf(
      Triple(emptyList(), setOf("billingImplementation", "debugImplementation", "debugProdImplementation"), "none declared"),
      Triple(listOf("debugImplementation"), setOf("billingImplementation", "debugProdImplementation"), "debug does not feed debugProd"),
      Triple(listOf("implementation"), emptySet(), "implementation reaches every variant"),
      Triple(listOf("api"), emptySet(), "a configuration implementation extends from"),
      Triple(listOf("debugProdImplementation"), setOf("billingImplementation", "debugImplementation"), "debugProd's own"),
      Triple(listOf("debugImplementation", "billingImplementation"), setOf("debugProdImplementation"), "two of three"),
      Triple(listOf("releaseImplementation"), setOf("billingImplementation", "debugImplementation", "debugProdImplementation"), "release feeds no dev variant"),
    )
    val mismatches = rows.filter { (declaring, expected, _) -> toAdd(*declaring.toTypedArray()) != expected }
      .map { (declaring, expected, why) -> "$why: declared on $declaring expected $expected was ${toAdd(*declaring.toTypedArray())}" }
    assertEquals(emptyList<String>(), mismatches)
  }

  /** The build types a minified build leaves out are named, so their absence is not silent. */
  @Test
  fun `a debuggable build type left out for being minified is reported`() {
    val buildTypes = app + ("qa" to true) + ("release" to true)
    val minified = setOf("qa", "debug", "release", "benchmark")
    assertEquals(listOf("qa"), minifiedDebuggableBuildTypes(buildTypes.keys, { buildTypes[it] }, minifiedOf(buildTypes, minified)))
    assertEquals(emptyList<String>(), minifiedDebuggableBuildTypes(app.keys, { app[it] }, minifiedOf(app, emptySet())))
    assertEquals(emptyList<String>(), minifiedDebuggableBuildTypes(library.keys, { library[it] }, minifiedOf(library, setOf("debug"))))
  }

  /**
   * AGP cannot load in this JVM, so the glue that picks each predicate is pinned as text: the wiring gate asks
   * [shouldWireVariant] (reusing the floor here was the defect), the floor asks [shouldFloorMinSdk], `isApplicable`
   * passes the resolved build type verdict, the runtime asks [devBuildTypeRuntimeConfigurations] with the same flag,
   * and the flag is read only in an application module (AGP's library build type answers `isDebuggable` too, with the
   * library's own value).
   */
  @Test
  fun `the AGP glue asks each predicate at its site`() {
    val wiring = mainSource("AndroidVariantWiring.kt")
    assertTrue(
      wiring.contains(
        "if (extension.debugOnly.get() && (profileable || !project.shouldWireVariant(variant.buildType, commonExtension))) {",
      ),
    )
    assertTrue(wiring.contains("if (!project.shouldFloorMinSdk(variantBuilder.buildType, commonExtension)) return@beforeVariants"))
    assertEquals(1, Regex("project\\.shouldWireVariant\\(").findAll(wiring).count())
    assertEquals(1, Regex("project\\.shouldFloorMinSdk\\(").findAll(wiring).count())
    assertTrue(wiring.contains("    if (commonExtension !is com.android.build.api.dsl.ApplicationExtension) return null\n"))
    // Verdict, runtime, minified report and wiring gate read both flags; the floor reads only `debuggable`.
    assertEquals(5, Regex("debuggableFlag\\(commonExtension, ").findAll(wiring).count())
    assertEquals(4, Regex("minifiedFlag\\(commonExtension, ").findAll(wiring).count())
    assertTrue(
      wiring.contains(
        "    return InterpreterCompilerGradlePlugin.devBuildTypeRuntimeConfigurations(\n" +
          "      commonExtension?.buildTypes?.names ?: setOf(\"debug\"),\n" +
          "      { debuggableFlag(commonExtension, it) },\n" +
          "      { minifiedFlag(commonExtension, it) },\n",
      ),
    )
    val plugin = mainSource("InterpreterCompilerGradlePlugin.kt")
    assertTrue(plugin.contains("      buildTypeVerdict = androidBuildTypeVerdict(kotlinCompilation),\n"))
    // The runtime: every build type's configuration with `debugOnly` in a module with build types (issue #68).
    // A runtime the module declares itself is honoured per configuration, before the module-wide skip (which only the
    // other module shapes keep).
    assertTrue(
      plugin.contains(
        "      if (needsRuntime && isAndroidModule && debugOnly && !target.plugins.hasPlugin(ANDROID_KMP_LIBRARY_PLUGIN_ID)) {\n" +
          "        // Not an AGP-KMP library, so `com.android.base` is applied and AGP is loaded.\n" +
          "        val byBuildType = AndroidVariantWiring.devBuildTypeRuntimeConfigurations(target)\n" +
          "        val declaring = target.configurations\n" +
          "          .filter { c -> c.dependencies.any { it.name == ARTIFACT_ID_INTERPRETER_RUNTIME } }\n" +
          "          .mapTo(HashSet()) { it.name }\n" +
          "        runtimeConfigurationsToAdd(byBuildType, declaring) { name ->\n" +
          "          target.configurations.findByName(name)?.hierarchy?.mapTo(HashSet()) { it.name }.orEmpty()\n" +
          "        }.forEach { target.dependencies.add(it, runtimeCoords) }\n",
      ),
    )
    assertTrue(
      plugin.contains(
        "      } else if (shouldAddAndroidRuntime(needsRuntime, isAndroidModule, alreadyHasInterpreterRuntime(target))) {\n",
      ),
    )
    assertEquals(1, Regex("alreadyHasInterpreterRuntime\\(target\\)").findAll(plugin).count())
    assertFalse(plugin.contains("\"androidDebugImplementation\""))
    assertTrue(plugin.contains("        val minified = AndroidVariantWiring.minifiedDebuggableBuildTypes(target)\n"))
  }

  private fun mainSource(name: String): String {
    val rel = "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/$name"
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    while (dir != null) {
      File(dir, rel).takeIf { it.isFile }?.let { return it.readText() }
      File(dir, "interpreter-compiler-gradle/$rel").takeIf { it.isFile }?.let { return it.readText() }
      dir = dir.parentFile
    }
    throw AssertionError("$name not found from user.dir=${System.getProperty("user.dir")}")
  }

  @Test
  fun `case is kept so flavor a plus build type tv is not a build type atv`() {
    val types = listOf("debug", "release", "tv", "atv")
    assertEquals("tv", buildTypeOfCompilation("aTv", types))
    assertEquals("atv", buildTypeOfCompilation("atv", types))
    assertEquals("tv", buildTypeOfCompilation("tv", types))
    assertEquals(null, buildTypeOfCompilation("aTV", types))
  }

  @Test
  fun `test compilations stay excluded whatever the build type says`() {
    assertFalse(instruments("debugUnitTest", app))
    assertFalse(instruments("debugAndroidTest", app))
    assertFalse(instruments("freeDebugUnitTest", app))
    assertFalse(instruments("latestDebugUnitTest", app))
    assertFalse(instruments("latestDebugAndroidTest", app))
    assertFalse(instruments("debugTestFixtures", app))
    assertFalse("a KMP target's test compilation", instruments("test", app))
    assertFalse("an AGP-KMP library's host tests", instruments("hostTest", app))
    assertFalse("an AGP-KMP library's device tests", instruments("deviceTest", app))
  }

  @Test
  fun `a name with test inside it is a variant, not a test compilation`() {
    assertTrue(instruments("latestDebug", app))
    assertTrue(instruments("contestDebug", app))
    assertTrue("without debugOnly a `latest` release is instrumented like any other", instruments("latestRelease", app, debugOnly = false))
    // A build type whose own name ends in `test` resolves, so it is a variant's compilation, not a test one.
    assertTrue(instruments("betaTest", app + ("betaTest" to true), debugOnly = false))
  }

  @Test
  fun `profileable and debugOnly off keep their meaning`() {
    assertFalse("a profileable build instruments nothing", instruments("debug", app, profileable = true))
    assertTrue("without debugOnly every variant is instrumented", instruments("staging", app, debugOnly = false))
    assertTrue("without debugOnly every variant is instrumented", instruments("release", app, debugOnly = false))
  }
}
