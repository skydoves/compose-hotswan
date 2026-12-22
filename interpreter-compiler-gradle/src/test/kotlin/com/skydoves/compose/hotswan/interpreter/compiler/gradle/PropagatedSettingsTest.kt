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
import org.gradle.api.Project
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Issue #69 ("Issue 4"): `hotSwanCompiler { exclude(...) }` on `:app` had no effect on the library modules
 * HotSwan applied itself to. Each got its own extension with default values, and a module's compilation emits its
 * own `extension.excludePatterns.get()` ([ExcludePatternsEmissionTest] pins that emission).
 *
 * The behavioural tests run the real `apply()` on each module and then [followApplier], the call `propagateToSubprojects`
 * makes for every module it reaches. Propagation itself cannot run in this JVM: Gradle instantiates the plugin through
 * `getDeclaredMethods()`, which needs full KGP's `KotlinNativeTarget`, absent here (KGP and AGP are `compileOnly`). So
 * its call site is pinned against the source, and a real AGP build is the end-to-end check. The order is the
 * reporter's: the app's `hotSwanCompiler { }` block runs after its `plugins { }` block, so usually after propagation
 * has reached the library.
 */
class PropagatedSettingsTest {

  @get:Rule val tmp = TemporaryFolder()

  private class Modules(val app: Project, val lib: Project, val other: Project)

  /** A root with `:app`, `:lib` and `:other`, and [rootGradleProperties] in the root's `gradle.properties`. */
  private fun modules(rootGradleProperties: String? = null): Modules {
    val rootDir = tmp.newFolder()
    rootGradleProperties?.let { File(rootDir, "gradle.properties").writeText(it) }
    val root = ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
    fun child(name: String) = ProjectBuilder.builder().withParent(root).withName(name)
      .withProjectDir(File(rootDir, name).apply { mkdirs() }).build()
    return Modules(app = child("app"), lib = child("lib"), other = child("other"))
  }

  /** HotSwan applied to a module, by propagation, its own build file or anything else. */
  private fun applyTo(project: Project) = InterpreterCompilerGradlePlugin().apply(project)

  /** What `propagateToSubprojects` does to a module it reaches: apply HotSwan unless it has it, then follow. */
  private fun propagate(from: Project, to: Project) {
    if (to.extensions.findByType(InterpreterExtension::class.java) == null) applyTo(to)
    followApplier(to, from.hotSwan)
  }

  private val Project.hotSwan: InterpreterExtension
    get() = extensions.findByType(InterpreterExtension::class.java)
      ?: throw AssertionError("HotSwan never reached $path, so nothing here would be measured")

  // ── the reporter's shape ──────────────────────────────────────────────────────────────────────────

  @Test
  fun `the app's exclude reaches a library propagation reached, set after it got there`() {
    val m = modules()
    applyTo(m.app)
    propagate(m.app, m.lib)
    // `app/build.gradle.kts`'s `hotSwanCompiler { }` block, which runs after the `plugins { }` block.
    m.app.hotSwan.exclude("com.example.storage.**")

    assertEquals(listOf("com.example.storage.**"), m.lib.hotSwan.excludePatterns.get())
  }

  @Test
  fun `the app's exclude reaches a library Gradle configures after the app`() {
    val m = modules()
    applyTo(m.app)
    m.app.hotSwan.exclude("com.example.storage.**", "com.example.legacy.*")
    propagate(m.app, m.lib)

    assertEquals(listOf("com.example.storage.**", "com.example.legacy.*"), m.lib.hotSwan.excludePatterns.get())
  }

  @Test
  fun `a library's own exclude adds to the app's, and never flows back up`() {
    val m = modules()
    applyTo(m.app)
    propagate(m.app, m.lib)
    m.lib.hotSwan.exclude("com.example.lib.Only")
    m.app.hotSwan.exclude("com.example.storage.**")

    assertEquals(
      "a library adding one pattern must not drop the app's: the app's exclude is what keeps a crashing class out",
      setOf("com.example.storage.**", "com.example.lib.Only"),
      m.lib.hotSwan.excludePatterns.get().toSet(),
    )
    assertEquals(listOf("com.example.storage.**"), m.app.hotSwan.excludePatterns.get())
  }

  @Test
  fun `a module that applied HotSwan itself before the app was configured follows too, keeping its own values`() {
    val m = modules()
    // Its own build file, a convention plugin, a root block or the settings plugin, before `:app` is configured.
    applyTo(m.other)
    m.other.hotSwan.exclude("com.example.other.Only")
    m.other.hotSwan.instrumentObjects.set(true)
    applyTo(m.app)
    propagate(m.app, m.other)
    m.app.hotSwan.exclude("com.example.storage.**")
    m.app.hotSwan.instrumentObjects.set(false)

    assertEquals(listOf("com.example.other.Only", "com.example.storage.**"), m.other.hotSwan.excludePatterns.get())
    assertEquals("its own explicit value wins", true, m.other.hotSwan.instrumentObjects.get())
  }

  @Test
  fun `following is idempotent, however many shape callbacks fire`() {
    val m = modules()
    applyTo(m.app)
    propagate(m.app, m.lib)
    propagate(m.app, m.lib)
    m.app.hotSwan.exclude("com.example.storage.**")

    assertEquals(listOf("com.example.storage.**"), m.lib.hotSwan.excludePatterns.get())
  }

  // ── which options follow the app ──────────────────────────────────────────────────────────────────

  /**
   * Every `Property` of the extension, classified. Set equality against the class, so an option added later fails here
   * until someone decides whether the modules propagation reaches should follow it.
   */
  @Test
  fun `every option is classified, and each follows the app exactly when it should`() {
    val declared = InterpreterExtension::class.java.declaredMethods
      .filter { it.name.startsWith("get") && it.parameterCount == 0 }
      .filter { Property::class.java.isAssignableFrom(it.returnType) || ListProperty::class.java.isAssignableFrom(it.returnType) }
      .map { it.name.removePrefix("get").replaceFirstChar { c -> c.lowercase() } }
      .toSet()
    assertEquals(
      "classify the new option: does a value set on the applying module make sense for the modules it reaches?",
      FOLLOWS_APP + PER_MODULE_FLAGS + PER_MODULE_OTHER,
      declared,
    )

    var examined = 0
    for (name in FOLLOWS_APP - "excludePatterns" + PER_MODULE_FLAGS) {
      val m = modules()
      applyTo(m.app)
      propagate(m.app, m.lib)
      val before = m.lib.hotSwan.flag(name).orNull
      val flipped = !(m.app.hotSwan.flag(name).orNull ?: false)
      m.app.hotSwan.flag(name).set(flipped)
      val after = m.lib.hotSwan.flag(name).orNull
      if (name in FOLLOWS_APP) {
        assertEquals("$name must follow the app", flipped, after)
        m.lib.hotSwan.flag(name).set(!flipped)
        assertEquals("a library's own $name must win over the app's", !flipped, m.lib.hotSwan.flag(name).orNull)
      } else {
        assertEquals("$name is per module, so the app's value must not reach the library", before, after)
      }
      examined++
    }
    assertEquals(FOLLOWS_APP.size - 1 + PER_MODULE_FLAGS.size, examined)

    val m = modules()
    applyTo(m.app)
    propagate(m.app, m.lib)
    m.app.hotSwan.iosBundleId.set("com.example.App")
    assertEquals("the app's bundle id is the app's", null, m.lib.hotSwan.iosBundleId.orNull)
  }

  /**
   * `debugOnly = false` instruments release builds. A library shared by two app modules follows whichever claims
   * propagation, so following it would put HotSwan into the release build of the app that did not ask.
   */
  @Test
  fun `the app's debugOnly false does not reach a library`() {
    val m = modules()
    applyTo(m.app)
    propagate(m.app, m.lib)
    m.app.hotSwan.debugOnly.set(false)

    assertEquals(true, m.lib.hotSwan.debugOnly.get())
  }

  @Suppress("UNCHECKED_CAST")
  private fun InterpreterExtension.flag(name: String): Property<Boolean> =
    InterpreterExtension::class.java.getMethod("get" + name.replaceFirstChar { it.uppercase() }).invoke(this) as Property<Boolean>

  // ── the route every module can read, isolated projects included ───────────────────────────────────

  @Test
  fun `hotswan_excludePatterns reaches every module, once each`() {
    val m = modules("hotswan.excludePatterns= com.example.storage.** , com.example.legacy.*,\n")
    applyTo(m.app)
    propagate(m.app, m.lib)
    // A module no propagation reached, as under isolated projects, where the settings plugin applies HotSwan.
    applyTo(m.other)
    m.app.hotSwan.exclude("com.example.app.Only")

    val seeded = listOf("com.example.storage.**", "com.example.legacy.*")
    assertEquals(seeded, m.other.hotSwan.excludePatterns.get())
    assertEquals(seeded + "com.example.app.Only", m.app.hotSwan.excludePatterns.get())
    assertEquals("the seed once, then the app's own", seeded + "com.example.app.Only", m.lib.hotSwan.excludePatterns.get())
    // A build-file `set` replaces the module's list, the seed included, as it does for the boolean options.
    m.other.hotSwan.excludePatterns.set(listOf("com.example.other.Only"))
    assertEquals(listOf("com.example.other.Only"), m.other.hotSwan.excludePatterns.get())
  }

  @Test
  fun `without the property, a module's list starts empty`() {
    val m = modules()
    applyTo(m.other)
    assertEquals(emptyList<String>(), m.other.hotSwan.excludePatterns.get())
  }

  // ── the call sites no test JVM here can execute ───────────────────────────────────────────────────

  @Test
  fun `propagation makes every module it reaches follow, whoever applied HotSwan there`() {
    val body = functionBody("private fun propagateToSubprojects(appProject: Project)")
    assertTrue(body.contains("val appExtension = appProject.extensions.getByType(InterpreterExtension::class.java)"))
    assertTrue(
      "after the apply branch closes, so a module that applied HotSwan itself follows too: $body",
      body.contains("propagationApplied += sub.path } followApplier(sub, appExtension) "),
    )
  }

  /**
   * [followApplier] is wired after the module's `apply()`, so an option that follows must not be read inside `apply()`:
   * that read would see the module's own default.
   */
  @Test
  fun `apply reads no option that follows the applier`() {
    val body = functionBody("override fun apply(target: Project)")
    for (option in FOLLOWS_APP) {
      // Not the `hotswan.<option>` Gradle property names, which are strings.
      val uses = Regex("""(?<!hotswan)\.$option\b[.(]?\w*""").findAll(body).map { it.value }.toSet()
      val allowed = setOf(".$option.convention", ".$option.addAll")
      assertTrue("apply() touches `$option` as $uses; only its seed or convention may appear", (uses - allowed).isEmpty())
    }
  }

  @Test
  fun `under isolated projects with the settings plugin, the app says what does not reach the others`() {
    val body = functionBody("private fun propagateToSubprojects(appProject: Project)")
    assertTrue(
      "after the block has run, so its values are final: $body",
      body.contains("appProject.whenEvaluated { warnSettingsNotFollowedUnderIsolatedProjects(this) }"),
    )
    assertTrue(
      "inside the isolated-projects branch, before its return",
      body.indexOf("warnSettingsNotFollowedUnderIsolatedProjects") < body.indexOf("if (!claimPropagationOnce(appProject)) return"),
    )
  }

  /** [signature]'s body in the plugin source, comments removed and whitespace collapsed. */
  private fun functionBody(signature: String): String {
    var dir: File? = File(System.getProperty("user.dir")).absoluteFile
    var source: File? = null
    while (dir != null && source == null) {
      source = File(dir, PLUGIN_SOURCE_REL).takeIf { it.isFile }
        ?: File(dir, "interpreter-compiler-gradle/$PLUGIN_SOURCE_REL").takeIf { it.isFile }
      dir = dir.parentFile
    }
    val code = buildString {
      for (raw in (source ?: throw AssertionError("plugin source not found")).readLines()) {
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
        append(raw).append('\n')
      }
    }
    val from = code.indexOf(signature)
    assertTrue("`$signature` must still exist", from > 0)
    val to = Regex("""\n  (?:@|private |internal |public |override |fun |val |var |companion )""")
      .find(code, from + signature.length)?.range?.first ?: code.length
    return code.substring(from, to).replace(Regex("""\s+"""), " ")
  }

  private companion object {
    const val PLUGIN_SOURCE_REL =
      "src/main/kotlin/com/skydoves/compose/hotswan/interpreter/compiler/gradle/InterpreterCompilerGradlePlugin.kt"

    /** Options a module propagation reaches takes from the module that propagated. */
    val FOLLOWS_APP = setOf("excludePatterns", "instrumentObjects", "iosEnabled", "compiledUntilEdited")

    /** Boolean options for the module that sets them. */
    val PER_MODULE_FLAGS = setOf(
      "debugOnly",
      "dispatchRewriteEnabled",
      "literalPatching",
      "desktopEnabled",
      "iosPromoteRemember",
      "injectM0Prologue",
      "injectReloadAdapter",
      "reloadAdapterBlanket",
      "emitOpStreamManifest",
      "strictManifestLint",
    )

    /** The app's own identity, read only on the module that owns the app. */
    val PER_MODULE_OTHER = setOf("iosBundleId")
  }
}
